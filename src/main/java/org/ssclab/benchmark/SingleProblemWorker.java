package org.ssclab.benchmark;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

import org.ojalgo.OjAlgoUtils;
import org.ojalgo.optimisation.ExpressionsBasedModel;
import org.ojalgo.optimisation.Optimisation;
import org.ssclab.pl.milp.FormatTypeInput.FormatType;
import org.ssclab.pl.milp.MILP;
import org.ssclab.pl.milp.SolutionType;
import org.ssclab.pl.milp.util.MILPThreadsNumber;

/**
 * Isolated single-problem worker executed in a child JVM by {@link MiplibBenchmarkRunner}.
 *
 * <p>Args: {@code <solver: SSC|OJALGO> <mpsPath> <timeoutMs> <threads> [warmup: true|false]}</p>
 *
 * <p>When {@code warmup=true}, solves a tiny 2-variable binary MILP from an identical temporary
 * MPS file before starting the timer so initial class-loading stays outside the timed region
 * for both solvers while preserving full per-instance JVM isolation.</p>
 */
public final class SingleProblemWorker {

    public static final String RESULT_PREFIX = "@@BENCH_RESULT@@|";

    private static final String WARMUP_MPS =
            "NAME          WARMUP\n"
          + "ROWS\n"
          + " N  OBJ\n"
          + " L  C1\n"
          + "COLUMNS\n"
          + "    MARK0000  'MARKER'                 'INTORG'\n"
          + "    X1        OBJ       -2.0\n"
          + "    X1        C1        1.0\n"
          + "    X2        OBJ       -3.0\n"
          + "    X2        C1        2.0\n"
          + "    MARK0001  'MARKER'                 'INTEND'\n"
          + "RHS\n"
          + "    RHS1      C1        2.5\n"
          + "BOUNDS\n"
          + " UP BND1      X1        1.0\n"
          + " UP BND1      X2        1.0\n"
          + "ENDATA\n";

    public static void main(String[] args) {
        Locale.setDefault(Locale.US);
        PrintStream origOut = System.out;

        if (args.length < 4) {
            origOut.println(RESULT_PREFIX + "ERROR|ARGS|NaN|0|0|0|Expected args: solver mpsPath timeoutMs threads [warmup]");
            System.exit(2);
        }

        String solver = args[0].trim().toUpperCase(Locale.US);
        Path mpsPath = Paths.get(args[1]);
        long timeoutMs = Long.parseLong(args[2]);
        int threads = Integer.parseInt(args[3]);
        boolean warmup = args.length < 5 || Boolean.parseBoolean(args[4]);

        // Silence solver stdout chatter so only our structured result line goes to origOut
        System.setOut(new PrintStream(OutputStream.nullOutputStream()));

        long tStart = System.nanoTime();
        try {
            if ("SSC".equals(solver)) {
                runSsc(mpsPath, threads, warmup, origOut);
            } else if ("OJALGO".equals(solver)) {
                runOjAlgo(mpsPath, timeoutMs, threads, warmup, origOut);
            } else {
                emit(origOut, "ERROR", "UNKNOWN_SOLVER", Double.NaN, 0, 0, 0, "Unknown solver: " + solver);
            }
        } catch (OutOfMemoryError oom) {
            double totalMs = (System.nanoTime() - tStart) / 1_000_000.0;
            emit(origOut, "OOM", "OutOfMemoryError", Double.NaN, 0, 0, totalMs, sanitize(oom.getMessage()));
        } catch (Throwable t) {
            double totalMs = (System.nanoTime() - tStart) / 1_000_000.0;
            String detail = t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : "");
            emit(origOut, "ERROR", t.getClass().getSimpleName(), Double.NaN, 0, 0, totalMs, sanitize(detail));
        } finally {
            origOut.flush();
        }
        // Force exit so any non-daemon worker threads inside a solver do not hang the JVM
        System.exit(0);
    }

    private static void warmupSsc(MILPThreadsNumber threadsEnum) {
        Path tmp = null;
        try {
            tmp = Files.createTempFile("ssc-warmup-", ".mps");
            Files.writeString(tmp, WARMUP_MPS, StandardCharsets.UTF_8);
            MILP w = new MILP(tmp, FormatType.MPS).setThreadsNumber(threadsEnum);
            w.resolve();
        } catch (Throwable ignored) {
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void warmupOjAlgo(int threads) {
        Path tmp = null;
        try {
            tmp = Files.createTempFile("ojalgo-warmup-", ".mps");
            Files.writeString(tmp, WARMUP_MPS, StandardCharsets.UTF_8);
            ExpressionsBasedModel w = ExpressionsBasedModel.parse(tmp.toFile());
            w.options.parallelism(threads);
            w.minimise();
        } catch (Throwable ignored) {
        } finally {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void runSsc(Path mpsPath, int threads, boolean warmup, PrintStream out) throws Exception {
        MILPThreadsNumber threadsEnum = toSscThreads(threads);
        if (warmup) {
            warmupSsc(threadsEnum);
        }

        long t0 = System.nanoTime();
        MILP milp = new MILP(mpsPath, FormatType.MPS).setThreadsNumber(threadsEnum);
        // Disable the default 10M simplex cap so the wall-clock timeout is the sole stopping budget (matching ojAlgo)
        milp.setNumMaxSimplexs(1_000_000_000);
        long t1 = System.nanoTime();

        SolutionType st = milp.resolve();
        long t2 = System.nanoTime();

        double parseMs = (t1 - t0) / 1_000_000.0;
        double solveMs = (t2 - t1) / 1_000_000.0;
        double totalMs = (t2 - t0) / 1_000_000.0;

        String rawStatus = (st != null) ? st.name() : "NULL";
        String normStatus;
        double obj = Double.NaN;

        if (st == SolutionType.OPTIMAL || st == SolutionType.OPTIMUM) {
            normStatus = "OPTIMAL";
            obj = milp.getSolution().getOptimumValue();
        } else if (st == SolutionType.INFEASIBLE || st == SolutionType.VUOTUM) {
            normStatus = "INFEASIBLE";
        } else if (st == SolutionType.UNBOUNDED || st == SolutionType.UNLIMITED || st == SolutionType.ILLIMITATUM) {
            normStatus = "UNBOUNDED";
        } else if (st == SolutionType.FEASIBLE) {
            normStatus = "FEASIBLE";
            try {
                obj = milp.getSolution().getOptimumValue();
            } catch (Exception ignored) {
            }
        } else {
            normStatus = "FAILED";
        }

        emit(out, normStatus, rawStatus, obj, parseMs, solveMs, totalMs, "");
    }

    private static void runOjAlgo(Path mpsPath, long timeoutMs, int threads, boolean warmup, PrintStream out) {
        OjAlgoUtils.limitThreadsTo(threads);
        if (warmup) {
            warmupOjAlgo(threads);
        }

        long t0 = System.nanoTime();
        ExpressionsBasedModel model = ExpressionsBasedModel.parse(mpsPath.toFile());
        long t1 = System.nanoTime();

        double parseMs = (t1 - t0) / 1_000_000.0;
        long remainingMs = Math.max(1_000L, timeoutMs - (long) parseMs);

        model.options.parallelism(threads);
        model.options.time_abort = remainingMs;
        model.options.time_suffice = remainingMs;

        Optimisation.Sense sense = model.getOptimisationSense();
        Optimisation.Result res = (sense == Optimisation.Sense.MAX) ? model.maximise() : model.minimise();
        long t2 = System.nanoTime();

        double solveMs = (t2 - t1) / 1_000_000.0;
        double totalMs = (t2 - t0) / 1_000_000.0;

        Optimisation.State st = (res != null) ? res.getState() : null;
        String rawStatus = (st != null) ? st.name() : "NULL";
        String normStatus;
        double obj = Double.NaN;

        boolean nearTimeout = totalMs >= timeoutMs * 0.95;

        if (st != null && st.isOptimal()) {
            normStatus = "OPTIMAL";
            obj = res.getValue();
        } else if (st == Optimisation.State.INFEASIBLE) {
            normStatus = "INFEASIBLE";
        } else if (st == Optimisation.State.UNBOUNDED) {
            normStatus = "UNBOUNDED";
        } else if (nearTimeout) {
            normStatus = "TIMEOUT";
            if (st != null && st.isFeasible()) {
                obj = res.getValue();
            }
        } else if (st != null && st.isFeasible()) {
            normStatus = "FEASIBLE";
            obj = res.getValue();
        } else {
            normStatus = "FAILED";
        }

        emit(out, normStatus, rawStatus, obj, parseMs, solveMs, totalMs, "");
    }

    private static MILPThreadsNumber toSscThreads(int threads) {
        try {
            return MILPThreadsNumber.valueOf("N_" + threads);
        } catch (IllegalArgumentException e) {
            return MILPThreadsNumber.N_4;
        }
    }

    private static void emit(PrintStream out, String status, String rawStatus, double obj,
                             double parseMs, double solveMs, double totalMs, String detail) {
        String objStr = Double.isNaN(obj) ? "" : String.format(Locale.US, "%.8g", obj);
        out.printf(Locale.US, "%s%s|%s|%s|%.2f|%.2f|%.2f|%s%n",
                RESULT_PREFIX, status, rawStatus, objStr, parseMs, solveMs, totalMs, sanitize(detail));
    }

    private static String sanitize(String s) {
        if (s == null) {
            return "";
        }
        String clean = s.replace('|', '/').replace('\r', ' ').replace('\n', ' ').replace(';', ',').trim();
        return clean.length() > 160 ? clean.substring(0, 160) : clean;
    }
}
