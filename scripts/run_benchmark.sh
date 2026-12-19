#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."

echo "============================================================================"
echo " Building ssclab-benchmark and resolving Maven classpath (SSC-LP 5.1.4 vs ojAlgo 58.2.0)..."
echo "============================================================================"
JAVA_MAJOR="$(java -version 2>&1 | awk -F'[".]' '/version/ {print $2; exit}')"
if [ "${JAVA_MAJOR:-0}" -ge 24 ] 2>/dev/null; then
    export MAVEN_OPTS="${MAVEN_OPTS:-} --sun-misc-unsafe-memory-access=allow"
fi
mvn -q compile dependency:build-classpath -Dmdep.outputFile=target/bench-cp.txt

DEPS_CP="$(cat target/bench-cp.txt)"
FULL_CP="target/classes:${DEPS_CP}"

exec java -Xmx512m -cp "${FULL_CP}" org.ssclab.benchmark.MiplibBenchmarkRunner \
    --dir=resource/bench_104 \
    --timeoutSec=300 \
    --threads=8 \
    --xmx=8g \
    --warmup=true \
    --out=results/miplib_ssc_vs_ojalgo.csv \
    "$@"
