import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Random;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * GC-induced metastability workload with optional MAPE-K autonomic controller.
 *
 * Args:
 *   0: arrival rate (RPS)
 *   1: trigger duration ms (&lt;0 = load-spike stages)
 *   2: experiment duration (s)
 *   3: auto-detect metastable failure (0/1)
 *   4: (optional) MAPE-K enabled (0/1, default 1)
 */
class Result {
    public long arrival_t;
    public long start_t;
    public long completion_t;
    public long arrival_uptime;
    public long completion_uptime;
    public int rejected; // 0 admitted, 1 shed by admission control
}

enum SystemMode {
    NORMAL, VULNERABLE, METASTABLE, RECOVERING
}

/** Shared experiment + controller state. */
class Global {
    public static int MAX_T = 100;
    public static int MIN_T = 10;
    public static String record_filepath = "./exp_record.csv";
    public static String mapek_filepath = "./mapek.csv";

    public static int num_reqs;
    public static Result[] results;

    public static boolean warmup = true;
    public static int warmup_endtime_offset = 20; // s
    public static int warmup_sleep_dur = 10000; // ms
    public static double warmup_interarrival_time = 0.01; // s
    public static int num_warmup_reqs = (int) ((1 / warmup_interarrival_time) * warmup_endtime_offset);
    public static int curr_arrival_rate;

    // load-spike stages
    public static int stage_dur;
    public static int original_arrival_rate;
    public static int highest_arrival_rate;
    public static int arr_after_first_load_shedding;
    public static int arr_after_second_load_shedding;
    public static int arr_after_third_load_shedding;

    // capacity-degradation trigger
    public static int trigger_dur;
    public static int trigger_offset;
    public static boolean apply_trigger = false;

    public static boolean auto_detect = false;
    public static int num_data_before_trigger = 0;
    public static long sum_latency_before_trigger = 0;
    public static int num_reqs_back_to_normal_latency = 0;
    public static int window_for_success = 30;

    // MAPE-K
    public static boolean mapek_enabled = true;
    public static final int MAPEK_PERIOD_MS = 200;
    public static final AtomicBoolean admitNew = new AtomicBoolean(true);
    public static final AtomicInteger poolTarget = new AtomicInteger(MAX_T);
    public static final AtomicLong rejectedCount = new AtomicLong(0);
    public static final AtomicLong admittedCount = new AtomicLong(0);

    /** Recent queue delays (ns), bounded window for Monitor. */
    public static final Deque<Long> recentQueueDelaysNs = new ArrayDeque<Long>();
    public static final Object delayLock = new Object();
    public static final int DELAY_WINDOW = 256;

    public static volatile SystemMode mode = SystemMode.NORMAL;
    public static Knowledge knowledge = new Knowledge();
}

/**
 * Knowledge base: learned break points and safe operating envelopes.
 * W_base  — baseline mean queue delay (ms) under stable load
 * W_break — queue delay at first metastability crossing
 * H_break — heap occupancy (%) at that crossing
 * c_safe  — concurrency that kept GC fraction below crisis after recovery
 * a_rate  — admission probability in [0,1]
 */
class Knowledge {
    public volatile double baselineQueueDelayMs = 50.0;
    public volatile double breakLatencyMs = Double.NaN;
    public volatile double breakHeapPct = Double.NaN;
    public volatile int safePoolSize = Global.MAX_T / 2;
    public volatile double admissionRate = 1.0;
    public volatile boolean calibrated = false;
    public volatile int calibrationSamples = 0;
    public volatile double calibrationSumMs = 0.0;
}

class Task implements Runnable {
    private final RuntimeMXBean bean = ManagementFactory.getRuntimeMXBean();
    private final int index;

    public Task(int index) {
        this.index = index;
    }

    public void run() {
        try {
            Global.results[index].start_t = System.nanoTime();
            long qDelay = Global.results[index].start_t - Global.results[index].arrival_t;
            synchronized (Global.delayLock) {
                Global.recentQueueDelaysNs.addLast(qDelay);
                while (Global.recentQueueDelaysNs.size() > Global.DELAY_WINDOW) {
                    Global.recentQueueDelaysNs.removeFirst();
                }
            }

            // ~0.5 MiB live during service (256*256 refs to int[2])
            int[][] intArray = new int[256 * 256][];
            for (int i = 0; i < 256 * 256; i++) {
                intArray[i] = new int[2];
                for (int j = 0; j < 2; j++) {
                    intArray[i][j] = i;
                }
            }
            Thread.sleep(100);
            int local_elem = intArray[0][0];
            if (local_elem < 0) {
                System.out.println("unreachable");
            }

            Global.results[index].completion_t = System.nanoTime();
            Global.results[index].completion_uptime = bean.getUptime();

            if (Global.apply_trigger && index > Global.num_warmup_reqs
                    && index < Global.num_warmup_reqs + Global.curr_arrival_rate * Global.trigger_offset) {
                Global.num_data_before_trigger += 1;
                Global.sum_latency_before_trigger +=
                        Global.results[index].completion_t - Global.results[index].arrival_t;
            } else if (Global.apply_trigger && Global.auto_detect
                    && index > Global.num_warmup_reqs
                            + Global.curr_arrival_rate * (Global.trigger_offset + Global.trigger_dur / 1e3 + 10)) {
                double avg_latency_before_trigger =
                        Global.sum_latency_before_trigger / (double) Global.num_data_before_trigger;
                long curr_latency =
                        Global.results[index].completion_t - Global.results[index].arrival_t;
                if ((double) curr_latency < 1.1 * avg_latency_before_trigger) {
                    Global.num_reqs_back_to_normal_latency += 1;
                }
                if (Global.num_reqs_back_to_normal_latency
                        > Global.window_for_success * Global.curr_arrival_rate) {
                    System.out.println("System succeeds due to latency(ms): " + curr_latency / 1e6
                            + " is below or about the same as the average before the trigger: "
                            + avg_latency_before_trigger / 1e6);
                    FileWriter fw = new FileWriter(Global.record_filepath, true);
                    fw.write(Global.curr_arrival_rate + "," + Global.trigger_dur + ","
                            + Global.num_reqs / Global.curr_arrival_rate + "," + "Success\n");
                    fw.close();
                    System.exit(0);
                }
            }
        } catch (Exception e) {
            System.out.println("Exception is caught");
            e.printStackTrace(System.out);
            System.exit(0);
        }
    }
}

/**
 * MAPE-K control loop.
 *
 * Monitor: queue delay window, JMX GC time/count, heap occupancy, pool metrics.
 * Analyze: acceleration of W_q + GC duty cycle → metastability score.
 * Plan/Execute: hybrid admission shedding + elastic pool contraction.
 * Knowledge: persist break thresholds and safe concurrency.
 */
class MapekController implements Runnable {
    private final ThreadPoolExecutor pool;
    private final FileWriter log;
    private final AtomicBoolean running = new AtomicBoolean(true);

    private long prevGcTimeMs = 0;
    private long prevSampleWallMs = 0;
    private double prevWqMs = Double.NaN;
    private double prevDeltaWq = 0.0;

    // Analyze thresholds (dimensionless / ms)
    private static final double GC_FRAC_WARN = 0.08;
    private static final double GC_FRAC_CRIT = 0.18;
    private static final double WQ_FACTOR_VULN = 2.0;
    private static final double WQ_FACTOR_META = 4.0;
    private static final double ACCEL_ALPHA = 1.25;
    private static final double SCORE_META = 3.5;
    private static final double SCORE_VULN = 1.8;
    private static final double RECOVER_WQ_FACTOR = 1.4;
    private static final double RECOVER_GC_FRAC = 0.06;

    MapekController(ThreadPoolExecutor pool, FileWriter log) {
        this.pool = pool;
        this.log = log;
    }

    void stop() {
        running.set(false);
    }

    public void run() {
        prevSampleWallMs = System.currentTimeMillis();
        prevGcTimeMs = totalGcTimeMs();
        try {
            while (running.get()) {
                Thread.sleep(Global.MAPEK_PERIOD_MS);
                mapekStep();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.out.println("MAPE-K exception:");
            e.printStackTrace(System.out);
        }
    }

    private void mapekStep() throws IOException {
        // ---- Monitor ----
        double wqMs = meanQueueDelayMs();
        long now = System.currentTimeMillis();
        long gcNow = totalGcTimeMs();
        double dtMs = Math.max(1.0, (double) (now - prevSampleWallMs));
        double dGc = Math.max(0.0, (double) (gcNow - prevGcTimeMs));
        double gcFrac = dGc / dtMs; // fraction of wall time spent in GC over interval
        double heapPct = heapOccupancyPct();
        int qLen = pool.getQueue().size();
        int active = pool.getActiveCount();
        int poolSize = pool.getPoolSize();

        prevSampleWallMs = now;
        prevGcTimeMs = gcNow;

        // ---- Knowledge: calibrate baseline during early NORMAL samples ----
        Knowledge k = Global.knowledge;
        if (!k.calibrated && Global.mode == SystemMode.NORMAL && !Double.isNaN(wqMs) && wqMs > 0) {
            k.calibrationSumMs += wqMs;
            k.calibrationSamples += 1;
            if (k.calibrationSamples >= 25) {
                k.baselineQueueDelayMs = k.calibrationSumMs / k.calibrationSamples;
                k.calibrated = true;
                System.out.println("MAPE-K Knowledge: calibrated W_base="
                        + String.format("%.2f", k.baselineQueueDelayMs) + " ms");
            }
        }
        double wBase = Math.max(1.0, k.baselineQueueDelayMs);

        // ---- Analyze ----
        double deltaWq = 0.0;
        double accel = 0.0;
        if (!Double.isNaN(wqMs) && !Double.isNaN(prevWqMs)) {
            deltaWq = wqMs - prevWqMs;
            if (prevDeltaWq > 0 && deltaWq > ACCEL_ALPHA * prevDeltaWq) {
                accel = deltaWq / Math.max(prevDeltaWq, 1e-3);
            } else if (deltaWq > 0 && prevDeltaWq <= 0) {
                accel = 1.0;
            }
        }
        // Metastability score:
        //   S = (W_q / W_base) * (1 + β g) * (1 + γ max(0, a-1))
        // with β=4, γ=0.5 — couples queue blow-up to GC duty cycle and acceleration.
        double beta = 4.0;
        double gamma = 0.5;
        double wRatio = Double.isNaN(wqMs) ? 1.0 : (wqMs / wBase);
        double score = wRatio * (1.0 + beta * gcFrac) * (1.0 + gamma * Math.max(0.0, accel - 1.0));

        boolean superlinear = accel > ACCEL_ALPHA;
        boolean gcHot = gcFrac >= GC_FRAC_WARN;
        boolean gcCrit = gcFrac >= GC_FRAC_CRIT;

        SystemMode next = Global.mode;
        if (Global.mode == SystemMode.NORMAL) {
            if (score >= SCORE_META || (wRatio >= WQ_FACTOR_META && gcCrit)) {
                next = SystemMode.METASTABLE;
            } else if (score >= SCORE_VULN || (wRatio >= WQ_FACTOR_VULN && gcHot) || superlinear && gcHot) {
                next = SystemMode.VULNERABLE;
            }
        } else if (Global.mode == SystemMode.VULNERABLE) {
            if (score >= SCORE_META || (wRatio >= WQ_FACTOR_META && gcCrit)) {
                next = SystemMode.METASTABLE;
            } else if (wRatio < RECOVER_WQ_FACTOR && gcFrac < RECOVER_GC_FRAC) {
                next = SystemMode.RECOVERING;
            }
        } else if (Global.mode == SystemMode.METASTABLE) {
            if (wRatio < WQ_FACTOR_VULN && gcFrac < GC_FRAC_WARN) {
                next = SystemMode.RECOVERING;
            }
        } else if (Global.mode == SystemMode.RECOVERING) {
            if (score >= SCORE_META || (wRatio >= WQ_FACTOR_META && gcCrit)) {
                next = SystemMode.METASTABLE;
            } else if (wRatio < RECOVER_WQ_FACTOR && gcFrac < RECOVER_GC_FRAC) {
                next = SystemMode.NORMAL;
            }
        }

        if (next == SystemMode.METASTABLE && Global.mode != SystemMode.METASTABLE) {
            if (Double.isNaN(k.breakLatencyMs)) {
                k.breakLatencyMs = wqMs;
                k.breakHeapPct = heapPct;
                // Safe concurrency: shrink so live task footprint fits ~half free heap.
                // Each task holds ~0.5 MiB; keep headroom for GC.
                int fromHeap = estimateSafePool(heapPct);
                k.safePoolSize = Math.max(Global.MIN_T, Math.min(Global.MAX_T / 2, fromHeap));
                System.out.println("MAPE-K Knowledge: break W_q=" + String.format("%.2f", k.breakLatencyMs)
                        + " ms, heap=" + String.format("%.1f", k.breakHeapPct)
                        + "%, c_safe=" + k.safePoolSize);
            }
        }

        Global.mode = next;
        prevDeltaWq = deltaWq;
        prevWqMs = wqMs;

        // ---- Plan & Execute ----
        executeMitigation(next, k, wRatio, gcFrac, qLen);

        log.write(now + "," + next.name() + ","
                + String.format("%.3f", Double.isNaN(wqMs) ? -1 : wqMs) + ","
                + String.format("%.4f", gcFrac) + ","
                + String.format("%.3f", score) + ","
                + pool.getCorePoolSize() + ","
                + String.format("%.3f", k.admissionRate) + ","
                + String.format("%.2f", heapPct) + ","
                + qLen + "," + active + "," + poolSize + "\n");
        log.flush();
    }

    private void executeMitigation(SystemMode mode, Knowledge k, double wRatio, double gcFrac, int qLen) {
        int targetPool = Global.MAX_T;
        double admit = 1.0;

        if (mode == SystemMode.VULNERABLE) {
            // Soft shedding: reduce admission proportional to excess queue delay.
            admit = clamp(1.0 / Math.max(1.0, wRatio / WQ_FACTOR_VULN), 0.35, 0.85);
            targetPool = Math.max(k.safePoolSize, (int) (Global.MAX_T * 0.7));
            if (qLen > Global.MAX_T * 2) {
                admit = Math.min(admit, 0.5);
            }
        } else if (mode == SystemMode.METASTABLE) {
            // Hard hybrid: aggressive shed + contract concurrency to cut GC scan set.
            admit = clamp(0.15 / Math.max(0.5, gcFrac / GC_FRAC_CRIT), 0.05, 0.40);
            targetPool = k.safePoolSize;
            if (!Double.isNaN(k.breakLatencyMs) && wRatio > WQ_FACTOR_META) {
                // Tighten further using learned break latency.
                admit = Math.min(admit, 0.20);
                targetPool = Math.max(Global.MIN_T, k.safePoolSize - 5);
            }
        } else if (mode == SystemMode.RECOVERING) {
            admit = 0.75;
            targetPool = Math.min(Global.MAX_T, k.safePoolSize + (Global.MAX_T - k.safePoolSize) / 2);
        } else {
            admit = 1.0;
            targetPool = Global.MAX_T;
            // Slowly raise safe pool if recovery sustained.
            if (k.calibrated && gcFrac < RECOVER_GC_FRAC) {
                k.safePoolSize = Math.min(Global.MAX_T, k.safePoolSize + 1);
            }
        }

        k.admissionRate = admit;
        Global.poolTarget.set(targetPool);
        applyPoolSize(targetPool);

        // Hard close only under extreme backlog; otherwise per-request Bernoulli(admissionRate).
        Global.admitNew.set(!(qLen > Global.MAX_T * 4 && mode != SystemMode.NORMAL));
    }

    private void applyPoolSize(int target) {
        target = Math.max(Global.MIN_T, Math.min(Global.MAX_T, target));
        int max = pool.getMaximumPoolSize();
        if (target > max) {
            pool.setMaximumPoolSize(target);
            pool.setCorePoolSize(target);
        } else {
            pool.setCorePoolSize(target);
            pool.setMaximumPoolSize(target);
        }
    }

    private static int estimateSafePool(double heapPct) {
        // Heuristic: freeFraction * heapBudget / 0.5MiB, capped.
        double freeFrac = Math.max(0.05, (100.0 - heapPct) / 100.0);
        // Assume MaxHeap ~256m → ~512 slots of 0.5MiB; scale by free fraction * 0.5 headroom.
        int slots = (int) (512 * freeFrac * 0.5);
        return Math.max(Global.MIN_T, slots);
    }

    private double meanQueueDelayMs() {
        long sum = 0;
        int n = 0;
        synchronized (Global.delayLock) {
            for (Long d : Global.recentQueueDelaysNs) {
                sum += d;
                n++;
            }
        }
        if (n == 0) {
            return Double.NaN;
        }
        return (sum / (double) n) / 1e6;
    }

    private long totalGcTimeMs() {
        long t = 0;
        List<GarbageCollectorMXBean> gcs = ManagementFactory.getGarbageCollectorMXBeans();
        for (GarbageCollectorMXBean gc : gcs) {
            long ct = gc.getCollectionTime();
            if (ct > 0) {
                t += ct;
            }
        }
        return t;
    }

    private double heapOccupancyPct() {
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = mem.getHeapMemoryUsage();
        if (heap.getMax() <= 0) {
            return 0.0;
        }
        return 100.0 * heap.getUsed() / (double) heap.getMax();
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}

public class GCMetastability {
    static Random rand = new Random();

    public static double getExp(double lambda) {
        return Math.log(1 - rand.nextDouble()) / (-lambda);
    }

    private static void cleanOutputFiles() {
        String[] files = { "job.csv", "gc.csv", "gc.log", "mapek.csv", "exp_record.csv", "experiment.log" };
        for (String f : files) {
            File file = new File(f);
            if (file.exists() && !file.delete()) {
                System.out.println("Warning: could not delete " + f);
            }
        }
    }

    /** Admission decision for one arrival (uses Knowledge.admissionRate + gate). */
    private static boolean shouldAdmit() {
        if (!Global.mapek_enabled) {
            return true;
        }
        Knowledge k = Global.knowledge;
        if (k.admissionRate >= 0.999) {
            return true;
        }
        if (!Global.admitNew.get()) {
            return false;
        }
        return rand.nextDouble() < k.admissionRate;
    }

    public static void main(String[] args) {
        if (args.length < 4) {
            System.out.println(
                    "Usage: GCMetastability <rps> <trigger_ms> <exp_dur_s> <auto_detect> [mapek_enable]");
            System.exit(0);
        }

        cleanOutputFiles();

        Global.curr_arrival_rate = Integer.parseInt(args[0]);
        Global.trigger_dur = Integer.parseInt(args[1]);

        if (Integer.parseInt(args[3]) > 0) {
            Global.auto_detect = true;
        }
        if (args.length >= 5) {
            Global.mapek_enabled = Integer.parseInt(args[4]) > 0;
        }

        if (Global.trigger_dur < 0) {
            int rps_level_interval = 40;
            Global.original_arrival_rate = Global.curr_arrival_rate;
            Global.highest_arrival_rate = Global.original_arrival_rate + rps_level_interval;
            Global.arr_after_first_load_shedding = Global.highest_arrival_rate - rps_level_interval;
            Global.arr_after_second_load_shedding = Global.arr_after_first_load_shedding - rps_level_interval;
            Global.arr_after_third_load_shedding = Global.arr_after_second_load_shedding - rps_level_interval;

            Global.stage_dur = Integer.parseInt(args[2]) / 5;
            Global.num_reqs = Global.num_warmup_reqs
                    + (Global.original_arrival_rate * Global.stage_dur)
                    + (Global.highest_arrival_rate * Global.stage_dur)
                    + (Global.arr_after_first_load_shedding * Global.stage_dur)
                    + (Global.arr_after_second_load_shedding * Global.stage_dur)
                    + (Global.arr_after_third_load_shedding * Global.stage_dur);
            System.out.println("Running experiment with load-spike trigger");
        } else {
            Global.apply_trigger = true;
            Global.num_reqs = Global.curr_arrival_rate * Integer.parseInt(args[2]);
            Global.trigger_offset = Global.warmup_endtime_offset + (int) (Global.warmup_sleep_dur / 1000);
            System.out.println("Running experiment with capacity degradation trigger [rps_triggerDur(ms)_expDur(s)]: "
                    + Global.curr_arrival_rate + "_" + Global.trigger_dur + "_"
                    + Global.num_reqs / Global.curr_arrival_rate);
        }

        System.out.println("MAPE-K controller: " + (Global.mapek_enabled ? "ENABLED" : "DISABLED"));

        try {
            Thread.sleep(2000);
        } catch (Exception e) {
            System.out.println(e);
            System.exit(0);
        }

        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                Global.MAX_T,
                Global.MAX_T,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>());
        pool.allowCoreThreadTimeOut(true);

        RuntimeMXBean bean = ManagementFactory.getRuntimeMXBean();
        String filepath = "job.csv";

        Global.results = new Result[Global.num_reqs];
        for (int i = 0; i < Global.num_reqs; i++) {
            Global.results[i] = new Result();
        }

        MapekController controller = null;
        Thread controllerThread = null;
        FileWriter mapekLog = null;
        if (Global.mapek_enabled) {
            try {
                mapekLog = new FileWriter(Global.mapek_filepath, false);
                mapekLog.write(
                        "wall_ms,mode,queue_delay_ms,gc_frac,score,pool_size,admission_rate,heap_pct,qlen,active,pool_threads\n");
                controller = new MapekController(pool, mapekLog);
                controllerThread = new Thread(controller, "mapek-controller");
                controllerThread.setDaemon(true);
                controllerThread.start();
            } catch (IOException ioe) {
                System.out.println("Failed to start MAPE-K log: " + ioe);
            }
        }

        long start_time = System.nanoTime();
        long measurement_start_time = System.nanoTime();
        long arrival_time = start_time;

        if (!Global.warmup) {
            Global.num_warmup_reqs = 0;
        }

        for (int i = 0; i < Global.num_reqs; i++) {
            try {
                double sleep_dur;
                if (i < Global.num_warmup_reqs) {
                    sleep_dur = Global.warmup_interarrival_time;
                } else {
                    sleep_dur = getExp(Global.curr_arrival_rate);
                }
                arrival_time += (long) (sleep_dur * 1e9);

                long current_time = System.nanoTime();
                if (arrival_time > current_time) {
                    Thread.sleep((arrival_time - current_time) / 1000000L);
                }

                Global.results[i].arrival_t = arrival_time;
                Global.results[i].arrival_uptime = bean.getUptime();

                if (!shouldAdmit()) {
                    Global.results[i].rejected = 1;
                    Global.rejectedCount.incrementAndGet();
                } else {
                    Global.results[i].rejected = 0;
                    Global.admittedCount.incrementAndGet();
                    pool.execute(new Task(i));
                }

                if (Global.warmup && (i == Global.num_warmup_reqs)) {
                    System.out.println("Warm-up finished, sleeping...");
                    Thread.sleep(Global.warmup_sleep_dur);
                    arrival_time += Global.warmup_sleep_dur * 1000000L;
                    System.out.println("Start running experiment at RPS=" + Global.curr_arrival_rate);
                    measurement_start_time = System.nanoTime();
                } else if (Global.apply_trigger
                        && i == Global.num_warmup_reqs + (Global.curr_arrival_rate * Global.trigger_offset)) {
                    System.out.println("Applying capacity degradation trigger...");
                    Thread.sleep(Global.trigger_dur);
                    System.out.println("Finished applying capacity degradation trigger.");
                }

                if (Global.trigger_dur < 0) {
                    if (i == Global.num_warmup_reqs + (Global.original_arrival_rate * Global.stage_dur)) {
                        System.out.println("Goes up to highest RPS level...");
                        Global.curr_arrival_rate = Global.highest_arrival_rate;
                    } else if (i == Global.num_warmup_reqs + (Global.original_arrival_rate * Global.stage_dur)
                            + (Global.highest_arrival_rate * Global.stage_dur)) {
                        System.out.println("1st load shedding...");
                        Global.curr_arrival_rate = Global.arr_after_first_load_shedding;
                    } else if (i == Global.num_warmup_reqs + (Global.original_arrival_rate * Global.stage_dur)
                            + (Global.highest_arrival_rate * Global.stage_dur)
                            + (Global.arr_after_first_load_shedding * Global.stage_dur)) {
                        System.out.println("2nd load shedding...");
                        Global.curr_arrival_rate = Global.arr_after_second_load_shedding;
                    } else if (i == Global.num_warmup_reqs + (Global.original_arrival_rate * Global.stage_dur)
                            + (Global.highest_arrival_rate * Global.stage_dur)
                            + (Global.arr_after_first_load_shedding * Global.stage_dur)
                            + (Global.arr_after_second_load_shedding * Global.stage_dur)) {
                        System.out.println("3rd load shedding...");
                        Global.curr_arrival_rate = Global.arr_after_third_load_shedding;
                    }
                }
            } catch (Exception e) {
                System.out.println("Exception is caught");
                e.printStackTrace(System.out);
                System.exit(0);
            } catch (OutOfMemoryError E) {
                System.exit(0);
            }
        }

        if (controller != null) {
            controller.stop();
        }
        pool.shutdown();
        try {
            pool.awaitTermination(120, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            pool.shutdownNow();
            Thread.currentThread().interrupt();
        }

        long completion_time = System.nanoTime();
        double throughput = (double) (Global.admittedCount.get())
                / ((double) (completion_time - measurement_start_time) / 1e9);
        System.out.println("Throughput is: " + throughput);
        System.out.println("Admitted: " + Global.admittedCount.get()
                + " Rejected: " + Global.rejectedCount.get()
                + " Mode(final): " + Global.mode);
        if (Global.knowledge.calibrated) {
            System.out.println("Knowledge W_base=" + Global.knowledge.baselineQueueDelayMs
                    + " W_break=" + Global.knowledge.breakLatencyMs
                    + " H_break=" + Global.knowledge.breakHeapPct
                    + " c_safe=" + Global.knowledge.safePoolSize);
        }

        if (Global.apply_trigger && Global.num_data_before_trigger > 0) {
            double avg_latency_before_trigger =
                    Global.sum_latency_before_trigger / (double) Global.num_data_before_trigger;
            System.out.println("Average latency before trigger is: " + avg_latency_before_trigger / 1e6
                    + "ms from " + Global.num_data_before_trigger + " samples.");
        }

        try {
            // overwrite (not append) to avoid duplicate headers across runs
            FileWriter fw = new FileWriter(filepath, false);
            fw.write("arrival_t,start_t,completion_t,arrival_uptime,completion_uptime,rejected\n");
            for (int i = 0; i < Global.num_reqs; i++) {
                fw.write(Global.results[i].arrival_t + ","
                        + Global.results[i].start_t + ","
                        + Global.results[i].completion_t + ","
                        + Global.results[i].arrival_uptime + ","
                        + Global.results[i].completion_uptime + ","
                        + Global.results[i].rejected + "\n");
            }
            fw.close();

            if (mapekLog != null) {
                mapekLog.close();
            }

            if (Global.auto_detect) {
                FileWriter fw2 = new FileWriter(Global.record_filepath, true);
                fw2.write(Global.curr_arrival_rate + "," + Global.trigger_dur + ","
                        + Global.num_reqs / Math.max(1, Global.curr_arrival_rate) + ",Failure\n");
                fw2.close();
                System.out.println(
                        "System showed metastable failure due to high latency persists till the end of the experiment.");
            }
        } catch (IOException ioe) {
            System.out.println(ioe);
            ioe.printStackTrace(System.out);
            System.exit(0);
        }

        // Non-daemon pool workers can keep the JVM alive without an explicit exit.
        System.exit(0);
    }
}
