#!/usr/bin/env bash
# Copia resultados del PVC a una carpeta local (equivale a docker cp).
# Uso: ./fetch-results.sh [destino]
set -euo pipefail

NS="gc-metastability"
DEST="${1:-./results-$(date +%Y%m%d-%H%M%S)}"
mkdir -p "${DEST}"

echo "==> Lanzando pod auxiliar para leer el PVC..."
kubectl -n "${NS}" delete pod results-fetcher --ignore-not-found
kubectl -n "${NS}" run results-fetcher \
  --image=busybox:1.36 \
  --restart=Never \
  --overrides='{
    "spec": {
      "containers": [{
        "name": "results-fetcher",
        "image": "busybox:1.36",
        "command": ["sleep", "3600"],
        "volumeMounts": [{"name": "results", "mountPath": "/results"}]
      }],
      "volumes": [{
        "name": "results",
        "persistentVolumeClaim": {"claimName": "gc-results"}
      }]
    }
  }'

kubectl -n "${NS}" wait --for=condition=Ready pod/results-fetcher --timeout=60s
kubectl -n "${NS}" cp "results-fetcher:/results/." "${DEST}/"
kubectl -n "${NS}" delete pod results-fetcher --ignore-not-found

echo "==> Resultados en ${DEST}:"
ls -la "${DEST}"
