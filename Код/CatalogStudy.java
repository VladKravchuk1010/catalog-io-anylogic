import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Locale;
import java.util.PriorityQueue;
import java.util.Random;

public final class CatalogStudy {
    static final int PAGE = 20;
    static final int WORKERS = 4;
    static final int HEADER = 96;
    static final int FULL_ROW = 640;
    static final double BANDWIDTH = 10_000; // bytes/ms
    static final int WARMUP = 250;
    static final int MEASURED = 1500;
    static final int REPLICATIONS = 20;

    enum Mode {
        CHATTY, WIDE, TARGETED;

        int calls() {
            return this == CHATTY ? PAGE + 1 : 1;
        }

        int bytes(int rows, int call) {
            return switch (this) {
                case CHATTY -> HEADER + (call == 0 ? PAGE * 48 : 16);
                case WIDE -> HEADER + rows * FULL_ROW;
                case TARGETED -> HEADER + PAGE * 64;
            };
        }

        long bytesPerPage(int rows) {
            long total = 0;
            for (int call = 0; call < calls(); call++) total += bytes(rows, call);
            return total;
        }
    }

    record Scenario(String id, double rate, int rows, double rtt) {}

    static final Scenario[] DESIGN = {
        new Scenario("base", 12, 500, 4),
        new Scenario("rate_low", 3, 500, 4),
        new Scenario("rate_high", 24, 500, 4),
        new Scenario("rows_low", 12, 100, 4),
        new Scenario("rows_high", 12, 1250, 4),
        new Scenario("rtt_low", 12, 500, 1),
        new Scenario("rtt_high", 12, 500, 12)
    };

    static double[] arrivals(int size, double rate, long seed) {
        Random random = new Random(seed);
        double[] times = new double[size];
        double now = 0;
        for (int i = 0; i < size; i++) {
            now -= 1000.0 / rate * Math.log1p(-random.nextDouble());
            times[i] = now;
        }
        return times;
    }

    static double dbService(int bytes) {
        return 0.25 + 0.000015 * bytes;
    }

    enum Stage { ARRIVAL, DB_DONE, LINK_READY, LINK_DONE }

    static final class PageRequest {
        final int index;
        int call;
        int bytes;
        double enteredQueue;

        PageRequest(int index) {
            this.index = index;
        }
    }

    record Step(double at, long order, Stage stage, PageRequest request) {}

    record Result(double mean, double p95, double queueDb, double queueLink,
                  double calls, double bytes) {}

    static final class Run {
        final Scenario scenario;
        final Mode mode;
        final double[] arrivals;
        final int warmup;
        final double[] durations;
        final PriorityQueue<Step> calendar = new PriorityQueue<>(
            Comparator.comparingDouble(Step::at).thenComparingLong(Step::order));
        final ArrayDeque<PageRequest> dbQueue = new ArrayDeque<>();
        final ArrayDeque<PageRequest> linkQueue = new ArrayDeque<>();
        long order;
        int busyDb;
        boolean busyLink;
        int completed;
        long calls;
        long bytes;
        double waitDb;
        double waitLink;

        Run(Scenario scenario, Mode mode, double[] arrivals, int warmup) {
            this.scenario = scenario;
            this.mode = mode;
            this.arrivals = arrivals;
            this.warmup = warmup;
            durations = new double[arrivals.length - warmup];
            schedule(arrivals[0], Stage.ARRIVAL, new PageRequest(0));
        }

        void schedule(double at, Stage stage, PageRequest request) {
            calendar.add(new Step(at, order++, stage, request));
        }

        double nextTime() {
            return calendar.isEmpty() ? Double.POSITIVE_INFINITY : calendar.element().at();
        }

        void requestDb(double now, PageRequest request) {
            request.bytes = mode.bytes(scenario.rows(), request.call);
            request.enteredQueue = now;
            dbQueue.addLast(request);
            if (request.index >= warmup) {
                calls++;
                bytes += request.bytes;
            }
            startDb(now);
        }

        void startDb(double now) {
            while (busyDb < WORKERS && !dbQueue.isEmpty()) {
                PageRequest request = dbQueue.removeFirst();
                if (request.index >= warmup) waitDb += now - request.enteredQueue;
                busyDb++;
                schedule(now + dbService(request.bytes), Stage.DB_DONE, request);
            }
        }

        void startLink(double now) {
            if (busyLink || linkQueue.isEmpty()) return;
            PageRequest request = linkQueue.removeFirst();
            if (request.index >= warmup) waitLink += now - request.enteredQueue;
            busyLink = true;
            schedule(now + request.bytes / BANDWIDTH, Stage.LINK_DONE, request);
        }

        void step() {
            Step event = calendar.remove();
            double now = event.at();
            PageRequest request = event.request();
            switch (event.stage()) {
                case ARRIVAL -> {
                    int next = request.index + 1;
                    if (next < arrivals.length) {
                        schedule(arrivals[next], Stage.ARRIVAL, new PageRequest(next));
                    }
                    requestDb(now, request);
                }
                case DB_DONE -> {
                    busyDb--;
                    startDb(now);
                    schedule(now + scenario.rtt(), Stage.LINK_READY, request);
                }
                case LINK_READY -> {
                    request.enteredQueue = now;
                    linkQueue.addLast(request);
                    startLink(now);
                }
                case LINK_DONE -> {
                    busyLink = false;
                    startLink(now);
                    request.call++;
                    if (request.call < mode.calls()) {
                        requestDb(now, request);
                    } else {
                        completed++;
                        if (request.index >= warmup) {
                            durations[request.index - warmup] = now - arrivals[request.index];
                        }
                    }
                }
            }
        }

        Result result() {
            int count = durations.length;
            if (completed != arrivals.length || busyDb != 0 || busyLink ||
                !calendar.isEmpty() || !dbQueue.isEmpty() || !linkQueue.isEmpty() ||
                calls != (long) count * mode.calls() ||
                bytes != count * mode.bytesPerPage(scenario.rows())) {
                throw new IllegalStateException("Нарушен баланс заявок, обращений или трафика");
            }
            double[] ordered = durations.clone();
            Arrays.sort(ordered);
            return new Result(Arrays.stream(ordered).average().orElseThrow(),
                ordered[(int) Math.ceil(0.95 * count) - 1], waitDb / count, waitLink / count,
                (double) calls / count, (double) bytes / count);
        }

        Result finish() {
            while (!calendar.isEmpty()) step();
            return result();
        }
    }

    static String verify() {
        Scenario base = DESIGN[0];
        StringBuilder text = new StringBuilder("mode,analytical_ms,simulated_ms,absolute_error_ms\n");
        long[] bytes = {3296, 320096, 1376};
        for (Mode mode : Mode.values()) {
            long expectedBytes = bytes[mode.ordinal()];
            double expected = mode.calls() * (base.rtt() + 0.25) + expectedBytes * 0.000115;
            Result result = new Run(base, mode, new double[] {0}, 0).finish();
            double error = Math.abs(expected - result.mean());
            if (error > 1e-9 || expectedBytes != result.bytes()) {
                throw new IllegalStateException("Аналитическая проверка: " + mode);
            }
            text.append(String.format(Locale.ROOT, "%s,%.8f,%.8f,%.12f%n",
                mode, expected, result.mean(), error));
        }
        Run burst = new Run(base, Mode.TARGETED, new double[] {0, 0, 0, 0, 0}, 0);
        burst.finish();
        double service = 0.25 + 1376 * 0.000015;
        double link = 1376.0 / BANDWIDTH;
        for (int i = 0; i < 5; i++) {
            double expected = 4 + service + (i + 1) * link;
            if (Math.abs(burst.durations[i] - expected) > 1e-9) {
                throw new IllegalStateException("Проверка очередности обслуживания");
            }
        }
        if (Math.abs(burst.waitDb - service) > 1e-9) {
            throw new IllegalStateException("Проверка очереди БД");
        }
        return text.toString();
    }

    static String batch() {
        StringBuilder csv = new StringBuilder(
            "scenario,rate_per_s,catalog_rows,rtt_ms,replication,seed,mode,mean_ms,p95_ms," +
            "mean_wait_db_ms,mean_wait_link_ms,calls_per_page,bytes_per_page\n");
        for (Scenario scenario : DESIGN) {
            for (int i = 1; i <= REPLICATIONS; i++) {
                long seed = 120600L + i;
                double[] stream = arrivals(WARMUP + MEASURED, scenario.rate(), seed);
                for (Mode mode : Mode.values()) {
                    Result result = new Run(scenario, mode, stream, WARMUP).finish();
                    csv.append(String.format(Locale.ROOT,
                        "%s,%.0f,%d,%.0f,%d,%d,%s,%.8f,%.8f,%.8f,%.8f,%.0f,%.0f%n",
                        scenario.id(), scenario.rate(), scenario.rows(), scenario.rtt(), i, seed, mode,
                        result.mean(), result.p95(), result.queueDb(), result.queueLink(),
                        result.calls(), result.bytes()));
                }
            }
        }
        return csv.toString();
    }

    public static void main(String[] args) throws java.io.IOException {
        if (args.length != 1) throw new IllegalArgumentException("Укажи папку для результатов");
        java.nio.file.Path folder = java.nio.file.Path.of(args[0]);
        java.nio.file.Files.createDirectories(folder);
        java.nio.file.Files.writeString(folder.resolve("verification.csv"), verify());
        java.nio.file.Files.writeString(folder.resolve("runs.csv"), batch());
    }
}
