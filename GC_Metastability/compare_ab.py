#!/usr/bin/python3
"""
Comparative A/B figure and recovery metrics for GC MAPE-K experiments.

Usage:
  ./compare_ab.py \
      --baseline k8s-results-mapek0 \
      --adaptive k8s-results-mapek1 \
      --out analysis-ab
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

import matplotlib.pyplot as plt
import numpy as np
import pandas as pd

TIME_WINDOW = 1000  # ms, same as analyze.py


def load_job_metrics(job_path: Path) -> dict:
    job = pd.read_csv(job_path)
    rej = int(job["rejected"].sum()) if "rejected" in job.columns else 0
    if "rejected" in job.columns:
        done = job[(job["rejected"] == 0) & (job["completion_t"] > 0)].copy()
    else:
        done = job[job["completion_t"] > 0].copy()
    done["lat_ms"] = (done["completion_t"] - done["arrival_t"]) / 1e6
    return {
        "n": len(job),
        "rejected": rej,
        "admitted": len(job) - rej,
        "reject_pct": 100.0 * rej / len(job) if len(job) else 0.0,
        "lat_p50": float(done["lat_ms"].median()) if len(done) else float("nan"),
        "lat_p95": float(done["lat_ms"].quantile(0.95)) if len(done) else float("nan"),
        "lat_mean": float(done["lat_ms"].mean()) if len(done) else float("nan"),
    }


def load_series(job_path: Path, gc_path: Path) -> pd.DataFrame:
    """Lightweight per-second series for plotting (not full analyze.py)."""
    job = pd.read_csv(job_path)
    if "rejected" in job.columns:
        job = job[job["rejected"] == 0].copy()

    arrivals = job["arrival_uptime"].dropna()
    arrivals = arrivals[arrivals > 0]
    ts = (arrivals / TIME_WINDOW).astype(int)
    rps = ts.value_counts().sort_index().rename("rps")

    # queue length via event scan (vectorized-ish)
    arr = job.loc[job["arrival_uptime"] > 0, ["arrival_uptime"]].assign(e=1)
    arr = arr.rename(columns={"arrival_uptime": "t"})
    comp = job.loc[job["completion_uptime"] > 0, ["completion_uptime"]].assign(e=-1)
    comp = comp.rename(columns={"completion_uptime": "t"})
    events = pd.concat([arr, comp]).sort_values("t")
    events["ts"] = (events["t"] / TIME_WINDOW).astype(int)
    events["q"] = events["e"].cumsum()
    qlen = events.groupby("ts")["q"].last().rename("qlen")

    done = job[job["completion_t"] > 0].copy()
    done["ts"] = (done["completion_uptime"] / TIME_WINDOW).astype(int)
    done["lat_ms"] = (done["completion_t"] - done["arrival_t"]) / 1e6
    lat = done.groupby("ts")["lat_ms"].mean().rename("latency_ms")

    gc = pd.read_csv(gc_path, sep=r"\s+")
    gc["Timestamp"] = pd.to_numeric(gc["Timestamp"], errors="coerce")
    gc = gc.dropna(subset=["Timestamp"])
    gc["ts"] = gc["Timestamp"].astype(float).apply(np.floor).astype(int)
    gc = gc.groupby("ts", as_index=False).last()
    gct = gc["GCT"].diff().fillna(0).clip(lower=0) * 1000.0  # s -> ms delta
    gct.index = gc["ts"]
    gct = gct.rename("GCT_ms")

    df = pd.concat([rps, qlen, lat, gct], axis=1).sort_index().fillna(0)
    df.index.name = "timestamp"
    return df.reset_index()


def recovery_metrics(mapek_path: Path | None) -> dict:
    if mapek_path is None or not mapek_path.exists():
        return {
            "has_controller": False,
            "recovery_s": None,
            "time_metastable_s": 0.0,
            "time_vulnerable_s": 0.0,
            "time_recovering_s": 0.0,
            "first_meta_s": None,
            "final_mode": None,
            "min_admission": None,
            "min_pool": None,
            "max_score": None,
        }
    m = pd.read_csv(mapek_path)
    m["t_s"] = (m["wall_ms"] - m["wall_ms"].iloc[0]) / 1000.0
    dt = m["t_s"].diff().fillna(0).clip(lower=0)

    def time_in(mode: str) -> float:
        return float(dt[m["mode"] == mode].sum())

    # Recovery: first time we return to NORMAL after having been METASTABLE
    recovery_s = None
    first_meta_s = None
    seen_meta = False
    for _, row in m.iterrows():
        if row["mode"] == "METASTABLE" and not seen_meta:
            seen_meta = True
            first_meta_s = float(row["t_s"])
        if seen_meta and row["mode"] == "NORMAL":
            recovery_s = float(row["t_s"] - first_meta_s)
            break

    return {
        "has_controller": True,
        "recovery_s": recovery_s,
        "time_metastable_s": time_in("METASTABLE"),
        "time_vulnerable_s": time_in("VULNERABLE"),
        "time_recovering_s": time_in("RECOVERING"),
        "first_meta_s": first_meta_s,
        "final_mode": str(m["mode"].iloc[-1]),
        "min_admission": float(m["admission_rate"].min()),
        "min_pool": int(m["pool_size"].min()),
        "max_score": float(m["score"].max()),
        "mode_counts": m["mode"].value_counts().to_dict(),
    }


def summarize(tag: str, job_dir: Path) -> dict:
    job_m = load_job_metrics(job_dir / "job.csv")
    series = load_series(job_dir / "job.csv", job_dir / "gc.csv")
    rec = recovery_metrics(job_dir / "mapek.csv")
    return {
        "tag": tag,
        "job": job_m,
        "series": series,
        "recovery": rec,
        "qlen_max": float(series["qlen"].max()),
        "qlen_mean": float(series["qlen"].mean()),
        "gct_sum": float(series["GCT_ms"].sum()),
        "gct_max": float(series["GCT_ms"].max()),
    }


def plot_comparison(base: dict, adap: dict, out_dir: Path, title_suffix: str = ""):
    plt.style.use("ggplot")
    fig, axes = plt.subplots(3, 1, figsize=(11, 8.5), sharex=False)

    for ax, key, ylabel in [
        (axes[0], "qlen", "Queue length"),
        (axes[1], "latency_ms", "Latency (ms)"),
        (axes[2], "GCT_ms", "GC duration (ms / s)"),
    ]:
        b = base["series"]
        a = adap["series"]
        # normalize time to start after warmup-ish for readability
        bt = b["timestamp"] - b["timestamp"].iloc[0]
        at = a["timestamp"] - a["timestamp"].iloc[0]
        ax.plot(bt, b[key], label="MAPEK=0 (baseline)", linewidth=1.4)
        ax.plot(at, a[key], label="MAPEK=1 (adaptive)", linewidth=1.4, alpha=0.9)
        ax.set_ylabel(ylabel)
        ax.legend(loc="upper right", fontsize=9)

    axes[2].set_xlabel("Time from first sample (s)")
    fig.suptitle(f"GC metastability A/B{title_suffix}", fontsize=13)
    fig.tight_layout()
    out = out_dir / "ab_comparison.png"
    fig.savefig(out, dpi=140, bbox_inches="tight")
    plt.close(fig)
    return out


def plot_controller(adap: dict, out_dir: Path):
    mapek_path = None
    # series alone isn't enough; re-read from recovery companion if needed
    # Caller passes adap with tag; we look next to job via stored path in summary later.
    pass


def plot_mapek(mapek_path: Path, out_dir: Path):
    m = pd.read_csv(mapek_path)
    m["t_s"] = (m["wall_ms"] - m["wall_ms"].iloc[0]) / 1000.0
    mode_code = {n: i for i, n in enumerate(["NORMAL", "VULNERABLE", "RECOVERING", "METASTABLE"])}
    m["mode_i"] = m["mode"].map(mode_code)

    plt.style.use("ggplot")
    fig, axes = plt.subplots(3, 1, figsize=(11, 7.5), sharex=True)
    axes[0].plot(m["t_s"], m["queue_delay_ms"], color="#1f77b4")
    axes[0].set_ylabel("Queue delay (ms)")
    axes[1].plot(m["t_s"], m["admission_rate"], label="admission_rate")
    axes[1].plot(m["t_s"], m["pool_size"] / 100.0, label="pool_size/100")
    axes[1].legend(fontsize=9)
    axes[1].set_ylabel("Control knobs")
    axes[2].step(m["t_s"], m["mode_i"], where="post")
    axes[2].set_yticks(list(mode_code.values()))
    axes[2].set_yticklabels(list(mode_code.keys()), fontsize=8)
    axes[2].set_ylabel("Mode")
    axes[2].set_xlabel("Controller time (s)")
    fig.suptitle("MAPE-K controller trace", fontsize=13)
    fig.tight_layout()
    out = out_dir / "mapek_controller.png"
    fig.savefig(out, dpi=140, bbox_inches="tight")
    plt.close(fig)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--baseline", required=True)
    ap.add_argument("--adaptive", required=True)
    ap.add_argument("--out", default="analysis-ab")
    ap.add_argument("--label", default="")
    args = ap.parse_args()

    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)

    base = summarize("mapek0", Path(args.baseline))
    adap = summarize("mapek1", Path(args.adaptive))

    # drop heavy series from JSON
    summary = {
        "label": args.label,
        "baseline": {
            "job": base["job"],
            "recovery": base["recovery"],
            "qlen_max": base["qlen_max"],
            "qlen_mean": base["qlen_mean"],
            "gct_sum_ms": base["gct_sum"],
            "gct_max_ms": base["gct_max"],
        },
        "adaptive": {
            "job": adap["job"],
            "recovery": adap["recovery"],
            "qlen_max": adap["qlen_max"],
            "qlen_mean": adap["qlen_mean"],
            "gct_sum_ms": adap["gct_sum"],
            "gct_max_ms": adap["gct_max"],
        },
    }

    # Improvement ratios (baseline / adaptive for "lower is better" metrics)
    def ratio(b, a):
        if a and a > 0 and not np.isnan(b) and not np.isnan(a):
            return b / a
        return None

    summary["improvement"] = {
        "latency_p50_x": ratio(base["job"]["lat_p50"], adap["job"]["lat_p50"]),
        "latency_p95_x": ratio(base["job"]["lat_p95"], adap["job"]["lat_p95"]),
        "qlen_max_x": ratio(base["qlen_max"], adap["qlen_max"]),
        "gct_sum_x": ratio(base["gct_sum"], adap["gct_sum"]),
    }

    suffix = f" — {args.label}" if args.label else ""
    fig1 = plot_comparison(base, adap, out_dir, suffix)
    fig2 = plot_mapek(Path(args.adaptive) / "mapek.csv", out_dir)

    with open(out_dir / "ab_summary.json", "w") as f:
        json.dump(summary, f, indent=2)

    # Markdown table for thesis notes
    lines = [
        f"# A/B summary{suffix}",
        "",
        "| Métrica | MAPEK=0 | MAPEK=1 | Mejora |",
        "|---------|--------:|--------:|-------:|",
        f"| Latencia p50 (ms) | {base['job']['lat_p50']:.1f} | {adap['job']['lat_p50']:.1f} | ×{summary['improvement']['latency_p50_x']:.0f} |"
        if summary["improvement"]["latency_p50_x"]
        else "",
        f"| Latencia p95 (ms) | {base['job']['lat_p95']:.1f} | {adap['job']['lat_p95']:.1f} | ×{summary['improvement']['latency_p95_x']:.0f} |"
        if summary["improvement"]["latency_p95_x"]
        else "",
        f"| Cola máx | {base['qlen_max']:.0f} | {adap['qlen_max']:.0f} | ×{summary['improvement']['qlen_max_x']:.0f} |",
        f"| GCT total (ms) | {base['gct_sum']:.0f} | {adap['gct_sum']:.0f} | ×{summary['improvement']['gct_sum_x']:.1f} |",
        f"| Rechazadas (%) | {base['job']['reject_pct']:.1f} | {adap['job']['reject_pct']:.1f} | — |",
        f"| Recovery tras 1er METASTABLE (s) | n/a | {adap['recovery']['recovery_s']} | — |",
        f"| Tiempo en METASTABLE (s) | n/a | {adap['recovery']['time_metastable_s']:.1f} | — |",
        f"| Modo final | n/a | {adap['recovery']['final_mode']} | — |",
        "",
        f"Figuras: `{fig1.name}`, `{fig2.name}`",
    ]
    (out_dir / "ab_summary.md").write_text("\n".join([ln for ln in lines if ln is not None]) + "\n")

    print(json.dumps(summary, indent=2))
    print(f"Wrote {out_dir}/ab_comparison.png")
    print(f"Wrote {out_dir}/mapek_controller.png")
    print(f"Wrote {out_dir}/ab_summary.md")


if __name__ == "__main__":
    main()
