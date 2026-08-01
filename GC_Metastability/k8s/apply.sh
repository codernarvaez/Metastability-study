#!/usr/bin/env bash
# Genera ConfigMaps desde archivos locales y aplica todo el manifiesto.
# Uso:
#   ./apply.sh
#   MAPEK=0 ./apply.sh          # baseline sin controlador
#   MAPEK=1 RPS=100 EXP_DUR=60 ./apply.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
NS="gc-metastability"
MAPEK="${MAPEK:-1}"
RPS="${RPS:-100}"
EXP_DUR="${EXP_DUR:-60}"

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

echo "==> [5/5] Job del experimento (MAPEK=${MAPEK} RPS=${RPS} EXP_DUR=${EXP_DUR})"
kubectl -n "${NS}" delete job gc-experiment --ignore-not-found
# Parchea env del Job sin editar el YAML en disco de forma permanente
sed -e "s/value: \"[0-9][0-9]*\"  *# demo. Paper: \"220\"/value: \"${RPS}\"         # demo. Paper: \"220\"/" \
    -e "s/value: \"[0-9][0-9]*\"  *# demo. Paper: \"1200\"/value: \"${EXP_DUR}\"          # demo. Paper: \"1200\"/" \
    -e "s/value: \"[01]\"  *# 1=MAPE-K.*/value: \"${MAPEK}\"              # 1=MAPE-K on, 0=baseline pool fijo/" \
    "${SCRIPT_DIR}/02-job.yaml" | kubectl apply -f -

echo
echo "Desplegado. Sigue el progreso con:"
echo "  kubectl -n ${NS} get pods -w"
echo "  kubectl -n ${NS} logs -f job/gc-experiment"
