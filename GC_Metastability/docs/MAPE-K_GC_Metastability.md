# Modelado MAPE-K para metasabilidad inducida por GC

## 1. Física del embotellamiento

Cada tarea mantiene vivo un grafo de ~\(0.5\,\mathrm{MiB}\) (`256×256` referencias a `int[2]`) durante un servicio de \(S = 100\,\mathrm{ms}\). Con concurrencia \(c\) (tamaño del pool), la huella viva típica es

\[
H_{\mathrm{live}} \approx c \cdot 0.5\,\mathrm{MiB}.
\]

El recolector debe escanear (y potencialmente copiar) esa huella. La fracción de tiempo de pared gastada en GC en una ventana \(\Delta t\) es

\[
g(t) = \frac{\Delta T_{\mathrm{GC}}(t)}{\Delta t},
\]

medida vía `GarbageCollectorMXBean.getCollectionTime()`. Cuando \(g\) crece, la tasa de servicio efectiva por hilo cae:

\[
\mu_{\mathrm{eff}}(t) = \mu_0 \bigl(1 - g(t)\bigr), \quad \mu_0 = 1/S = 10\,\mathrm{s}^{-1}.
\]

Para llegadas a tasa \(\lambda\) y \(c\) servidores, la utilización efectiva

\[
\rho_{\mathrm{eff}}(t) = \frac{\lambda}{c\,\mu_{\mathrm{eff}}(t)}
\]

puede cruzar 1 aunque \(\lambda/(c\mu_0)<1\). Ese cruce es la **capacidad oculta**: el sistema parece sobrado en CPU/throughput nominal, pero el coste de GC convierte el pico en un estado auto-sostenido (cola ↑ → más objetos vivos concurrentes → \(g\) ↑ → cola ↑).

El retardo de encolamiento observado \(W_q\) (arrival→start) es el sensor principal. Bajo Little,

\[
L_q \approx \lambda_{\mathrm{adm}} \, W_q,
\]

donde \(\lambda_{\mathrm{adm}}\) es la tasa admitida tras deslastre.

---

## 2. Arquitectura MAPE-K

Periodo de control \(N = 200\,\mathrm{ms}\). Un hilo daemon ejecuta Monitor → Analyze → Plan/Execute → Knowledge.

```
        λ (Poisson / spike)
              │
              ▼
     ┌─────────────────┐
     │ Admission gate  │◄── a(t) ∈ [0,1]   (Execute)
     └────────┬────────┘
              │ λ_adm
              ▼
     ┌─────────────────┐     c(t)          ┌──────────────┐
     │ ThreadPoolExec. │◄──────────────────│ MAPE-K loop  │
     │  queue + c workers│                   │  every N ms  │
     └────────┬────────┘                   └──────▲───────┘
              │ service S=100ms, ~0.5MiB           │
              ▼                                    │
           JVM Heap / GC  ──── JMX g(t), H% ───────┘
                              W_q window ──────────┘
```

| Fase | Entradas | Salidas |
|------|----------|---------|
| Monitor | ventana de \(W_q\), \(\Delta T_{\mathrm{GC}}\), heap %, `qlen`, `active` | muestra \(m_t\) |
| Analyze | \(m_t\), \(W_{\mathrm{base}}\) | modo ∈ {NORMAL, VULNERABLE, METASTABLE, RECOVERING}, score \(S\) |
| Plan/Execute | modo, Knowledge | \(a(t)\), \(c(t)\) |
| Knowledge | primer cruce metaestable | \(W_{\mathrm{break}}\), \(H_{\mathrm{break}}\), \(c_{\mathrm{safe}}\) |

---

## 3. Monitor

Sobre una ventana circular de hasta 256 retardos de cola:

\[
\widehat{W}_q(t) = \frac{1}{n}\sum_{i=1}^{n} W_{q,i}.
\]

GC duty cycle en el intervalo de control:

\[
g(t)=\frac{T_{\mathrm{GC}}(t)-T_{\mathrm{GC}}(t-\Delta)}{\Delta}, \quad \Delta=N.
\]

Ocupación de heap: \(H\% = 100\cdot U/M\) (`MemoryMXBean`).

---

## 4. Analyze — score determinístico

Tras calibrar \(W_{\mathrm{base}}\) en NORMAL (media de ~25 muestras estables):

\[
r_W = \frac{\widehat{W}_q}{W_{\mathrm{base}}}.
\]

Aceleración (proxy de crecimiento superlineal de la cola):

\[
\delta_k = \widehat{W}_q^{(k)}-\widehat{W}_q^{(k-1)}, \quad
a_k =
\begin{cases}
\delta_k/\delta_{k-1} & \delta_{k-1}>0,\ \delta_k>\alpha\,\delta_{k-1}\\
1 & \delta_k>0,\ \delta_{k-1}\le 0\\
0 & \text{en otro caso}
\end{cases}
\]

con \(\alpha=1.25\). Score de metasabilidad:

\[
S = r_W \,(1 + \beta g)\,(1 + \gamma \max(0, a_k-1)), \quad \beta=4,\ \gamma=0.5.
\]

Interpretación: \(r_W\) captura saturación de cola; \((1+\beta g)\) amplifica cuando el GC ya come tiempo de pared; el factor de aceleración penaliza la curvatura convexa de \(W_q(t)\) típica del feedback GC–cola.

Transiciones (umbrales de implementación):

- → **VULNERABLE** si \(S \ge 1.8\) o (\(r_W\ge 2\) y \(g\ge 0.08\)) o (aceleración y \(g\) alto).
- → **METASTABLE** si \(S \ge 3.5\) o (\(r_W\ge 4\) y \(g\ge 0.18\)).
- → **RECOVERING / NORMAL** si \(r_W\) y \(g\) caen bajo umbrales de recuperación (\(r_W<1.4\), \(g<0.06\)).

---

## 5. Plan & Execute — mitigación híbrida

### 5.1 Deslastre (control de admisión)

Cada llegada se admite con probabilidad \(a(t)\) (Bernoulli). En backlog extremo (\(L_q > 4c_{\max}\)) se cierra la puerta en duro.

| Modo | \(a(t)\) (forma) | Rol |
|------|------------------|-----|
| NORMAL | \(1\) | sin intervención |
| VULNERABLE | \(\mathrm{clamp}(1/(r_W/2),\ 0.35,\ 0.85)\) | frena amplificación temprana |
| METASTABLE | \(\mathrm{clamp}(0.15/(g/g_{\mathrm{crit}}),\ 0.05,\ 0.40)\) | corta \(\lambda\) para drenar cola |
| RECOVERING | \(0.75\) | reapertura gradual |

Efecto en ρ:

\[
\rho_{\mathrm{eff}}' = \frac{a\,\lambda}{c\,\mu_{\mathrm{eff}}}.
\]

Reducir \(a\) baja la llegada efectiva sin esperar a que el GC “se calme” solo.

### 5.2 Contracción elástica del pool

`ThreadPoolExecutor` con `corePoolSize = maximumPoolSize = c(t)` y `allowCoreThreadTimeOut(true)`.

| Modo | \(c(t)\) |
|------|----------|
| NORMAL | \(c_{\max}=100\) |
| VULNERABLE | \(\max(c_{\mathrm{safe}},\ 0.7\,c_{\max})\) |
| METASTABLE | \(c_{\mathrm{safe}}\) (más −5 si \(r_W\) sigue alto) |
| RECOVERING | interpolación hacia \(c_{\max}\) |

Contracción reduce \(H_{\mathrm{live}}\) ⇒ reduce coste de escaneo ⇒ baja \(g\) ⇒ sube \(\mu_{\mathrm{eff}}\) ⇒ acelera drenado de \(L_q\). Es el complemento del deslastre: admisión limita **entradas**; pool limita **presión de memoria concurrente**.

---

## 6. Knowledge

En el primer tránsito a METASTABLE se fija:

\[
W_{\mathrm{break}}=\widehat{W}_q,\quad
H_{\mathrm{break}}=H\%,\quad
c_{\mathrm{safe}}=\mathrm{clamp}\bigl(\lfloor 512\cdot f_{\mathrm{free}}\cdot 0.5\rfloor,\ c_{\min},\ c_{\max}/2\bigr),
\]

donde \(f_{\mathrm{free}}=(100-H\%)/100\) y \(512\) aproxima el número de tareas de \(0.5\,\mathrm{MiB}\) en un heap de \(256\,\mathrm{MiB}\). Esos valores condicionan \(a(t)\) y \(c(t)\) el resto del experimento (no se recalibran \(W_{\mathrm{break}}\) hacia arriba; \(c_{\mathrm{safe}}\) puede subir lentamente en NORMAL si \(g\) permanece bajo).

---

## 7. Por qué mitiga la amplificación

El lazo sustentador del paper (carga → cola → GC → lentitud → cola) tiene ganancia aproximada

\[
G \propto \frac{\partial g}{\partial H_{\mathrm{live}}}\cdot\frac{\partial H_{\mathrm{live}}}{\partial L_q}\cdot\frac{\partial L_q}{\partial\mu_{\mathrm{eff}}}.
\]

La intervención ataca dos factores a la vez:

1. **Admisión** reduce \(\partial L_q/\partial t\) al cortar \(\lambda_{\mathrm{adm}}\).
2. **Pool** reduce \(\partial H_{\mathrm{live}}/\partial L_q\) al acotar trabajadores concurrentes.

Si \(G<1\) tras la actuación, el estado metaestable deja de auto-sostenerse y el sistema entra en RECOVERING/NORMAL. El telemetría de decisiones queda en `mapek.csv` (`mode`, `queue_delay_ms`, `gc_frac`, `score`, `pool_size`, `admission_rate`, `heap_pct`).

---

## 8. Interfaz experimental

```text
GCMetastability <rps> <trigger_ms> <exp_dur_s> <auto_detect> [mapek_enable]
```

- `mapek_enable=1` (default): controlador activo.
- `mapek_enable=0`: comportamiento cercano al PoC original (pool fijo 100, sin deslastre), para contraste A/B.

Salidas: `job.csv` (columna `rejected`), `mapek.csv`, `gc.csv`/`gc.log` vía `jstat`/flags JVM.
