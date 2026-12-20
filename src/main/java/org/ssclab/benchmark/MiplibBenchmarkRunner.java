package org.ssclab.benchmark;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Reproducible MIPLIB 2017 MILP benchmark runner comparing SSC-LP vs ojAlgo.
 *
 * <p>Each (solver, problem) run is executed in an isolated child JVM with identical
 * heap size (-Xmx), thread count, symmetric pre-timer warmup, and hard wall-clock timeout.</p>
 *
 * <p>Usage (all options optional):
 * <pre>
 *   --dir=bench
 *   --timeoutSec=300
 *   --threads=4
 *   --xmx=8g
 *   --warmup=true
 *   --out=results/miplib_ssc_vs_ojalgo.csv 
 *   --maxSizeMb=0
 *   --limit=0
 *   --resume=true
 * </pre>
 * </p>
 */
public final class MiplibBenchmarkRunner {

    private static final String CSV_HEADER = String.join(",",
            "problem", "size_kb",
            "ssc_status", "ssc_raw", "ssc_obj", "ssc_parse_ms", "ssc_solve_ms", "ssc_total_ms", "ssc_detail",
            "oj_status", "oj_raw", "oj_obj", "oj_parse_ms", "oj_solve_ms", "oj_total_ms", "oj_detail",
            "both_optimal", "obj_match", "speedup_oj_over_ssc");

    private static final double OBJ_REL_TOL = 1e-4;
    private static final double OBJ_ABS_TOL = 1e-4;
    private static final double NON_TRIVIAL_SEC = 1.0;

    private static final class SolverRun {
        String status;
        String rawStatus;
        Double obj;
        double parseMs;
        double solveMs;
        double totalMs;
        String detail;

        boolean isOptimal() {
            return "OPTIMAL".equals(status);
        }
    }

    private static final class ProblemRow {
        String problem;
        long sizeKb;
        SolverRun ssc;
        SolverRun oj;
        boolean bothOptimal;
        String objMatch;
        Double speedup;
    }

    public static void main(String[] args) throws Exception {
        Locale.setDefault(Locale.US);
        Map<String, String> opts = parseArgs(args);

        Path benchDir = Paths.get(opts.getOrDefault("dir", "bench"));
        int timeoutSec = Integer.parseInt(opts.getOrDefault("timeoutSec", "300"));
        int threads = Integer.parseInt(opts.getOrDefault("threads", "4"));
        String xmx = opts.getOrDefault("xmx", "8g");
        boolean warmup = Boolean.parseBoolean(opts.getOrDefault("warmup", "true"));
        Path outCsv = Paths.get(opts.getOrDefault("out", "results/miplib_ssc_vs_ojalgo.csv"));
        double maxSizeMb = Double.parseDouble(opts.getOrDefault("maxSizeMb", "0"));
        int limit = Integer.parseInt(opts.getOrDefault("limit", "0"));
        boolean resume = Boolean.parseBoolean(opts.getOrDefault("resume", "true"));

        if (!Files.isDirectory(benchDir)) {
            System.err.println("Benchmark directory not found: " + benchDir.toAbsolutePath());
            System.exit(1);
        }

        if (outCsv.getParent() != null) {
            Files.createDirectories(outCsv.getParent());
        }

        List<Path> mpsFiles;
        try (Stream<Path> s = Files.list(benchDir)) {
            mpsFiles = s.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.US).endsWith(".mps"))
                    .filter(p -> {
                        if (maxSizeMb <= 0) {
                            return true;
                        }
                        try {
                            return Files.size(p) <= (long) (maxSizeMb * 1024 * 1024);
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .sorted(Comparator.comparingLong(MiplibBenchmarkRunner::safeSize)
                            .thenComparing(p -> p.getFileName().toString().toLowerCase(Locale.US)))
                    .toList();
        }

        if (limit > 0 && mpsFiles.size() > limit) {
            mpsFiles = mpsFiles.subList(0, limit);
        }

        Map<String, ProblemRow> completed = new LinkedHashMap<>();
        if (resume && Files.exists(outCsv)) {
            completed.putAll(loadExistingCsv(outCsv));
        }

        boolean writeHeader = !Files.exists(outCsv) || Files.size(outCsv) == 0 || !resume;
        if (!resume && Files.exists(outCsv)) {
            Files.delete(outCsv);
        }

        String javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");
        String sscVersion = detectVersion(classpath, "SSC-LP-", "5.1.2");
        String ojVersion = detectVersion(classpath, "ojalgo-", "58.2.0");
        String osInfo = System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " (" + System.getProperty("os.arch") + ")";
        int availCpus = Runtime.getRuntime().availableProcessors();

        System.out.println("====================================================================================");
        System.out.printf(" MIPLIB 2017 BENCHMARK: SSC-LP %s vs ojAlgo %s%n", sscVersion, ojVersion);
        System.out.println("====================================================================================");
        System.out.println(" Started   : " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        System.out.println(" OS / CPUs : " + osInfo + " | vCPUs=" + availCpus);
        System.out.println(" Java      : " + System.getProperty("java.version") + " (" + System.getProperty("java.vm.name") + ")");
        System.out.println(" Directory : " + benchDir.toAbsolutePath());
        System.out.println(" MPS files : " + mpsFiles.size() + (completed.isEmpty() ? "" : " (already done: " + completed.size() + ")"));
        System.out.println(" Timeout   : " + timeoutSec + " s per solver/problem");
        System.out.println(" Config    : threads=" + threads + " | heap=-Xmx" + xmx + " | warmup=" + warmup);
        System.out.println(" Output CSV: " + outCsv.toAbsolutePath());
        System.out.println("====================================================================================");
        System.out.flush();

        try (BufferedWriter csv = Files.newBufferedWriter(outCsv, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            if (writeHeader) {
                csv.write(CSV_HEADER);
                csv.newLine();
                csv.flush();
            }

            int idx = 0;
            for (Path mps : mpsFiles) {
                idx++;
                String name = mps.getFileName().toString();
                if (completed.containsKey(name)) {
                    System.out.printf("[%3d/%3d] %-32s SKIP (already in CSV)%n", idx, mpsFiles.size(), name);
                    System.out.flush();
                    continue;
                }

                long sizeKb = Math.max(1L, safeSize(mps) / 1024L);
                System.out.printf("[%3d/%3d] %-32s (%6d KB) -> running SSC... ", idx, mpsFiles.size(), name, sizeKb);
                System.out.flush();

                SolverRun ssc = runWorker(javaBin, classpath, xmx, "SSC", mps, timeoutSec * 1000L, threads, warmup);
                System.out.printf("%s (%.2fs) | ojAlgo... ", ssc.status, ssc.totalMs / 1000.0);
                System.out.flush();

                SolverRun oj = runWorker(javaBin, classpath, xmx, "OJALGO", mps, timeoutSec * 1000L, threads, warmup);
                System.out.printf("%s (%.2fs)", oj.status, oj.totalMs / 1000.0);

                ProblemRow row = buildRow(name, sizeKb, ssc, oj);
                if (row.bothOptimal) {
                    System.out.printf(" | BOTH OPT | match=%s | oj/ssc=%.2fx%n",
                            row.objMatch, row.speedup != null ? row.speedup : Double.NaN);
                } else {
                    System.out.println();
                }
                System.out.flush();

                csv.write(toCsvLine(row));
                csv.newLine();
                csv.flush();
                completed.put(name, row);
            }
        }

        String summary = buildSummary(
                new ArrayList<>(completed.values()),
                sscVersion, ojVersion, osInfo, availCpus, timeoutSec, threads, xmx, warmup);
        System.out.println();
        System.out.println(summary);
        System.out.flush();

        Path summaryPath = outCsv.resolveSibling(
                outCsv.getFileName().toString().replaceFirst("\\.csv$", "") + "_summary.txt");
        Files.writeString(summaryPath, summary, StandardCharsets.UTF_8);
        System.out.println("Summary saved to: " + summaryPath.toAbsolutePath());
    }

    private static String detectVersion(String classpath, String jarPrefix, String fallback) {
        if (classpath == null) {
            return fallback;
        }
        Pattern pat = Pattern.compile(Pattern.quote(jarPrefix) + "([0-9]+\\.[0-9]+\\.[0-9]+[^" + Pattern.quote(File.pathSeparator) + "\\\\/.]*)");
        for (String entry : classpath.split(Pattern.quote(File.pathSeparator))) {
            String base = Paths.get(entry).getFileName().toString();
            if (base.startsWith(jarPrefix)) {
                Matcher m = pat.matcher(base);
                if (m.find()) {
                    return m.group(1).replace("-shaded", "");
                }
            }
        }
        return fallback;
    }

    private static SolverRun runWorker(String javaBin, String classpath, String xmx,
                                       String solver, Path mpsPath, long timeoutMs, int threads, boolean warmup) {
        List<String> cmd = List.of(
                javaBin,
                "-Xmx" + xmx,
                "-cp", classpath,
                SingleProblemWorker.class.getName(),
                solver,
                mpsPath.toAbsolutePath().toString(),
                Long.toString(timeoutMs),
                Integer.toString(threads),
                Boolean.toString(warmup)
        );

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);

        long t0 = System.nanoTime();
        Process proc = null;
        final String[] resultLine = new String[1];
        final StringBuilder lastOutput = new StringBuilder();

        try {
            proc = pb.start();
            Process pRef = proc;
            Thread reader = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(pRef.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.startsWith(SingleProblemWorker.RESULT_PREFIX)) {
                            resultLine[0] = line;
                        } else if (lastOutput.length() < 400) {
                            if (lastOutput.length() > 0) {
                                lastOutput.append(" | ");
                            }
                            lastOutput.append(line);
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "worker-reader-" + solver);
            reader.setDaemon(true);
            reader.start();

            // Extra grace for symmetric pre-timer warmup (typically < 0.5s) + clean shutdown
            long waitBudgetMs = timeoutMs + (warmup ? 5_000L : 2_000L);
            boolean finished = proc.waitFor(waitBudgetMs, TimeUnit.MILLISECONDS);
            double wallMs = (System.nanoTime() - t0) / 1_000_000.0;

            if (!finished) {
                killTree(proc);
                reader.join(1_000L);
                SolverRun r = new SolverRun();
                r.status = "TIMEOUT";
                r.rawStatus = "KILLED";
                r.totalMs = timeoutMs;
                r.detail = "Exceeded " + (timeoutMs / 1000L) + "s";
                return r;
            }

            reader.join(2_000L);

            if (resultLine[0] != null) {
                SolverRun r = parseResultLine(resultLine[0]);
                // Enforce strict timeout rule even if the worker finished slightly past timeoutMs
                if (r.totalMs > timeoutMs && r.isOptimal()) {
                    r.status = "TIMEOUT";
                    r.rawStatus = "OVER_LIMIT_OPT";
                    r.detail = String.format(Locale.US, "Finished in %.2fs > %ds", r.totalMs / 1000.0, timeoutMs / 1000L);
                }
                return r;
            }

            SolverRun r = new SolverRun();
            String tail = lastOutput.toString();
            if (tail.contains("OutOfMemoryError")) {
                r.status = "OOM";
                r.rawStatus = "JVM_OOM";
            } else {
                r.status = "ERROR";
                r.rawStatus = "EXIT_" + proc.exitValue();
            }
            r.totalMs = wallMs;
            r.detail = sanitizeCsv(tail);
            return r;

        } catch (Exception e) {
            if (proc != null && proc.isAlive()) {
                killTree(proc);
            }
            SolverRun r = new SolverRun();
            r.status = "ERROR";
            r.rawStatus = e.getClass().getSimpleName();
            r.totalMs = (System.nanoTime() - t0) / 1_000_000.0;
            r.detail = sanitizeCsv(e.getMessage());
            return r;
        }
    }

    private static void killTree(Process proc) {
        try {
            proc.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
        }
        proc.destroyForcibly();
        try {
            proc.waitFor(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static SolverRun parseResultLine(String line) {
        String payload = line.substring(SingleProblemWorker.RESULT_PREFIX.length());
        String[] parts = payload.split("\\|", -1);
        SolverRun r = new SolverRun();
        r.status = parts.length > 0 ? parts[0] : "ERROR";
        r.rawStatus = parts.length > 1 ? parts[1] : "";
        r.obj = (parts.length > 2 && !parts[2].isEmpty()) ? parseDoubleOrNull(parts[2]) : null;
        r.parseMs = parts.length > 3 ? parseDoubleOrZero(parts[3]) : 0.0;
        r.solveMs = parts.length > 4 ? parseDoubleOrZero(parts[4]) : 0.0;
        r.totalMs = parts.length > 5 ? parseDoubleOrZero(parts[5]) : 0.0;
        r.detail = parts.length > 6 ? parts[6] : "";
        return r;
    }

    private static ProblemRow buildRow(String name, long sizeKb, SolverRun ssc, SolverRun oj) {
        ProblemRow row = new ProblemRow();
        row.problem = name;
        row.sizeKb = sizeKb;
        row.ssc = ssc;
        row.oj = oj;
        row.bothOptimal = ssc.isOptimal() && oj.isOptimal();
        if (row.bothOptimal) {
            if (ssc.obj != null && oj.obj != null) {
                double diff = Math.abs(ssc.obj - oj.obj);
                double scale = Math.max(1.0, Math.max(Math.abs(ssc.obj), Math.abs(oj.obj)));
                boolean ok = diff <= OBJ_ABS_TOL || (diff / scale) <= OBJ_REL_TOL;
                row.objMatch = ok ? "YES" : "NO";
            } else {
                row.objMatch = "UNKNOWN";
            }
            if (ssc.totalMs > 0.0) {
                row.speedup = oj.totalMs / ssc.totalMs;
            }
        } else {
            row.objMatch = "";
        }
        return row;
    }

    private static String toCsvLine(ProblemRow r) {
        return String.join(",",
                escapeCsv(r.problem),
                Long.toString(r.sizeKb),
                escapeCsv(r.ssc.status),
                escapeCsv(r.ssc.rawStatus),
                formatObj(r.ssc.obj),
                formatMs(r.ssc.parseMs),
                formatMs(r.ssc.solveMs),
                formatMs(r.ssc.totalMs),
                escapeCsv(r.ssc.detail),
                escapeCsv(r.oj.status),
                escapeCsv(r.oj.rawStatus),
                formatObj(r.oj.obj),
                formatMs(r.oj.parseMs),
                formatMs(r.oj.solveMs),
                formatMs(r.oj.totalMs),
                escapeCsv(r.oj.detail),
                Boolean.toString(r.bothOptimal),
                escapeCsv(r.objMatch),
                r.speedup != null ? String.format(Locale.US, "%.4f", r.speedup) : ""
        );
    }

    private static Map<String, ProblemRow> loadExistingCsv(Path csvPath) {
        Map<String, ProblemRow> map = new LinkedHashMap<>();
        try (BufferedReader br = Files.newBufferedReader(csvPath, StandardCharsets.UTF_8)) {
            String line = br.readLine(); // header
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                List<String> cols = parseCsvLine(line);
                if (cols.size() < 19) {
                    continue;
                }
                SolverRun ssc = new SolverRun();
                ssc.status = cols.get(2);
                ssc.rawStatus = cols.get(3);
                ssc.obj = parseDoubleOrNull(cols.get(4));
                ssc.parseMs = parseDoubleOrZero(cols.get(5));
                ssc.solveMs = parseDoubleOrZero(cols.get(6));
                ssc.totalMs = parseDoubleOrZero(cols.get(7));
                ssc.detail = cols.get(8);

                SolverRun oj = new SolverRun();
                oj.status = cols.get(9);
                oj.rawStatus = cols.get(10);
                oj.obj = parseDoubleOrNull(cols.get(11));
                oj.parseMs = parseDoubleOrZero(cols.get(12));
                oj.solveMs = parseDoubleOrZero(cols.get(13));
                oj.totalMs = parseDoubleOrZero(cols.get(14));
                oj.detail = cols.get(15);

                long sizeKb = Long.parseLong(cols.get(1));
                ProblemRow row = buildRow(cols.get(0), sizeKb, ssc, oj);
                map.put(row.problem, row);
            }
        } catch (Exception e) {
            System.err.println("Warning: could not parse existing CSV (" + e.getMessage() + ")");
        }
        return map;
    }

    private static String buildSummary(List<ProblemRow> rows, String sscVersion, String ojVersion,
                                       String osInfo, int availCpus, int timeoutSec, int threads,
                                       String xmx, boolean warmup) {
        int total = rows.size();
        Map<String, Integer> sscCounts = new HashMap<>();
        Map<String, Integer> ojCounts = new HashMap<>();

        List<ProblemRow> bothOpt = new ArrayList<>();
        List<ProblemRow> bothOptMatch = new ArrayList<>();
        List<ProblemRow> mismatches = new ArrayList<>();
        int sscOnlyOpt = 0;
        int ojOnlyOpt = 0;

        for (ProblemRow r : rows) {
            sscCounts.merge(r.ssc.status, 1, Integer::sum);
            ojCounts.merge(r.oj.status, 1, Integer::sum);
            if (r.bothOptimal) {
                bothOpt.add(r);
                if ("YES".equals(r.objMatch)) {
                    bothOptMatch.add(r);
                } else if ("NO".equals(r.objMatch)) {
                    mismatches.add(r);
                }
            } else if (r.ssc.isOptimal()) {
                sscOnlyOpt++;
            } else if (r.oj.isOptimal()) {
                ojOnlyOpt++;
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("====================================================================================\n");
        sb.append(String.format(" BENCHMARK SUMMARY: SSC-LP %s vs ojAlgo %s%n", sscVersion, ojVersion));
        sb.append("====================================================================================\n");
        sb.append(String.format(Locale.US, " Environment    : %s | vCPUs=%d | Java %s%n",
                osInfo, availCpus, System.getProperty("java.version")));
        sb.append(String.format(Locale.US, " Total problems : %d  (timeout=%ds, threads=%d, -Xmx%s, warmup=%s)%n",
                total, timeoutSec, threads, xmx, warmup));
        sb.append("------------------------------------------------------------------------------------\n");
        sb.append(String.format(Locale.US, " %-15s | %10s | %10s%n", "Status", "SSC-LP", "ojAlgo"));
        sb.append("------------------------------------------------------------------------------------\n");
        for (String st : List.of("OPTIMAL", "INFEASIBLE", "UNBOUNDED", "TIMEOUT", "OOM", "FEASIBLE", "FAILED", "ERROR")) {
            int c1 = sscCounts.getOrDefault(st, 0);
            int c2 = ojCounts.getOrDefault(st, 0);
            if (c1 > 0 || c2 > 0 || "OPTIMAL".equals(st) || "TIMEOUT".equals(st)) {
                sb.append(String.format(Locale.US, " %-15s | %10d | %10d%n", st, c1, c2));
            }
        }
        sb.append("------------------------------------------------------------------------------------\n");
        sb.append(String.format(Locale.US, " Solved OPTIMAL by BOTH    : %d (obj match: %d, mismatch: %d)%n",
                bothOpt.size(), bothOptMatch.size(), mismatches.size()));
        sb.append(String.format(Locale.US, " Solved OPTIMAL by SSC only: %d%n", sscOnlyOpt));
        sb.append(String.format(Locale.US, " Solved OPTIMAL by ojA only: %d%n", ojOnlyOpt));

        if (!bothOptMatch.isEmpty()) {
            appendHeadToHeadBlock(sb, "ALL COMMON OPTIMAL PROBLEMS", bothOptMatch);

            List<ProblemRow> nonTrivial = bothOptMatch.stream()
                    .filter(r -> Math.max(r.ssc.solveMs, r.oj.solveMs) >= NON_TRIVIAL_SEC * 1000.0)
                    .toList();
            if (!nonTrivial.isEmpty() && nonTrivial.size() < bothOptMatch.size()) {
                appendHeadToHeadBlock(sb,
                        String.format(Locale.US, "NON-TRIVIAL COMMON OPTIMAL (max solve >= %.1fs)", NON_TRIVIAL_SEC),
                        nonTrivial);
            }
        }

        if (!mismatches.isEmpty()) {
            sb.append("------------------------------------------------------------------------------------\n");
            sb.append(" WARNING - OBJECTIVE MISMATCHES:\n");
            for (ProblemRow r : mismatches) {
                sb.append(String.format(Locale.US, "   %-30s SSC=%s vs ojAlgo=%s%n",
                        r.problem, formatObj(r.ssc.obj), formatObj(r.oj.obj)));
            }
        }
        sb.append("====================================================================================\n");
        return sb.toString();
    }

    private static void appendHeadToHeadBlock(StringBuilder sb, String title, List<ProblemRow> subset) {
        List<Double> sscTotal = new ArrayList<>();
        List<Double> ojTotal = new ArrayList<>();
        List<Double> sscSolve = new ArrayList<>();
        List<Double> ojSolve = new ArrayList<>();
        int sscWinsTotal = 0;
        int ojWinsTotal = 0;
        int sscWinsSolve = 0;
        int ojWinsSolve = 0;

        for (ProblemRow r : subset) {
            sscTotal.add(r.ssc.totalMs / 1000.0);
            ojTotal.add(r.oj.totalMs / 1000.0);
            sscSolve.add(r.ssc.solveMs / 1000.0);
            ojSolve.add(r.oj.solveMs / 1000.0);
            if (r.ssc.totalMs < r.oj.totalMs) {
                sscWinsTotal++;
            } else if (r.oj.totalMs < r.ssc.totalMs) {
                ojWinsTotal++;
            }
            if (r.ssc.solveMs < r.oj.solveMs) {
                sscWinsSolve++;
            } else if (r.oj.solveMs < r.ssc.solveMs) {
                ojWinsSolve++;
            }
        }

        double sscSgmTotal = shiftedGeoMean(sscTotal, 1.0);
        double ojSgmTotal = shiftedGeoMean(ojTotal, 1.0);
        double sscSgmSolve = shiftedGeoMean(sscSolve, 1.0);
        double ojSgmSolve = shiftedGeoMean(ojSolve, 1.0);

        sb.append("------------------------------------------------------------------------------------\n");
        sb.append(String.format(Locale.US, " HEAD-TO-HEAD - %s (%d instances, seconds)%n", title, subset.size()));
        sb.append("------------------------------------------------------------------------------------\n");
        sb.append(String.format(Locale.US, " Metric (Total = Parse+Solve) | %12s | %12s | %12s%n", "SSC-LP", "ojAlgo", "oj/SSC ratio"));
        sb.append(String.format(Locale.US, "   Wins (faster)              | %12d | %12d |%n", sscWinsTotal, ojWinsTotal));
        sb.append(String.format(Locale.US, "   Sum (s)                    | %12.2f | %12.2f | %11.2fx%n",
                sum(sscTotal), sum(ojTotal), sum(ojTotal) / Math.max(1e-9, sum(sscTotal))));
        sb.append(String.format(Locale.US, "   Mean (s)                   | %12.2f | %12.2f | %11.2fx%n",
                mean(sscTotal), mean(ojTotal), mean(ojTotal) / Math.max(1e-9, mean(sscTotal))));
        sb.append(String.format(Locale.US, "   Median (s)                 | %12.2f | %12.2f | %11.2fx%n",
                median(sscTotal), median(ojTotal), median(ojTotal) / Math.max(1e-9, median(sscTotal))));
        sb.append(String.format(Locale.US, "   Shifted Geo Mean (s, +1s)  | %12.2f | %12.2f | %11.2fx%n",
                sscSgmTotal, ojSgmTotal, ojSgmTotal / Math.max(1e-9, sscSgmTotal)));
        sb.append("------------------------------------------------------------------------------------\n");
        sb.append(String.format(Locale.US, " Metric (Solve only)          | %12s | %12s | %12s%n", "SSC-LP", "ojAlgo", "oj/SSC ratio"));
        sb.append(String.format(Locale.US, "   Wins (faster)              | %12d | %12d |%n", sscWinsSolve, ojWinsSolve));
        sb.append(String.format(Locale.US, "   Sum (s)                    | %12.2f | %12.2f | %11.2fx%n",
                sum(sscSolve), sum(ojSolve), sum(ojSolve) / Math.max(1e-9, sum(sscSolve))));
        sb.append(String.format(Locale.US, "   Mean (s)                   | %12.2f | %12.2f | %11.2fx%n",
                mean(sscSolve), mean(ojSolve), mean(ojSolve) / Math.max(1e-9, mean(sscSolve))));
        sb.append(String.format(Locale.US, "   Median (s)                 | %12.2f | %12.2f | %11.2fx%n",
                median(sscSolve), median(ojSolve), median(ojSolve) / Math.max(1e-9, median(sscSolve))));
        sb.append(String.format(Locale.US, "   Shifted Geo Mean (s, +1s)  | %12.2f | %12.2f | %11.2fx%n",
                sscSgmSolve, ojSgmSolve, ojSgmSolve / Math.max(1e-9, sscSgmSolve)));
    }

    private static double sum(List<Double> vals) {
        double s = 0;
        for (double v : vals) {
            s += v;
        }
        return s;
    }

    private static double mean(List<Double> vals) {
        return vals.isEmpty() ? 0.0 : sum(vals) / vals.size();
    }

    private static double median(List<Double> vals) {
        if (vals.isEmpty()) {
            return 0.0;
        }
        List<Double> copy = new ArrayList<>(vals);
        Collections.sort(copy);
        int n = copy.size();
        return (n % 2 == 1) ? copy.get(n / 2) : (copy.get(n / 2 - 1) + copy.get(n / 2)) / 2.0;
    }

    private static double shiftedGeoMean(List<Double> vals, double shift) {
        if (vals.isEmpty()) {
            return 0.0;
        }
        double logSum = 0.0;
        for (double v : vals) {
            logSum += Math.log(Math.max(0.0, v) + shift);
        }
        return Math.exp(logSum / vals.size()) - shift;
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> map = new HashMap<>();
        for (String arg : args) {
            if (arg.startsWith("--") && arg.contains("=")) {
                int eq = arg.indexOf('=');
                map.put(arg.substring(2, eq).trim(), arg.substring(eq + 1).trim());
            }
        }
        return map;
    }

    private static long safeSize(Path p) {
        try {
            return Files.size(p);
        } catch (IOException e) {
            return Long.MAX_VALUE;
        }
    }

    private static Double parseDoubleOrNull(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            double d = Double.parseDouble(s.trim());
            return Double.isNaN(d) ? null : d;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static double parseDoubleOrZero(String s) {
        Double d = parseDoubleOrNull(s);
        return d != null ? d : 0.0;
    }

    private static String formatObj(Double d) {
        return d == null ? "" : String.format(Locale.US, "%.8g", d);
    }

    private static String formatMs(double ms) {
        return String.format(Locale.US, "%.2f", ms);
    }

    private static String sanitizeCsv(String s) {
        if (s == null) {
            return "";
        }
        String c = s.replace('\r', ' ').replace('\n', ' ').trim();
        return c.length() > 160 ? c.substring(0, 160) : c;
    }

    private static String escapeCsv(String s) {
        if (s == null) {
            return "";
        }
        if (s.contains(",") || s.contains("\"") || s.contains("\n")) {
            return "\"" + s.replace("\"", "\"\"") + "\"";
        }
        return s;
    }

    private static List<String> parseCsvLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    out.add(cur.toString());
                    cur.setLength(0);
                } else {
                    cur.append(c);
                }
            }
        }
        out.add(cur.toString());
        return out;
    }
}
