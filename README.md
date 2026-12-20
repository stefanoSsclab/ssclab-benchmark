# SSCLab MILP Benchmark (`SSC-LP` vs `ojAlgo`)

A transparent, self-contained, and reproducible **MIPLIB 2017** Mixed-Integer Linear Programming (MILP) benchmark harness comparing two open-source pure-Java solvers:

- **SSC-LP `5.1.5`** (`org.ssclab:SSC-LP:5.1.5`, configured in `pom.xml`)
- **ojAlgo `58.2.0`** (`org.ojalgo:ojalgo:58.2.0`, configured in `pom.xml`)

Both dependencies are resolved automatically from Maven Central, and all **104 MIPLIB `.mps` instances** are already included in `resource/bench_104/`.

----

## Quick Start (3 Commands)

**Requirements:** Java 22+ (required by `ojAlgo 58.2.0`) and Apache Maven 3.8+.

### Linux / macOS
```bash
git clone https://github.com/stefanoSsclab/ssclab-benchmark.git
cd ssclab-benchmark
./scripts/run_benchmark.sh --dir=./resource/bench_104 --timeoutSec=300 --threads=8 --xmx=8g --warmup=true
```
*(If needed, run `chmod +x scripts/run_benchmark.sh` first. Want a quick 5-instance smoke test? Append `--limit=5`.)*

### Windows
```bat
git clone https://github.com/stefanoSsclab/ssclab-benchmark.git
cd ssclab-benchmark
scripts\run_benchmark.bat --dir=.\resource\bench_104 --timeoutSec=300 --threads=8 --xmx=8g --warmup=true
```

### Eclipse
Import via **File -> Import -> Maven -> Existing Maven Projects** and select this directory (use a JDK 22+ runtime).

---

## Fairness & Methodology

To keep the comparison as symmetric and reproducible as possible:

1. **Identical native `.mps` input**: both solvers parse the exact same raw MIPLIB `.mps` file using their own native MPS parser (no cross-solver translation or pre-presolving bias).
2. **Isolated child JVM per `(solver, instance)`**: every run executes inside a fresh child JVM process (`SingleProblemWorker`) with identical `-Xmx` heap size, thread limit (`--threads`), and hard wall-clock timeout (`--timeoutSec`). This prevents GC, memory, or cross-solver JIT interference.
3. **Symmetric pre-timer micro warm-up (`--warmup=true`)**: before starting `t0 = System.nanoTime()`, each child JVM solves a tiny 2-variable dummy MILP in memory using the active solver. This keeps initial class-loading out of the timed region for both solvers while preserving full per-instance process isolation.
4. **Separate `Parse` and `Solve` timings**: the CSV and summary report both **Solve Time** and **Total Time (`Parse + Solve`)**.
5. **Independent objective verification**: whenever both solvers report `OPTIMAL`, their objective values are cross-checked (`|z1 - z2| <= 1e-4 * (1 + |z1|)`).
6. **Standard MILP statistics**: the summary computes **Shifted Geometric Mean (+1s & +10s)**, Median, Arithmetic Mean, Total Sum, **PAR-2**, **Mean CV across runs**, and Head-to-Head Wins — both across **all common optimal instances** and across the **non-trivial subset (`>= 1.0 s`)**.

---

## CLI Options
| Option | Default | Description |
| :--- | :--- | :--- |
| `--dir=<path>` | `resource/bench_104` | Directory containing `.mps` files |
| `--timeoutSec=<n>` | `300` | Hard wall-clock timeout per `(solver, problem)` in seconds |
| `--threads=<n>` | `8` | Thread budget passed to both SSC-LP and ojAlgo |
| `--xmx=<size>` | `8g` | JVM max heap size for each child worker |
| `--warmup=<bool>` | `true` | Run symmetric 2-variable dummy MILP before timing |
| `--out=<path>` | `results/miplib_ssc_vs_ojalgo.csv` | Output CSV file (also writes `*_summary.txt`) |
| `--limit=<n>` | `0` | Max number of `.mps` files to run (`0` = all) |
| `--maxSizeMb=<d>` | `0` | Optional file size cap in MB (`0` = no limit) |
| `--resume=<bool>` | `true` | Skip instances already recorded in `--out` CSV |

---

## Running on Google Colab

See [colab/benchmark_java_colab.ipynb](colab/benchmark_java_colab.ipynb) for a ready-to-run Colab notebook (recommended runtime: **CPU + High-RAM**) that installs OpenJDK 22, reads the `SSC-LP` and `ojAlgo` versions automatically from `pom.xml`, fetches them from Maven Central, and streams live results directly to Google Drive.

---

## License

This benchmark harness is released under the **Apache License 2.0**.
**ojAlgo** is © Optimatika (MIT License); **SSC-LP** is © SSCLab (Apache 2.0 / GPLv3); **MIPLIB 2017** instances are maintained by ZIB Berlin.
