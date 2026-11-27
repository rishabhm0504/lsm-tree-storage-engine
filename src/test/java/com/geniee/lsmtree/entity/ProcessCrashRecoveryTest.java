package com.geniee.lsmtree.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProcessCrashRecoveryTest {
    private static final int CRASH_EXIT_CODE = 73;

    @TempDir
    Path tempDir;

    @Test
    void recoversForcedWalWritesAndTombstonesAfterAbruptProcessExit() throws Exception {
        Path databaseDirectory = tempDir.resolve("wal-crash");
        runCrashWorker(databaseDirectory, "wal");

        try (DB db = DB.open(databaseDirectory.toString())) {
            assertEquals("value", db.get("recovered").orElseThrow());
            assertTrue(db.get("deleted").isEmpty());
        }
    }

    @Test
    void recoversImmediatelyAfterFlushWithoutNormalClose() throws Exception {
        Path databaseDirectory = tempDir.resolve("flush-crash");
        runCrashWorker(databaseDirectory, "flush");

        try (DB db = DB.open(databaseDirectory.toString())) {
            assertEquals("value", db.get("flushed").orElseThrow());
        }
    }

    @Test
    void recoversImmediatelyAfterCompactionWithoutResurrectingDeletedKeys() throws Exception {
        Path databaseDirectory = tempDir.resolve("compaction-crash");
        runCrashWorker(databaseDirectory, "compaction");

        try (DB db = DB.open(databaseDirectory.toString())) {
            assertTrue(db.get("deleted").isEmpty());
            assertEquals("new", db.get("retained").orElseThrow());
        }
    }

    private static void runCrashWorker(Path databaseDirectory, String scenario) throws Exception {
        String javaName = System.getProperty("os.name").toLowerCase().contains("win")
                ? "java.exe"
                : "java";
        String javaExecutable = Path.of(System.getProperty("java.home"), "bin", javaName).toString();
        String classpath = Path.of(CrashProcessWorker.class.getProtectionDomain()
                        .getCodeSource().getLocation().toURI())
                + System.getProperty("path.separator")
                + Path.of(DB.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Process process = new ProcessBuilder(
                        javaExecutable,
                        "-cp",
                        classpath,
                        CrashProcessWorker.class.getName(),
                        databaseDirectory.toString(),
                        scenario)
                .redirectErrorStream(true)
                .start();

        if (!process.waitFor(Duration.ofSeconds(30).toMillis(), TimeUnit.MILLISECONDS)) {
            process.destroyForcibly();
            throw new IOException("Crash worker timed out for scenario " + scenario);
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(CRASH_EXIT_CODE, process.exitValue(), output);
    }
}
