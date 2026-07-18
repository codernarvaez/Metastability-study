#!/bin/bash
# Run GC metastability experiment inside a local Docker container.
# Usage:
#   ./run.sh <rps> <trigger_ms> <exp_dur_s> <auto_detect> <maxheap> [mapek_enable]
# Example (paper load-spike, MAPE-K on):
#   ./run.sh 220 -1 1200 0 256m 1
# Baseline without controller:
#   ./run.sh 220 -1 1200 0 256m 0

set -euo pipefail

rps=${1:?rps required}
trigger_duration=${2:?trigger_duration_ms required}
experiment_duration=${3:?experiment_duration_s required}
auto_detection_enabled=${4:?auto_detect 0|1 required}
maxheapsize=${5:?maxheap e.g. 256m required}
mapek_enabled=${6:-1}

image_name="exp"
container_name="exp_container"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "${SCRIPT_DIR}"

# Optional local venv for post-run analyze/plot (does not affect the container JDK)
if [ -d "${SCRIPT_DIR}/.venv" ]; then
  # shellcheck disable=SC1091
  source "${SCRIPT_DIR}/.venv/bin/activate"
  echo "==> Using Python venv: ${VIRTUAL_ENV}"
elif [ ! -d "${SCRIPT_DIR}/.venv" ]; then
  echo "==> Tip: python3 -m venv .venv && .venv/bin/pip install -r requirements.txt"
fi

DOCKER=(docker)
if ! docker info >/dev/null 2>&1; then
  if command -v sudo >/dev/null 2>&1; then
    DOCKER=(sudo docker)
  else
    echo "ERROR: cannot talk to Docker daemon" >&2
    exit 1
  fi
fi

# Clean previous container only (no global volume/image prune)
${DOCKER[@]} stop "${container_name}" 2>/dev/null || true
${DOCKER[@]} rm "${container_name}" 2>/dev/null || true

# Fresh host-side outputs (Java also wipes inside the container)
rm -f job.csv gc.csv gc.log mapek.csv exp_record.csv experiment.log measurement.csv measurement_plots.png

${DOCKER[@]} create -it -m=1g --name "${container_name}" "${image_name}" /bin/bash
${DOCKER[@]} start "${container_name}"
${DOCKER[@]} cp GCMetastability.java "${container_name}:/gc_artifacts/GCMetastability.java"
sleep 2

${DOCKER[@]} exec "${container_name}" /bin/bash -c "
set -e
cd /gc_artifacts
rm -f job.csv gc.csv gc.log mapek.csv exp_record.csv
javac GCMetastability.java
java -XX:MaxHeapSize=${maxheapsize} \
  -XX:+CrashOnOutOfMemoryError \
  -XX:+PrintGC -XX:+PrintGCDetails -XX:+PrintGCTimeStamps \
  -XX:+PrintGCApplicationStoppedTime \
  -Xloggc:gc.log \
  GCMetastability ${rps} ${trigger_duration} ${experiment_duration} ${auto_detection_enabled} ${mapek_enabled} &
sleep 2
vmid=\$(jps | grep GCMetastability | awk '{print \$1}')
if [ -z \"\${vmid}\" ]; then
  echo 'ERROR: GCMetastability JVM not found' >&2
  exit 1
fi
jstat -gcutil -t \${vmid} 100 > gc.csv
"

${DOCKER[@]} cp "${container_name}:/gc_artifacts/job.csv" . 2>/dev/null || true
${DOCKER[@]} cp "${container_name}:/gc_artifacts/gc.log" . 2>/dev/null || true
${DOCKER[@]} cp "${container_name}:/gc_artifacts/gc.csv" . 2>/dev/null || true
${DOCKER[@]} cp "${container_name}:/gc_artifacts/mapek.csv" . 2>/dev/null || true
${DOCKER[@]} cp "${container_name}:/gc_artifacts/exp_record.csv" . 2>/dev/null || true

echo "==> Artifacts:"
ls -la job.csv gc.csv gc.log mapek.csv 2>/dev/null || true
echo "==> Analyze with: ./analyze.py job.csv gc.csv && ./plot.py"
