package com.geniee.lsmtree.benchmark;

import com.geniee.lsmtree.entity.DB;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Repeatable benchmark runner. Initialization, warm-up, and final flush are
 * measured separately from the reported operation interval.
 */
public final class DatabaseBenchmark {
    private static final int DEFAULT_OPERATION_COUNT = 100_000;
    private static final int DEFAULT_DATASET_SIZE = 100_000;
    private static final int DEFAULT_RUNS = 3;
    private static final int DEFAULT_WARMUP_COUNT = 1_000;
    private static final int DEFAULT_VALUE_SIZE = 100;
    private static final long DEFAULT_SEED = 42L;
    private static final String[] CSV_HEADER = {
        "workload", "adapter", "operation_count", "actual_operations", "dataset_size", "seed",
        "execution_id", "run_number", "write_percent", "read_percent", "value_size_bytes",
        "warmup_operations",
        "elapsed_nanos", "throughput_ops_per_second", "average_latency_micros",
        "p50_latency_micros", "p99_latency_micros", "latency_sample_count",
        "latency_sample_capacity", "database_size_bytes", "open_initialization_nanos",
        "dataset_initialization_nanos", "warmup_nanos", "warmup_flush_nanos",
        "final_flush_nanos", "durability", "database_configuration"
    };

    private DatabaseBenchmark() {
    }

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        Files.createDirectories(config.databaseRoot());
        List<RunResult> results = new ArrayList<>();
        String executionId = Instant.now().toString().replace(':', '-') + "-"
                + UUID.randomUUID().toString().substring(0, 8);

        System.out.println("LSM-tree benchmark (local evidence; not a production benchmark)");
        System.out.printf(Locale.ROOT,
                "OS: %s %s | Java: %s | processors: %d%n",
                System.getProperty("os.name"),
                System.getProperty("os.version"),
                System.getProperty("java.version"),
                Runtime.getRuntime().availableProcessors());
        System.out.printf(Locale.ROOT,
                "Operations/workload: %,d | dataset keys: %,d | runs: %d | seed: %d | warm-up: %,d | value bytes: %d%n",
                config.operations(),
                config.datasetSize(),
                config.runs(),
                config.seed(),
                config.warmupOperations(),
                config.valueSize());
        System.out.println("Latencies use a deterministic-seed reservoir sample of up to "
                + LatencySampler.SAMPLE_CAPACITY
                + " observations; all-operation average and elapsed time are exact.");

        for (Workload workload : config.workloads()) {
            for (String adapter : config.adapters()) {
                for (int run = 1; run <= config.runs(); run++) {
                    RunResult result = runOnce(config, workload, adapter, run, executionId);
                    results.add(result);
                    printRun(result);
                }
                printMedian(workload, adapter, results);
            }
        }

        writeCsv(config.csv(), results);
        System.out.println("\nCSV results: " + config.csv().toAbsolutePath());
    }

    private static RunResult runOnce(
            Config config, Workload workload, String adapterName, int run, String executionId)
            throws Exception {
        Path databaseDirectory = config.databaseRoot()
                .resolve(executionId)
                .resolve(workload.name().toLowerCase(Locale.ROOT))
                .resolve(adapterName)
                .resolve("run-" + run);
        Files.createDirectories(databaseDirectory.getParent());

        long openStarted = System.nanoTime();
        DatabaseBenchmarkAdapter adapter = openAdapter(adapterName, databaseDirectory, config);
        long openNanos = System.nanoTime() - openStarted;
        long datasetStarted = System.nanoTime();
        try (adapter) {
            for (int i = 0; i < config.datasetSize(); i++) {
                adapter.put(key(i), BenchmarkWorkload.value(config.seed(), i, config.valueSize()));
            }
            long datasetNanos = System.nanoTime() - datasetStarted;

            long warmupStarted = System.nanoTime();
            BenchmarkWorkload.Iterator warmup = BenchmarkWorkload.iterator(
                    config.seed() ^ 0x6a09e667f3bcc909L,
                    config.datasetSize(),
                    config.valueSize(),
                    workload.writePercent());
            execute(adapter, warmup, config.warmupOperations());
            long warmupNanos = System.nanoTime() - warmupStarted;
            long warmupFlushStarted = System.nanoTime();
            adapter.flush();
            long warmupFlushNanos = System.nanoTime() - warmupFlushStarted;

            BenchmarkWorkload.Iterator measured = BenchmarkWorkload.iterator(
                    config.seed(),
                    config.datasetSize(),
                    config.valueSize(),
                    workload.writePercent());
            LatencySampler latencies = new LatencySampler(
                    config.seed() ^ ((long) workload.ordinal() << 32) ^ run);
            long elapsedStarted = System.nanoTime();
            long latencySumNanos = 0;
            int actualOperations = 0;
            while (actualOperations < config.operations()) {
                BenchmarkWorkload.Operation operation = measured.next();
                long operationStarted = System.nanoTime();
                apply(adapter, operation);
                long latency = System.nanoTime() - operationStarted;
                latencySumNanos += latency;
                latencies.add(latency);
                actualOperations++;
            }
            long elapsedNanos = System.nanoTime() - elapsedStarted;

            long finalFlushStarted = System.nanoTime();
            adapter.flush();
            long finalFlushNanos = System.nanoTime() - finalFlushStarted;
            long databaseBytes = directoryBytes(databaseDirectory);
            double throughput = actualOperations / (elapsedNanos / 1_000_000_000.0);
            return new RunResult(
                    workload,
                    adapterName,
                    config,
                    run,
                    executionId,
                    actualOperations,
                    elapsedNanos,
                    throughput,
                    latencySumNanos / (double) actualOperations / 1_000.0,
                    latencies.percentileMicros(0.50),
                    latencies.percentileMicros(0.99),
                    latencies.sampleCount(),
                    databaseBytes,
                    openNanos,
                    datasetNanos,
                    warmupNanos,
                    warmupFlushNanos,
                    finalFlushNanos,
                    adapter.durabilityDescription(),
                    adapter.configurationDescription());
        }
    }

    private static DatabaseBenchmarkAdapter openAdapter(String name, Path directory, Config config)
            throws Exception {
        if ("lsm".equals(name)) {
            return new LsmAdapter(
                    DB.open(
                            directory.toString(),
                            config.memtableBytes(),
                            config.sparseIndexInterval(),
                            config.bloomFalsePositiveProbability()),
                    config);
        }
        Class<?> adapterType;
        try {
            adapterType = Class.forName("com.geniee.lsmtree.benchmark.RocksDbAdapter");
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(
                    "RocksDB adapter is not compiled. Activate the rocksdb-benchmark Maven profile.",
                    e);
        }
        try {
            return (DatabaseBenchmarkAdapter) adapterType.getDeclaredMethod("open", Path.class)
                    .invoke(null, directory);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw e;
        }
    }

    private static void execute(
            DatabaseBenchmarkAdapter adapter, BenchmarkWorkload.Iterator workload, int count)
            throws Exception {
        for (int i = 0; i < count; i++) {
            apply(adapter, workload.next());
        }
    }

    private static void apply(DatabaseBenchmarkAdapter adapter, BenchmarkWorkload.Operation operation)
            throws Exception {
        if (operation.put()) {
            adapter.put(key(operation.keyIndex()), operation.value());
        } else {
            adapter.get(key(operation.keyIndex()));
        }
    }

    private static String key(int index) {
        return "key-" + index;
    }

    private static void printRun(RunResult result) {
        System.out.printf(Locale.ROOT,
                "%n%s / %s / run %d: actual operations=%d, elapsed=%.3f ms, throughput=%.2f ops/s, "
                        + "avg=%.2f us, p50=%.2f us, p99=%.2f us, database=%d bytes%n"
                        + "  Initialization: open %.3f ms; dataset %.3f ms; warm-up (%d ops) %.3f ms; "
                        + "warm-up flush %.3f ms; final flush %.3f ms%n"
                        + "  Durability: %s | config: %s%n",
                result.workload().label(),
                result.adapter(),
                result.run(),
                result.actualOperations(),
                result.elapsedNanos() / 1_000_000.0,
                result.throughput(),
                result.averageLatencyMicros(),
                result.p50LatencyMicros(),
                result.p99LatencyMicros(),
                result.databaseBytes(),
                result.openNanos() / 1_000_000.0,
                result.datasetNanos() / 1_000_000.0,
                result.config().warmupOperations(),
                result.warmupNanos() / 1_000_000.0,
                result.warmupFlushNanos() / 1_000_000.0,
                result.finalFlushNanos() / 1_000_000.0,
                result.durability(),
                result.databaseConfiguration());
    }

    private static void printMedian(Workload workload, String adapter, List<RunResult> results) {
        double[] throughputs = results.stream()
                .filter(result -> result.workload() == workload && result.adapter().equals(adapter))
                .mapToDouble(RunResult::throughput)
                .sorted()
                .toArray();
        System.out.printf(Locale.ROOT,
                "%nMedian throughput - %s / %s, %d runs: %.2f ops/s%n",
                workload.label(),
                adapter,
                throughputs.length,
                median(throughputs));
    }

    static double median(double[] sortedValues) {
        if (sortedValues.length == 0) {
            throw new IllegalArgumentException("Median requires at least one value");
        }
        int middle = sortedValues.length / 2;
        return sortedValues.length % 2 == 1
                ? sortedValues[middle]
                : (sortedValues[middle - 1] + sortedValues[middle]) / 2.0;
    }

    private static void writeCsv(Path path, List<RunResult> results) throws IOException {
        boolean writeHeader = !Files.exists(path) || Files.size(path) == 0;
        try (BufferedWriter writer = Files.newBufferedWriter(
                path,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND)) {
            if (writeHeader) {
                writer.write(String.join(",", CSV_HEADER));
                writer.newLine();
            }
            for (RunResult result : results) {
                writer.write(String.join(",", result.csvFields()));
                writer.newLine();
            }
        }
    }

    private static long directoryBytes(Path directory) throws IOException {
        try (var files = Files.walk(directory)) {
            long total = 0;
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                total = Math.addExact(total, Files.size(file));
            }
            return total;
        }
    }

    enum Workload {
        WRITE_HEAVY("write-heavy", 95),
        MIXED("mixed", 50),
        READ_HEAVY("read-heavy", 5);

        private final String label;
        private final int writePercent;

        Workload(String label, int writePercent) {
            this.label = label;
            this.writePercent = writePercent;
        }

        String label() {
            return label;
        }

        int writePercent() {
            return writePercent;
        }
    }

    private record RunResult(
            Workload workload,
            String adapter,
            Config config,
            int run,
            String executionId,
            int actualOperations,
            long elapsedNanos,
            double throughput,
            double averageLatencyMicros,
            double p50LatencyMicros,
            double p99LatencyMicros,
            int latencySampleCount,
            long databaseBytes,
            long openNanos,
            long datasetNanos,
            long warmupNanos,
            long warmupFlushNanos,
            long finalFlushNanos,
            String durability,
            String databaseConfiguration) {

        private List<String> csvFields() {
            return List.of(
                    csv(workload.label()),
                    csv(adapter),
                    Integer.toString(config.operations()),
                    Integer.toString(actualOperations),
                    Integer.toString(config.datasetSize()),
                    Long.toString(config.seed()),
                    csv(executionId),
                    Integer.toString(run),
                    Integer.toString(workload.writePercent()),
                    Integer.toString(100 - workload.writePercent()),
                    Integer.toString(config.valueSize()),
                    Integer.toString(config.warmupOperations()),
                    Long.toString(elapsedNanos),
                    String.format(Locale.ROOT, "%.6f", throughput),
                    String.format(Locale.ROOT, "%.6f", averageLatencyMicros),
                    String.format(Locale.ROOT, "%.6f", p50LatencyMicros),
                    String.format(Locale.ROOT, "%.6f", p99LatencyMicros),
                    Integer.toString(latencySampleCount),
                    Integer.toString(LatencySampler.SAMPLE_CAPACITY),
                    Long.toString(databaseBytes),
                    Long.toString(openNanos),
                    Long.toString(datasetNanos),
                    Long.toString(warmupNanos),
                    Long.toString(warmupFlushNanos),
                    Long.toString(finalFlushNanos),
                    csv(durability),
                    csv(databaseConfiguration));
        }
    }

    private static String csv(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    record Config(
            Path databaseRoot,
            Path csv,
            int operations,
            int datasetSize,
            long seed,
            int runs,
            int warmupOperations,
            int valueSize,
            List<Workload> workloads,
            List<String> adapters,
            long memtableBytes,
            int sparseIndexInterval,
            double bloomFalsePositiveProbability) {

        static Config parse(String[] args) {
            Path databaseRoot = Path.of("./benchmark-data");
            Path csv = Path.of("./benchmark-results.csv");
            int operations = DEFAULT_OPERATION_COUNT;
            int datasetSize = DEFAULT_DATASET_SIZE;
            long seed = DEFAULT_SEED;
            int runs = DEFAULT_RUNS;
            int warmup = DEFAULT_WARMUP_COUNT;
            int valueSize = DEFAULT_VALUE_SIZE;
            String workloadSetting = "all";
            String backend = "lsm";
            long memtableBytes = 4L * 1024 * 1024;
            int sparseIndexInterval = 128;
            double bloomFalsePositiveProbability = 0.01;

            if (args.length == 0) {
                return new Config(databaseRoot, csv, operations, datasetSize, seed, runs,
                        warmup, valueSize, List.of(Workload.values()), List.of("lsm"), memtableBytes,
                        sparseIndexInterval, bloomFalsePositiveProbability);
            }
            for (int i = 0; i < args.length; i++) {
                String argument = args[i];
                if ("--help".equals(argument)) {
                    printUsage();
                    System.exit(0);
                }
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("Missing value for " + argument);
                }
                String value = args[++i];
                switch (argument) {
                    case "--database-root" -> databaseRoot = Path.of(value);
                    case "--csv" -> csv = Path.of(value);
                    case "--operations" -> operations = Integer.parseInt(value);
                    case "--dataset-size" -> datasetSize = Integer.parseInt(value);
                    case "--seed" -> seed = Long.parseLong(value);
                    case "--runs" -> runs = Integer.parseInt(value);
                    case "--warmup" -> warmup = Integer.parseInt(value);
                    case "--value-size" -> valueSize = Integer.parseInt(value);
                    case "--workload" -> workloadSetting = value;
                    case "--backend" -> backend = value;
                    case "--memtable-bytes" -> memtableBytes = Long.parseLong(value);
                    case "--sparse-index-interval" -> sparseIndexInterval = Integer.parseInt(value);
                    case "--bloom-fpp" -> bloomFalsePositiveProbability = Double.parseDouble(value);
                    default -> throw new IllegalArgumentException("Unknown argument: " + argument);
                }
            }
            if (operations <= 0 || datasetSize <= 0 || runs < 3 || warmup < 0
                    || valueSize <= 0 || memtableBytes <= 0 || sparseIndexInterval <= 0
                    || !(bloomFalsePositiveProbability > 0 && bloomFalsePositiveProbability < 1)) {
                throw new IllegalArgumentException("Invalid numeric configuration; runs must be at least 3");
            }
            List<String> adapters = switch (backend) {
                case "lsm" -> List.of("lsm");
                case "rocksdb" -> List.of("rocksdb");
                case "both" -> List.of("lsm", "rocksdb");
                default -> throw new IllegalArgumentException("--backend must be lsm, rocksdb, or both");
            };
            List<Workload> workloads = switch (workloadSetting) {
                case "all" -> List.of(Workload.values());
                case "write-heavy" -> List.of(Workload.WRITE_HEAVY);
                case "mixed" -> List.of(Workload.MIXED);
                case "read-heavy" -> List.of(Workload.READ_HEAVY);
                default -> throw new IllegalArgumentException(
                        "--workload must be all, write-heavy, mixed, or read-heavy");
            };
            return new Config(databaseRoot, csv, operations, datasetSize, seed, runs,
                    warmup, valueSize, workloads, adapters, memtableBytes, sparseIndexInterval,
                    bloomFalsePositiveProbability);
        }

        private static void printUsage() {
            System.out.println("DatabaseBenchmark [--operations N] [--dataset-size N] [--seed N] "
                    + "[--runs N (minimum 3)] [--warmup N] [--value-size N] "
                    + "[--workload all|write-heavy|mixed|read-heavy] [--backend lsm|rocksdb|both] "
                    + "[--database-root PATH] [--csv PATH] "
                    + "[--memtable-bytes N] [--sparse-index-interval N] [--bloom-fpp P]");
        }
    }

    private record LsmAdapter(DB database, Config config) implements DatabaseBenchmarkAdapter {
        @Override
        public void put(String key, String value) throws IOException {
            database.put(key, value);
        }

        @Override
        public void get(String key) throws IOException {
            database.get(key);
        }

        @Override
        public void flush() throws IOException {
            database.flush();
        }

        @Override
        public String durabilityDescription() {
            return "WAL force for each successful PUT/DELETE; explicit final flush";
        }

        @Override
        public String configurationDescription() {
            return "memtableBytes=" + config.memtableBytes()
                    + "; sparseIndexInterval=" + config.sparseIndexInterval()
                    + "; bloomFpp=" + config.bloomFalsePositiveProbability();
        }

        @Override
        public void close() throws IOException {
            database.close();
        }
    }
}
