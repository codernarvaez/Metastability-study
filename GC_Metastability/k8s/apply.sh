#!/usr/bin/env bash
# Genera ConfigMaps desde archivos locales y aplica todo el manifiesto.
# Uso:
#   ./apply.sh              # despliega con parámetros por defecto
#   EXP_DUR=120 ./apply.sh  # prueba corta (~2 min de experimento + warmup)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
NS="gc-metastability"

echo "==> [1/5] Namespace"
kubectl apply -f "${SCRIPT_DIR}/00-namespace.yaml"

echo "==> [2/5] ConfigMap con el código Java"
kubectl -n "${NS}" create configmap gc-source \
  --from-file=GCMetastability.java="${ROOT_DIR}/GCMetastability.java" \
  --dry-run=client -o yaml | kubectl apply -f -

echo "==> [3/5] ConfigMap con entrypoint.sh"
kubectl -n "${NS}" create configmap gc-entrypoint \
  --from-file=entrypoint.sh="${SCRIPT_DIR}/entrypoint.sh" \
  --dry-run=client -o yaml | kubectl apply -f -

echo "==> [4/5] PVC para resultados"
kubectl apply -f "${SCRIPT_DIR}/01-pvc.yaml"

echo "==> [5/5] Job del experimento"
# Si ya existe un Job previo, lo borramos (Jobs son inmutables)
kubectl -n "${NS}" delete job gc-experiment --ignore-not-found
kubectl apply -f "${SCRIPT_DIR}/02-job.yaml"

echo
echo "Desplegado. Sigue el progreso con:"
echo "  kubectl -n ${NS} get pods -w"
echo "  kubectl -n ${NS} logs -f job/gc-experiment"
