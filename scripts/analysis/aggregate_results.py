"""Aggregate multi-run MIPLIB benchmark CSVs using Polars and export static JSONs for the web page.

Rules:
- Automatically discovers all `results/*_run*` folders containing a `.csv` file.
- For each solver and instance, the aggregated status is OPTIMAL **only if** the solver
  reached OPTIMAL in ALL discovered runs (N/N) with consistent objective values (within 1e-4).
  If any single run fails, times out, is missing, or disagrees on the objective, that solver's
  aggregated status for that instance is marked non-optimal (TIMEOUT / ERROR / FAILED).
- Aggregated timings per instance are the arithmetic mean across all runs (with std & median
  also stored for transparency).
- Exports:
    * results/aggregated/benchmark_data.json
    * results/aggregated/benchmark_console_log.json
    * results/aggregated/aggregated_instances.csv
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import json
import math
from pathlib import Path
import re
import shutil
import sys

import polars as pl


# Solver versions shown in aggregated JSON and console tables
SSC_VERSION = "5.1.5"
OJALGO_VERSION = "58.2.0"

OBJ_ABS_TOL = 1e-4
OBJ_REL_TOL = 1e-4
NON_TRIVIAL_MS = 1000.0


def _natural_run_key(path: Path) -> tuple[int, str]:
    m = re.search(r"run(\d+)$", path.name, re.IGNORECASE)
    return (int(m.group(1)) if m else 999999, path.name.lower())


def discover_run_dirs(results_dir: Path, pattern: str) -> list[Path]:
    dirs = [p for p in results_dir.glob(pattern) if p.is_dir() and list(p.glob("*.csv"))]
    return sorted(dirs, key=_natural_run_key)


def parse_console_metadata(log_path: Path | None) -> dict[str, object]:
    meta: dict[str, object] = {
        "ssc_version": SSC_VERSION,
        "ojalgo_version": OJALGO_VERSION,
        "os_info": "Ubuntu Linux (x86_64)",
        "cpu_info": "AMD EPYC 7B12 (8 vCPU)",
        "ram_info": "50 GiB RAM",
        "java_version": "OpenJDK 22.0.2",
        "threads": 8,
        "xmx": "8g",
        "timeout_sec": 300,
        "warmup": True,
        "started_at": "",
    }
    if log_path is None or not log_path.is_file():
        return meta

    text = log_path.read_text(encoding="utf-8", errors="replace")
    header_lines = text.splitlines()[:25]
    for line in header_lines:
        if line.strip().startswith("Started"):
            meta["started_at"] = line.split(":", 1)[1].strip()
        elif line.strip().startswith("OS / CPUs"):
            meta["os_info"] = line.split(":", 1)[1].strip()
        elif line.strip().startswith("Java"):
            meta["java_version"] = line.split(":", 1)[1].strip()
        elif line.strip().startswith("Timeout"):
            m = re.search(r"(\d+)\s*s", line)
            if m:
                meta["timeout_sec"] = int(m.group(1))
        elif line.strip().startswith("Config"):
            mt = re.search(r"threads=(\d+)", line)
            mx = re.search(r"heap=-Xmx([^\s|]+)", line)
            mw = re.search(r"warmup=(true|false)", line, re.IGNORECASE)
            if mt:
                meta["threads"] = int(mt.group(1))
            if mx:
                meta["xmx"] = mx.group(1)
            if mw:
                meta["warmup"] = mw.group(1).lower() == "true"
    return meta


def obj_close(a: float | None, b: float | None) -> bool:
    if a is None or b is None or math.isnan(a) or math.isnan(b):
        return False
    diff = abs(a - b)
    scale = max(1.0, abs(a), abs(b))
    return diff <= OBJ_ABS_TOL or (diff / scale) <= OBJ_REL_TOL


STATUS_SEVERITY: dict[str, int] = {
    "OPTIMAL": 0,
    "INFEASIBLE": 1,
    "TIMEOUT": 2,
    "FAILED": 3,
    "OOM": 4,
    "ERROR": 5,
}


def resolve_solver_status(
    statuses: list[str],
    objs: list[float | None],
    num_runs: int,
) -> tuple[str, int, float | None, str]:
    """Return (agg_status, opt_count, mean_obj, note).

    Strict rule:
    - OPTIMAL only if present in all N runs, OPTIMAL in all N runs, and all
      objective values agree within tolerance.
    - For mixed outcomes across runs, always keep the worst status according to
      severity: ERROR > OOM > FAILED > TIMEOUT > INFEASIBLE > OPTIMAL.
    """
    present = len(statuses)
    opt_cnt = sum(1 for s in statuses if s == "OPTIMAL")
    inf_cnt = sum(1 for s in statuses if s == "INFEASIBLE")
    valid_objs = [v for v in objs if v is not None and not math.isnan(v)]

    if present < num_runs:
        return "FAILED", opt_cnt, None, f"Missing in {num_runs - present}/{num_runs} run(s)"

    if opt_cnt == num_runs:
        if valid_objs and all(obj_close(valid_objs[0], v) for v in valid_objs[1:]):
            return "OPTIMAL", opt_cnt, sum(valid_objs) / len(valid_objs), ""
        if not valid_objs:
            return "OPTIMAL", opt_cnt, None, ""
        return "ERROR", opt_cnt, None, "Objective mismatch across runs"

    if inf_cnt == num_runs:
        return "INFEASIBLE", 0, None, ""

    unique_st = set(statuses)
    if len(unique_st) == 1:
        st = next(iter(unique_st))
        return st, opt_cnt, None, ""

    # Mixed runs -> take the worst status by severity (ERROR > OOM > FAILED > TIMEOUT > ...)
    worst = max(statuses, key=lambda s: STATUS_SEVERITY.get(s, 5))
    return worst, opt_cnt, None, f"Mixed across runs -> {worst} ({', '.join(statuses)})"


def shifted_geo_mean(vals: list[float], shift: float) -> float:
    if not vals:
        return 0.0
    return math.exp(sum(math.log(max(0.0, v) + shift) for v in vals) / len(vals)) - shift


def calc_median(vals: list[float]) -> float:
    if not vals:
        return 0.0
    s = sorted(vals)
    mid = len(s) // 2
    return s[mid] if len(s) % 2 == 1 else 0.5 * (s[mid - 1] + s[mid])


def compute_h2h_metrics(rows: list[dict], mode: str, num_runs: int) -> dict[str, object]:
    """Compute Head-to-Head metrics for mode in {'total', 'solve'} over common optimal rows."""
    k_ssc = "ssc_total_ms" if mode == "total" else "ssc_solve_ms"
    k_oj = "oj_total_ms" if mode == "total" else "oj_solve_ms"
    k_ssc_std = "ssc_std_ms" if mode == "total" else "ssc_solve_std_ms"
    k_oj_std = "oj_std_ms" if mode == "total" else "oj_solve_std_ms"

    ssc_s = [float(r[k_ssc]) / 1000.0 for r in rows]
    oj_s = [float(r[k_oj]) / 1000.0 for r in rows]
    n = len(rows)

    ssc_wins = sum(1 for a, b in zip(ssc_s, oj_s) if a < b)
    oj_wins = sum(1 for a, b in zip(ssc_s, oj_s) if b < a)
    ties = n - ssc_wins - oj_wins

    def _ratio(o: float, s: float) -> float | None:
        return round(o / s, 4) if s > 1e-9 else None

    sum_s, sum_o = sum(ssc_s), sum(oj_s)
    mean_s = sum_s / n if n else 0.0
    mean_o = sum_o / n if n else 0.0
    med_s, med_o = calc_median(ssc_s), calc_median(oj_s)
    sgm1_s, sgm1_o = shifted_geo_mean(ssc_s, 1.0), shifted_geo_mean(oj_s, 1.0)
    sgm10_s, sgm10_o = shifted_geo_mean(ssc_s, 10.0), shifted_geo_mean(oj_s, 10.0)

    mean_cv_s: float | None = None
    mean_cv_o: float | None = None
    if num_runs >= 2 and n > 0:
        cvs_s = [100.0 * float(r[k_ssc_std]) / float(r[k_ssc]) for r in rows if float(r[k_ssc]) > 0.0]
        cvs_o = [100.0 * float(r[k_oj_std]) / float(r[k_oj]) for r in rows if float(r[k_oj]) > 0.0]
        if cvs_s:
            mean_cv_s = round(sum(cvs_s) / len(cvs_s), 2)
        if cvs_o:
            mean_cv_o = round(sum(cvs_o) / len(cvs_o), 2)

    return {
        "count": n,
        "ssc_wins": ssc_wins,
        "oj_wins": oj_wins,
        "ties": ties,
        "sum_ssc_s": round(sum_s, 3),
        "sum_oj_s": round(sum_o, 3),
        "sum_ratio": _ratio(sum_o, sum_s),
        "mean_ssc_s": round(mean_s, 3),
        "mean_oj_s": round(mean_o, 3),
        "mean_ratio": _ratio(mean_o, mean_s),
        "median_ssc_s": round(med_s, 3),
        "median_oj_s": round(med_o, 3),
        "median_ratio": _ratio(med_o, med_s),
        "sgm_1s_ssc": round(sgm1_s, 3),
        "sgm_1s_oj": round(sgm1_o, 3),
        "sgm_1s_ratio": _ratio(sgm1_o, sgm1_s),
        "sgm_10s_ssc": round(sgm10_s, 3),
        "sgm_10s_oj": round(sgm10_o, 3),
        "sgm_10s_ratio": _ratio(sgm10_o, sgm10_s),
        "mean_cv_ssc_pct": mean_cv_s,
        "mean_cv_oj_pct": mean_cv_o,
    }


def main() -> int:
    repo_root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser(description="Aggregate MIPLIB benchmark runs with Polars.")
    parser.add_argument("--results-dir", type=Path, default=repo_root / "results", help="Parent results directory")
    parser.add_argument("--pattern", type=str, default="*_run*", help="Glob pattern for run folders inside results-dir")
    parser.add_argument("--out-dir", type=Path, default=repo_root / "results" / "aggregated", help="Output directory for JSON/CSV")
    parser.add_argument("--copy-to-web", type=Path, default=None, help="Optional web folder to also copy benchmark_*.json into")
    args = parser.parse_args()

    run_dirs = discover_run_dirs(args.results_dir, args.pattern)
    if not run_dirs:
        print(f"[ERROR] No run directories matching '{args.pattern}' with CSV files found in {args.results_dir}")
        return 1

    num_runs = len(run_dirs)
    print(f"Discovered {num_runs} run folder(s): {[d.name for d in run_dirs]}")

    frames: list[pl.DataFrame] = []
    console_logs: list[dict[str, str]] = []
    first_log_path: Path | None = None

    schema_overrides = {
        "problem": pl.String,
        "size_kb": pl.Int64,
        "ssc_status": pl.String,
        "ssc_raw": pl.String,
        "ssc_obj": pl.Float64,
        "ssc_parse_ms": pl.Float64,
        "ssc_solve_ms": pl.Float64,
        "ssc_total_ms": pl.Float64,
        "ssc_detail": pl.String,
        "oj_status": pl.String,
        "oj_raw": pl.String,
        "oj_obj": pl.Float64,
        "oj_parse_ms": pl.Float64,
        "oj_solve_ms": pl.Float64,
        "oj_total_ms": pl.Float64,
        "oj_detail": pl.String,
        "both_optimal": pl.String,
        "obj_match": pl.String,
        "speedup_oj_over_ssc": pl.Float64,
    }

    for r_idx, rdir in enumerate(run_dirs, start=1):
        csv_file = sorted(rdir.glob("*.csv"))[0]
        df = pl.read_csv(
            csv_file,
            schema_overrides=schema_overrides,
            null_values=["", "NaN", "nan"],
            ignore_errors=False,
        ).with_columns(
            pl.lit(r_idx).alias("run_idx"),
            pl.lit(rdir.name).alias("run_name"),
        )
        frames.append(df)

        logs = sorted(rdir.glob("*console*.log"))
        if logs:
            if first_log_path is None:
                first_log_path = logs[0]
            console_logs.append({
                "run_name": rdir.name,
                "file_name": logs[0].name,
                "content": logs[0].read_text(encoding="utf-8", errors="replace"),
            })

    all_df = pl.concat(frames, how="vertical_relaxed")

    # Polars aggregation per problem across all runs
    grouped = (
        all_df.group_by("problem")
        .agg([
            pl.col("size_kb").first().alias("size_kb"),
            pl.len().alias("runs_present"),
            pl.col("ssc_status").alias("ssc_statuses"),
            pl.col("ssc_obj").alias("ssc_objs"),
            pl.col("ssc_parse_ms").mean().alias("ssc_parse_ms_mean"),
            pl.col("ssc_solve_ms").mean().alias("ssc_solve_ms_mean"),
            pl.col("ssc_solve_ms").std().fill_null(0.0).alias("ssc_solve_ms_std"),
            pl.col("ssc_total_ms").mean().alias("ssc_total_ms_mean"),
            pl.col("ssc_total_ms").std().fill_null(0.0).alias("ssc_total_ms_std"),
            pl.col("oj_status").alias("oj_statuses"),
            pl.col("oj_obj").alias("oj_objs"),
            pl.col("oj_parse_ms").mean().alias("oj_parse_ms_mean"),
            pl.col("oj_solve_ms").mean().alias("oj_solve_ms_mean"),
            pl.col("oj_solve_ms").std().fill_null(0.0).alias("oj_solve_ms_std"),
            pl.col("oj_total_ms").mean().alias("oj_total_ms_mean"),
            pl.col("oj_total_ms").std().fill_null(0.0).alias("oj_total_ms_std"),
        ])
        .sort(["size_kb", "problem"])
    )

    meta = parse_console_metadata(first_log_path)
    meta["num_runs"] = num_runs
    meta["run_folders"] = [d.name for d in run_dirs]
    meta["aggregation_rule"] = (
        f"Mean time across {num_runs} run(s); strict OPTIMAL requires OPTIMAL in all {num_runs}/{num_runs} runs."
    )
    meta["generated_at_utc"] = datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S UTC")

    timeout_sec = int(meta["timeout_sec"])
    instances: list[dict[str, object]] = []
    warnings_list: list[str] = []

    for row in grouped.iter_rows(named=True):
        prob = row["problem"]
        runs_present = int(row["runs_present"])
        if runs_present < num_runs:
            warnings_list.append(f"{prob}: present in only {runs_present}/{num_runs} runs")

        ssc_st, ssc_opt_cnt, ssc_obj, ssc_note = resolve_solver_status(
            row["ssc_statuses"], row["ssc_objs"], num_runs
        )
        oj_st, oj_opt_cnt, oj_obj, oj_note = resolve_solver_status(
            row["oj_statuses"], row["oj_objs"], num_runs
        )

        if ssc_note:
            warnings_list.append(f"{prob} [SSC-LP]: {ssc_note}")
        if oj_note:
            warnings_list.append(f"{prob} [ojAlgo]: {oj_note}")

        both_opt = (ssc_st == "OPTIMAL") and (oj_st == "OPTIMAL")
        obj_match = ""
        if both_opt:
            if ssc_obj is not None and oj_obj is not None:
                obj_match = "YES" if obj_close(ssc_obj, oj_obj) else "NO"
            else:
                obj_match = "UNKNOWN"

        ssc_parse = round(float(row["ssc_parse_ms_mean"] or 0.0), 2)
        ssc_solve = round(float(row["ssc_solve_ms_mean"] or 0.0), 2)
        ssc_solve_std = round(float(row["ssc_solve_ms_std"] or 0.0), 2)
        ssc_total = round(float(row["ssc_total_ms_mean"] or 0.0), 2)
        ssc_std = round(float(row["ssc_total_ms_std"] or 0.0), 2)

        oj_parse = round(float(row["oj_parse_ms_mean"] or 0.0), 2)
        oj_solve = round(float(row["oj_solve_ms_mean"] or 0.0), 2)
        oj_solve_std = round(float(row["oj_solve_ms_std"] or 0.0), 2)
        oj_total = round(float(row["oj_total_ms_mean"] or 0.0), 2)
        oj_std = round(float(row["oj_total_ms_std"] or 0.0), 2)

        sp_total = round(oj_total / ssc_total, 4) if (both_opt and ssc_total > 0) else None
        sp_solve = round(oj_solve / ssc_solve, 4) if (both_opt and ssc_solve > 0) else None

        instances.append({
            "problem": prob,
            "size_kb": int(row["size_kb"]),
            "runs_present": runs_present,
            "ssc_status": ssc_st,
            "ssc_runs_opt": f"{ssc_opt_cnt}/{num_runs}",
            "ssc_obj": round(ssc_obj, 6) if ssc_obj is not None else None,
            "ssc_parse_ms": ssc_parse,
            "ssc_solve_ms": ssc_solve,
            "ssc_solve_std_ms": ssc_solve_std,
            "ssc_total_ms": ssc_total,
            "ssc_std_ms": ssc_std,
            "oj_status": oj_st,
            "oj_runs_opt": f"{oj_opt_cnt}/{num_runs}",
            "oj_obj": round(oj_obj, 6) if oj_obj is not None else None,
            "oj_parse_ms": oj_parse,
            "oj_solve_ms": oj_solve,
            "oj_solve_std_ms": oj_solve_std,
            "oj_total_ms": oj_total,
            "oj_std_ms": oj_std,
            "both_optimal": both_opt,
            "obj_match": obj_match,
            "speedup_total": sp_total,
            "speedup_solve": sp_solve,
        })

    total_n = len(instances)
    meta["total_instances"] = total_n

    def count_st(field: str, st: str) -> int:
        return sum(1 for r in instances if r[field] == st)

    common_opt = [r for r in instances if r["both_optimal"]]
    common_opt_matched = [r for r in common_opt if r["obj_match"] == "YES"]
    mismatches = [r for r in common_opt if r["obj_match"] == "NO"]
    ssc_only = [r["problem"] for r in instances if r["ssc_status"] == "OPTIMAL" and r["oj_status"] != "OPTIMAL"]
    oj_only = [r["problem"] for r in instances if r["oj_status"] == "OPTIMAL" and r["ssc_status"] != "OPTIMAL"]

    # PAR-2 score across all instances (TIMEOUT/FAILED/ERROR penalized as 2 * timeout_sec)
    penalty_s = 2.0 * timeout_sec
    ssc_par2_total = sum(
        (float(r["ssc_total_ms"]) / 1000.0) if r["ssc_status"] in ("OPTIMAL", "INFEASIBLE") else penalty_s
        for r in instances
    ) / max(1, total_n)
    oj_par2_total = sum(
        (float(r["oj_total_ms"]) / 1000.0) if r["oj_status"] in ("OPTIMAL", "INFEASIBLE") else penalty_s
        for r in instances
    ) / max(1, total_n)
    ssc_par2_solve = sum(
        (float(r["ssc_solve_ms"]) / 1000.0) if r["ssc_status"] in ("OPTIMAL", "INFEASIBLE") else penalty_s
        for r in instances
    ) / max(1, total_n)
    oj_par2_solve = sum(
        (float(r["oj_solve_ms"]) / 1000.0) if r["oj_status"] in ("OPTIMAL", "INFEASIBLE") else penalty_s
        for r in instances
    ) / max(1, total_n)

    non_trivial = [
        r for r in common_opt_matched
        if max(float(r["ssc_solve_ms"]), float(r["oj_solve_ms"])) >= NON_TRIVIAL_MS
    ]

    status_breakdown = {
        "ssc": {
            "OPTIMAL": count_st("ssc_status", "OPTIMAL"),
            "INFEASIBLE": count_st("ssc_status", "INFEASIBLE"),
            "TIMEOUT": count_st("ssc_status", "TIMEOUT"),
            "ERROR": count_st("ssc_status", "ERROR"),
            "FAILED": count_st("ssc_status", "FAILED"),
            "OOM": count_st("ssc_status", "OOM"),
        },
        "ojalgo": {
            "OPTIMAL": count_st("oj_status", "OPTIMAL"),
            "INFEASIBLE": count_st("oj_status", "INFEASIBLE"),
            "TIMEOUT": count_st("oj_status", "TIMEOUT"),
            "ERROR": count_st("oj_status", "ERROR"),
            "FAILED": count_st("oj_status", "FAILED"),
            "OOM": count_st("oj_status", "OOM"),
        },
        "common_optimal": len(common_opt),
        "obj_match_count": len(common_opt_matched),
        "obj_mismatch_count": len(mismatches),
        "ssc_only_optimal": ssc_only,
        "oj_only_optimal": oj_only,
    }

    overall = {
        "ssc_success_rate_pct": round(100.0 * status_breakdown["ssc"]["OPTIMAL"] / max(1, total_n), 2),
        "oj_success_rate_pct": round(100.0 * status_breakdown["ojalgo"]["OPTIMAL"] / max(1, total_n), 2),
        "ssc_par2_total_s": round(ssc_par2_total, 2),
        "oj_par2_total_s": round(oj_par2_total, 2),
        "ssc_par2_solve_s": round(ssc_par2_solve, 2),
        "oj_par2_solve_s": round(oj_par2_solve, 2),
    }

    head_to_head = {
        "all_common_optimal": {
            "total": compute_h2h_metrics(common_opt_matched, "total", num_runs),
            "solve": compute_h2h_metrics(common_opt_matched, "solve", num_runs),
        },
        "non_trivial_1s": {
            "total": compute_h2h_metrics(non_trivial, "total", num_runs),
            "solve": compute_h2h_metrics(non_trivial, "solve", num_runs),
        },
    }

    payload = {
        "meta": meta,
        "status_breakdown": status_breakdown,
        "overall": overall,
        "head_to_head": head_to_head,
        "instances": instances,
    }

    # Write outputs
    args.out_dir.mkdir(parents=True, exist_ok=True)
    data_json_path = args.out_dir / "benchmark_data.json"
    log_json_path = args.out_dir / "benchmark_console_log.json"
    agg_csv_path = args.out_dir / "aggregated_instances.csv"

    data_json_path.write_text(json.dumps(payload, indent=2), encoding="utf-8")
    log_json_path.write_text(json.dumps({"runs": console_logs}, indent=2), encoding="utf-8")
    pl.DataFrame(instances).write_csv(agg_csv_path)

    if args.copy_to_web is not None:
        args.copy_to_web.mkdir(parents=True, exist_ok=True)
        shutil.copy2(data_json_path, args.copy_to_web / data_json_path.name)
        shutil.copy2(log_json_path, args.copy_to_web / log_json_path.name)
        shutil.copy2(agg_csv_path, args.copy_to_web / agg_csv_path.name)

    # Pretty console report using Polars summary tables (always flushed)
    print("\n" + "=" * 92, flush=True)
    print(f" AGGREGATED BENCHMARK REPORT: SSC-LP {meta['ssc_version']} vs ojAlgo {meta['ojalgo_version']} ({num_runs} run(s))")
    print("=" * 92)
    print(f" Instances : {total_n} | Threads: {meta['threads']} | Heap: -Xmx{meta['xmx']} | Timeout: {timeout_sec}s | Warmup: {meta['warmup']}")
    print(f" Rule      : {meta['aggregation_rule']}")
    print(f" Runs      : {', '.join(meta['run_folders'])}")

    # Table 1: Outcome Breakdown & Overall KPIs
    status_rows = []
    for st in ("OPTIMAL", "INFEASIBLE", "TIMEOUT", "FAILED", "ERROR", "OOM"):
        c_s = status_breakdown["ssc"][st]
        c_o = status_breakdown["ojalgo"][st]
        if st in ("OPTIMAL", "TIMEOUT") or c_s > 0 or c_o > 0:
            status_rows.append({"Status / KPI": st, f"SSC-LP {meta['ssc_version']}": str(c_s), f"ojAlgo {meta['ojalgo_version']}": str(c_o)})
    status_rows.extend([
        {"Status / KPI": "Success Rate (%)", f"SSC-LP {meta['ssc_version']}": f"{overall['ssc_success_rate_pct']:.2f}%", f"ojAlgo {meta['ojalgo_version']}": f"{overall['oj_success_rate_pct']:.2f}%"},
        {"Status / KPI": "Exclusive OPTIMAL", f"SSC-LP {meta['ssc_version']}": f"+{len(ssc_only)}", f"ojAlgo {meta['ojalgo_version']}": f"+{len(oj_only)}"},
        {"Status / KPI": "PAR-2 Total (s)", f"SSC-LP {meta['ssc_version']}": f"{overall['ssc_par2_total_s']:.2f}s", f"ojAlgo {meta['ojalgo_version']}": f"{overall['oj_par2_total_s']:.2f}s"},
        {"Status / KPI": "PAR-2 Solve (s)", f"SSC-LP {meta['ssc_version']}": f"{overall['ssc_par2_solve_s']:.2f}s", f"ojAlgo {meta['ojalgo_version']}": f"{overall['oj_par2_solve_s']:.2f}s"},
    ])
    with pl.Config(tbl_rows=20, tbl_cols=10, tbl_width_chars=120, tbl_hide_dataframe_shape=True, tbl_hide_column_data_types=True):
        print("\n--- 1. OUTCOME BREAKDOWN & OVERALL METRICS ---")
        print(pl.DataFrame(status_rows))
        print(f"Common OPTIMAL : {len(common_opt)} (obj match: {len(common_opt_matched)}, mismatches: {len(mismatches)})")
        print(f"SSC-LP only (+{len(ssc_only)}): {', '.join(ssc_only) if ssc_only else '-'}")
        print(f"ojAlgo only (+{len(oj_only)}): {', '.join(oj_only) if oj_only else '-'}")

        # Table 2 & 3: Head-to-Head Summary (All Common Optimal & Non-Trivial >= 1.0s)
        for idx_t, (block_key, label) in enumerate(
            (("all_common_optimal", "ALL COMMON OPTIMAL"), ("non_trivial_1s", "NON-TRIVIAL COMMON OPTIMAL (>= 1.0s)")),
            start=2,
        ):
            mt = head_to_head[block_key]["total"]
            ms = head_to_head[block_key]["solve"]
            h2h_rows = [
                {"Metric": "Faster Wins", "Total SSC": str(mt["ssc_wins"]), "Total ojA": str(mt["oj_wins"]), "Total oj/SSC": "-", "Solve SSC": str(ms["ssc_wins"]), "Solve ojA": str(ms["oj_wins"]), "Solve oj/SSC": "-"},
                {"Metric": "Shifted Geo Mean (+1s)", "Total SSC": f"{mt['sgm_1s_ssc']:.2f}s", "Total ojA": f"{mt['sgm_1s_oj']:.2f}s", "Total oj/SSC": f"{mt['sgm_1s_ratio']:.2f}x" if mt['sgm_1s_ratio'] else "-", "Solve SSC": f"{ms['sgm_1s_ssc']:.2f}s", "Solve ojA": f"{ms['sgm_1s_oj']:.2f}s", "Solve oj/SSC": f"{ms['sgm_1s_ratio']:.2f}x" if ms['sgm_1s_ratio'] else "-"},
                {"Metric": "Shifted Geo Mean (+10s)", "Total SSC": f"{mt['sgm_10s_ssc']:.2f}s", "Total ojA": f"{mt['sgm_10s_oj']:.2f}s", "Total oj/SSC": f"{mt['sgm_10s_ratio']:.2f}x" if mt['sgm_10s_ratio'] else "-", "Solve SSC": f"{ms['sgm_10s_ssc']:.2f}s", "Solve ojA": f"{ms['sgm_10s_oj']:.2f}s", "Solve oj/SSC": f"{ms['sgm_10s_ratio']:.2f}x" if ms['sgm_10s_ratio'] else "-"},
                {"Metric": "Median", "Total SSC": f"{mt['median_ssc_s']:.2f}s", "Total ojA": f"{mt['median_oj_s']:.2f}s", "Total oj/SSC": f"{mt['median_ratio']:.2f}x" if mt['median_ratio'] else "-", "Solve SSC": f"{ms['median_ssc_s']:.2f}s", "Solve ojA": f"{ms['median_oj_s']:.2f}s", "Solve oj/SSC": f"{ms['median_ratio']:.2f}x" if ms['median_ratio'] else "-"},
                {"Metric": "Arithmetic Mean", "Total SSC": f"{mt['mean_ssc_s']:.2f}s", "Total ojA": f"{mt['mean_oj_s']:.2f}s", "Total oj/SSC": f"{mt['mean_ratio']:.2f}x" if mt['mean_ratio'] else "-", "Solve SSC": f"{ms['mean_ssc_s']:.2f}s", "Solve ojA": f"{ms['mean_oj_s']:.2f}s", "Solve oj/SSC": f"{ms['mean_ratio']:.2f}x" if ms['mean_ratio'] else "-"},
                {"Metric": "Total Sum", "Total SSC": f"{mt['sum_ssc_s']:.2f}s", "Total ojA": f"{mt['sum_oj_s']:.2f}s", "Total oj/SSC": f"{mt['sum_ratio']:.2f}x" if mt['sum_ratio'] else "-", "Solve SSC": f"{ms['sum_ssc_s']:.2f}s", "Solve ojA": f"{ms['sum_oj_s']:.2f}s", "Solve oj/SSC": f"{ms['sum_ratio']:.2f}x" if ms['sum_ratio'] else "-"},
                {"Metric": "Mean CV (runs)", "Total SSC": f"{mt['mean_cv_ssc_pct']:.2f}%" if mt['mean_cv_ssc_pct'] is not None else "-", "Total ojA": f"{mt['mean_cv_oj_pct']:.2f}%" if mt['mean_cv_oj_pct'] is not None else "-", "Total oj/SSC": "-", "Solve SSC": f"{ms['mean_cv_ssc_pct']:.2f}%" if ms['mean_cv_ssc_pct'] is not None else "-", "Solve ojA": f"{ms['mean_cv_oj_pct']:.2f}%" if ms['mean_cv_oj_pct'] is not None else "-", "Solve oj/SSC": "-"},
            ]
            print(f"\n--- {idx_t}. HEAD-TO-HEAD: {label} (n={mt['count']}) ---")
            print(pl.DataFrame(h2h_rows))

    if warnings_list:
        print(f"\n[WARNINGS ({len(warnings_list)})]:")
        for w in warnings_list[:20]:
            print(f"  - {w}")

    print(f"\nExported JSON : {data_json_path}")
    print(f"Exported Log  : {log_json_path}")
    print(f"Exported CSV  : {agg_csv_path}")
    if args.copy_to_web is not None:
        print(f"Copied to web : {args.copy_to_web}")
    sys.stdout.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main())
