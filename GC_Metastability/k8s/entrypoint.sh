#!/bin/bash
# entrypoint del Job: equivalente a lo que hacía run.sh dentro del contenedor Docker
set -euo pipefail

WORK_DIR="/tmp/gc_artifacts"
mkdir -p "${WORK_DIR}" /results
# No mezclar resultados de corridas anteriores en el PVC
rm -f /results/*

cp /gc_artifacts/GCMetastability.java "${WORK_DIR}/"
cd "${WORK_DIR}"

echo "==> Compilando GCMetastability.java"
javac GCMetastability.java

RPS="${RPS:-220}"
TRIGGER_DUR="${TRIGGER_DUR:--1}"
EXP_DUR="${EXP_DUR:-1200}"
AUTO_DETECT="${AUTO_DETECT:-0}"
MAX_HEAP="${MAX_HEAP:-256m}"
MAPEK="${MAPEK:-1}"

echo "==> Parámetros: RPS=${RPS} TRIGGER=${TRIGGER_DUR} DUR=${EXP_DUR}s HEAP=${MAX_HEAP} MAPEK=${MAPEK}"

rm -f job.csv gc.csv gc.log mapek.csv exp_record.csv

java \
  -XX:MaxHeapSize="${MAX_HEAP}" \
  -XX:+CrashOnOutOfMemoryError \
  -XX:+PrintGC \
  -XX:+PrintGCDetails \
  -XX:+PrintGCTimeStamps \
  -XX:+PrintGCApplicationStoppedTime \
  -Xloggc:gc.log \
  GCMetastability "${RPS}" "${TRIGGER_DUR}" "${EXP_DUR}" "${AUTO_DETECT}" "${MAPEK}" \
  > experiment.log 2>&1 &

JAVA_PID=$!
sleep 3

VMID=$(jps | grep GCMetastability | awk '{print $1}')
if [ -z "${VMID}" ]; then
  echo "ERROR: no se encontró el proceso GCMetastability"
  cat experiment.log || true
  wait "${JAVA_PID}" || true
  exit 1
fi

echo "==> Monitoreando GC con jstat (pid=${VMID})"
jstat -gcutil -t "${VMID}" 100 > gc.csv &
JSTAT_PID=$!

tail -F experiment.log &
TAIL_PID=$!

# GCMetastability llama System.exit(0) al terminar → la JVM sí sale sola.
# Polling en bash (la imagen no trae GNU timeout).
# Paper-like (1200s) + backlog/GC puede superar mucho la duración nominal
MAX_WAIT=$(( EXP_DUR + 3600 ))
ELAPSED=0
JAVA_EXIT=0
while kill -0 "${JAVA_PID}" 2>/dev/null; do
  sleep 5
  ELAPSED=$((ELAPSED + 5))
  if [ "${ELAPSED}" -ge "${MAX_WAIT}" ]; then
    echo "==> Timeout ${MAX_WAIT}s; forzando cierre"
    kill -9 "${JAVA_PID}" 2>/dev/null || true
    JAVA_EXIT=124
    break
  fi
done

if [ "${JAVA_EXIT}" -eq 0 ]; then
  set +e
  wait "${JAVA_PID}"
  JAVA_EXIT=$?
  set -e
  echo "==> JVM terminó con código ${JAVA_EXIT}"
fi

kill "${JSTAT_PID}" "${TAIL_PID}" 2>/dev/null || true
sleep 1

cp -v job.csv gc.csv gc.log experiment.log /results/ 2>/dev/null || true
[ -f mapek.csv ] && cp -v mapek.csv /results/ || true
[ -f exp_record.csv ] && cp -v exp_record.csv /results/ || true

echo "==> Resultados en /results:"
ls -la /results/
[ -f /results/job.csv ] && echo "job.csv líneas: $(wc -l < /results/job.csv | tr -d ' ')"

# System.exit(0) → wait suele devolver 0; códigos >128 son señales
if [ "${JAVA_EXIT}" -eq 0 ] || [ "${JAVA_EXIT}" -eq 143 ] || [ "${JAVA_EXIT}" -eq 137 ]; then
  # 143=SIGTERM, 137=SIGKILL — si hay job.csv válido, consideramos OK
  if [ -f /results/job.csv ] && [ "$(wc -l < /results/job.csv | tr -d ' ')" -gt 100 ]; then
    exit 0
  fi
fi
exit "${JAVA_EXIT}"
