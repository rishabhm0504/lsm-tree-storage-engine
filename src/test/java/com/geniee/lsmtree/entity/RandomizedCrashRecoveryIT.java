package com.geniee.lsmtree.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RandomizedCrashRecoveryIT {
    private static final String EVIDENCE_DIRECTORY = "target/crash-test-evidence";

    @Test
    void acknowledgedOperationsSurviveParentTerminatedChildProcesses() throws Exception {
        int trials = Integer.getInteger("crash.trials", 3);
        long baseSeed = Long.getLong("crash.seed", 42L);
        long runtimeMillis = Long.getLong("crash.runtimeMillis", 2_000L);
        assertTrue(trials >= 2, "Crash suite requires at least two trials");
        assertTrue(runtimeMillis >= 200, "Crash runtime must be at least 200 ms");

        Path evidenceRoot = Path.of(EVIDENCE_DIRECTORY).toAbsolutePath();
        Files.createDirectories(evidenceRoot);
        Path runDirectory = evidenceRoot.resolve("run-" + java.util.UUID.randomUUID());
        Files.createDirectory(runDirectory);
        Path resultsFile = runDirectory.resolve("results.csv");
        try (BufferedWriter results = Files.newBufferedWriter(
                resultsFile,
                StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND)) {
            results.write("seed,trial,acknowledged_operations,termination_delay_ms,elapsed_before_kill_ms,"
                    + "child_exit_code,recovery_result,operation_counts,last_begin_without_ack,diagnostic_directory");
            results.newLine();
            results.flush();
            for (int trial = 1; trial <= trials; trial++) {
                long seed = baseSeed + trial - 1;
                Path trialDirectory = runDirectory.resolve("trial-" + trial + "-seed-" + seed);
                Files.createDirectories(trialDirectory);
                TrialResult result = runTrial(trialDirectory, seed, trial, runtimeMillis);
                results.write(String.join(",",
                        Long.toString(seed),
                        Integer.toString(trial),
                        Long.toString(result.acknowledgments().count()),
                        Long.toString(result.terminationDelayMillis()),
                        Long.toString(result.elapsedBeforeKillMillis()),
                        Integer.toString(result.exitCode()),
                        csv(result.recoveryResult()),
                        csv(result.acknowledgments().operationCounts().toString()),
                        csv(String.valueOf(result.acknowledgments().pendingOperation())),
                        csv(trialPassed(result)
                                ? "cleaned after successful recovery"
                                : trialDirectory.toString())));
                results.newLine();
                results.flush();

                assertTrue(result.acknowledgments().count() > 0,
                        "No operation acknowledgments received for trial " + trial);
                for (String operation : Set.of("PUT", "GET", "UPDATE", "DELETE", "FLUSH", "COMPACT")) {
                    assertTrue(result.acknowledgments().operationCounts().getOrDefault(operation, 0L) > 0,
                            "Trial " + trial + " did not acknowledge a " + operation
                                    + "; see " + trialDirectory);
                }
                assertFalse(result.processWasAlreadyExited(),
                        "Child exited before parent termination in trial " + trial
                                + "; see " + trialDirectory);
                assertNotEquals(0, result.exitCode(),
                        "Parent termination should stop the child with a nonzero exit; see "
                                + trialDirectory);
                assertTrue(result.recoveryResult().startsWith("PASS"),
                        "Recovery failed in trial " + trial + "; see " + trialDirectory);
                deleteRecursively(trialDirectory);
            }
        }
    }

    private static TrialResult runTrial(
            Path trialDirectory, long seed, int trial, long runtimeMillis) throws Exception {
        Path databaseDirectory = Files.createDirectory(trialDirectory.resolve("database"));
        Path stderrLog = trialDirectory.resolve("child-stderr.log");
        String javaName = System.getProperty("os.name").toLowerCase().contains("win")
                ? "java.exe"
                : "java";
        String javaExecutable = Path.of(System.getProperty("java.home"), "bin", javaName).toString();
        String classpath = Path.of(RandomizedCrashProcessWorker.class.getProtectionDomain()
                        .getCodeSource().getLocation().toURI())
                + System.getProperty("path.separator")
                + Path.of(DB.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Process process = new ProcessBuilder(
                        javaExecutable,
                        "-cp",
                        classpath,
                        RandomizedCrashProcessWorker.class.getName(),
                        databaseDirectory.toString(),
                        Long.toString(seed))
                .redirectError(stderrLog.toFile())
                .start();

        ExecutorService readerExecutor = Executors.newSingleThreadExecutor();
        Future<Acknowledgments> acknowledgmentsFuture = null;
        long launchStarted = System.nanoTime();
        long terminationDelayMillis = new Random(seed ^ (trial * 0x9e3779b9L))
                .nextLong(runtimeMillis / 2, runtimeMillis + 1);
        boolean exitedBeforeKill;
        long elapsedBeforeKillMillis;
        int exitCode;
        try (BufferedReader output = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String ready = readLineWithTimeout(output, Duration.ofSeconds(30), readerExecutor);
            assertEquals("READY", ready, "Worker failed to become ready; see " + stderrLog);
            Path journal = trialDirectory.resolve("acknowledgments.log");
            Path operationStarts = trialDirectory.resolve("operation-starts.log");
            acknowledgmentsFuture = readerExecutor.submit(
                    acknowledgmentReader(output, journal, operationStarts));
            Thread.sleep(terminationDelayMillis);
            elapsedBeforeKillMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - launchStarted);
            exitedBeforeKill = !process.isAlive();
            if (!exitedBeforeKill) {
                process.destroyForcibly();
            }
            assertTrue(process.waitFor(30, TimeUnit.SECONDS),
                    "Child did not terminate after parent kill; see " + stderrLog);
            exitCode = process.exitValue();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(30, TimeUnit.SECONDS);
            }
            readerExecutor.shutdown();
            if (!readerExecutor.awaitTermination(30, TimeUnit.SECONDS)) {
                readerExecutor.shutdownNow();
            }
        }

        Acknowledgments acknowledgments;
        try {
            acknowledgments = acknowledgmentsFuture.get(30, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw new IOException("Could not read child acknowledgment protocol; see "
                    + trialDirectory, e.getCause());
        }
        String recoveryResult;
        try {
            verifyRecovery(databaseDirectory, acknowledgments, seed, trial);
            recoveryResult = "PASS: acknowledged final key state verified (possible in-flight outcome allowed); "
                    + "post-recovery PUT/GET/DELETE/FLUSH succeeded";
        } catch (Exception | AssertionError e) {
            Files.writeString(
                    trialDirectory.resolve("recovery-failure.txt"),
                    e.toString() + System.lineSeparator(),
                    StandardCharsets.UTF_8);
            recoveryResult = "FAIL: " + e;
        }
        Files.writeString(
                trialDirectory.resolve("trial-summary.txt"),
                "seed=" + seed + System.lineSeparator()
                        + "trial=" + trial + System.lineSeparator()
                        + "acknowledgedOperations=" + acknowledgments.count() + System.lineSeparator()
                        + "operationCounts=" + acknowledgments.operationCounts() + System.lineSeparator()
                        + "lastBeginWithoutAck=" + acknowledgments.pendingOperation() + System.lineSeparator()
                        + "terminationDelayMillis=" + terminationDelayMillis + System.lineSeparator()
                        + "elapsedBeforeKillMillis=" + elapsedBeforeKillMillis + System.lineSeparator()
                        + "childExitCode=" + exitCode + System.lineSeparator()
                        + "processWasAlreadyExited=" + exitedBeforeKill + System.lineSeparator()
                        + "recoveryResult=" + recoveryResult + System.lineSeparator(),
                StandardCharsets.UTF_8);
        return new TrialResult(
                acknowledgments,
                terminationDelayMillis,
                elapsedBeforeKillMillis,
                exitCode,
                exitedBeforeKill,
                recoveryResult);
    }

    private static String readLineWithTimeout(
            BufferedReader reader, Duration timeout, ExecutorService executor) throws Exception {
        Future<String> ready = executor.submit(reader::readLine);
        try {
            return ready.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            ready.cancel(true);
            throw e;
        }
    }

    private static Callable<Acknowledgments> acknowledgmentReader(
            BufferedReader output, Path journal, Path operationStarts) {
        return () -> {
            Map<String, String> finalValues = new HashMap<>();
            Set<String> touchedKeys = new HashSet<>();
            Map<String, Long> operationCounts = new TreeMap<>();
            long expectedSequence = 1;
            long acknowledgmentCount = 0;
            PendingOperation pendingOperation = null;
            try (BufferedWriter acknowledgments = Files.newBufferedWriter(
                            journal, StandardCharsets.UTF_8);
                    BufferedWriter starts = Files.newBufferedWriter(
                            operationStarts, StandardCharsets.UTF_8)) {
                String line;
                while ((line = output.readLine()) != null) {
                    String[] fields = line.split("\t", -1);
                    if (fields.length != 5) {
                        throw new IOException("Malformed child protocol line: " + line);
                    }
                    long sequence = Long.parseLong(fields[1]);
                    String messageType = fields[0];
                    String operation = fields[2];
                    String key = decode(fields[3]);
                    String value = decode(fields[4]);
                    if ("BEGIN".equals(messageType)) {
                        if (sequence != expectedSequence || pendingOperation != null) {
                            throw new IOException("Malformed or overlapping operation start: " + line);
                        }
                        pendingOperation = new PendingOperation(sequence, operation, key, value);
                        starts.write(line);
                        starts.newLine();
                        starts.flush();
                        continue;
                    }
                    if (!"ACK".equals(messageType)
                            || sequence != expectedSequence
                            || pendingOperation == null
                            || !pendingOperation.matches(sequence, operation, key, value)) {
                        throw new IOException("Malformed or unpaired child acknowledgment: " + line);
                    }
                    operationCounts.merge(operation, 1L, Long::sum);
                    if ("PUT".equals(operation) || "UPDATE".equals(operation)) {
                        finalValues.put(key, value);
                        touchedKeys.add(key);
                    } else if ("DELETE".equals(operation)) {
                        finalValues.remove(key);
                        touchedKeys.add(key);
                    } else if (!Set.of("GET", "FLUSH", "COMPACT").contains(operation)) {
                        throw new IOException("Unknown acknowledged operation: " + operation);
                    }
                    acknowledgments.write(line);
                    acknowledgments.newLine();
                    acknowledgments.flush();
                    acknowledgmentCount++;
                    expectedSequence++;
                    pendingOperation = null;
                }
            }
            return new Acknowledgments(
                    finalValues, touchedKeys, operationCounts, pendingOperation, acknowledgmentCount);
        };
    }

    private static String decode(String encoded) {
        return "-".equals(encoded)
                ? null
                : new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
    }

    private static void verifyRecovery(
            Path databaseDirectory, Acknowledgments acknowledgments, long seed, int trial)
            throws IOException {
        try (DB recovered = DB.open(databaseDirectory.toString())) {
            Set<String> keysToVerify = new HashSet<>(acknowledgments.touchedKeys());
            PendingOperation pending = acknowledgments.pendingOperation();
            if (pending != null && pending.key() != null) {
                keysToVerify.add(pending.key());
            }
            for (String key : keysToVerify) {
                String expected = acknowledgments.finalValues().get(key);
                String actual = recovered.get(key).orElse(null);
                boolean matchesAcknowledgedState = java.util.Objects.equals(expected, actual);
                boolean matchesInFlightOutcome = pending != null
                        && key.equals(pending.key())
                        && pending.allowsRecoveredValue(actual);
                assertTrue(matchesAcknowledgedState || matchesInFlightOutcome,
                        "Recovered value is neither the acknowledged state nor the possible in-flight "
                                + "operation outcome for key " + key);
            }
            String probe = "recovery-probe-" + seed + "-" + trial;
            recovered.put(probe, "recovered-and-usable");
            assertEquals("recovered-and-usable", recovered.get(probe).orElseThrow());
            recovered.delete(probe);
            assertTrue(recovered.get(probe).isEmpty());
            recovered.flush();
        }
    }

    private static String csv(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    private static boolean trialPassed(TrialResult result) {
        return result.acknowledgments().count() > 0
                && !result.processWasAlreadyExited()
                && result.exitCode() != 0
                && result.recoveryResult().startsWith("PASS")
                && Set.of("PUT", "GET", "UPDATE", "DELETE", "FLUSH", "COMPACT").stream()
                        .allMatch(operation ->
                                result.acknowledgments().operationCounts().getOrDefault(operation, 0L) > 0);
    }

    private static void deleteRecursively(Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }

    private record Acknowledgments(
            Map<String, String> finalValues,
            Set<String> touchedKeys,
            Map<String, Long> operationCounts,
            PendingOperation pendingOperation,
            long count) {
    }

    private record PendingOperation(long sequence, String type, String key, String value) {
        private boolean matches(long acknowledgedSequence, String acknowledgedType,
                String acknowledgedKey, String acknowledgedValue) {
            return sequence == acknowledgedSequence
                    && type.equals(acknowledgedType)
                    && java.util.Objects.equals(key, acknowledgedKey)
                    && java.util.Objects.equals(value, acknowledgedValue);
        }

        private boolean allowsRecoveredValue(String recoveredValue) {
            if ("PUT".equals(type) || "UPDATE".equals(type)) {
                return java.util.Objects.equals(value, recoveredValue);
            }
            return "DELETE".equals(type) && recoveredValue == null;
        }
    }

    private record TrialResult(
            Acknowledgments acknowledgments,
            long terminationDelayMillis,
            long elapsedBeforeKillMillis,
            int exitCode,
            boolean processWasAlreadyExited,
            String recoveryResult) {
    }
}
