#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."

echo "============================================================================"
echo " Building ssclab-benchmark and resolving Maven classpath (SSC-LP 5.1.3 vs ojAlgo 58.2.0)..."
echo "============================================================================"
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
