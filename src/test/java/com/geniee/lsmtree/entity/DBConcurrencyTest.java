package com.geniee.lsmtree.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DBConcurrencyTest {
    @TempDir
    Path tempDir;

    @Test
    void concurrentWritersKeepDistinctKeysAcrossFlushesAndReopen() throws Exception {
        Path databaseDirectory = tempDir.resolve("concurrent-distinct");
        try (DB db = DB.open(databaseDirectory.toString(), 512)) {
            ExecutorService executor = Executors.newFixedThreadPool(8);
            try {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> writers = new ArrayList<>();
                for (int thread = 0; thread < 8; thread++) {
                    int threadId = thread;
                    writers.add(executor.submit(() -> {
                        start.await();
                        for (int write = 0; write < 20; write++) {
                            db.put("key-" + threadId, "value-" + write);
                        }
                        return null;
                    }));
                }
                start.countDown();
                awaitAll(writers);

                for (int thread = 0; thread < 8; thread++) {
                    assertEquals("value-19", db.get("key-" + thread).orElseThrow());
                }
            } finally {
                stopExecutor(executor);
            }
        }

        try (DB reopened = DB.open(databaseDirectory.toString())) {
            for (int thread = 0; thread < 8; thread++) {
                assertEquals("value-19", reopened.get("key-" + thread).orElseThrow());
            }
        }
    }

    @Test
    void concurrentSameKeyUpdatesAndDeletesFollowWalSequenceOrder() throws Exception {
        Path databaseDirectory = tempDir.resolve("concurrent-same-key");
        try (DB db = DB.open(databaseDirectory.toString(), 100_000)) {
            ExecutorService executor = Executors.newFixedThreadPool(6);
            try {
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> writers = new ArrayList<>();
                for (int thread = 0; thread < 6; thread++) {
                    int threadId = thread;
                    writers.add(executor.submit(() -> {
                        start.await();
                        for (int write = 0; write < 30; write++) {
                            if ((threadId + write) % 4 == 0) {
                                db.delete("shared");
                            } else {
                                db.put("shared", threadId + ":" + write);
                            }
                        }
                        return null;
                    }));
                }
                Future<?> reader = executor.submit(() -> {
                    start.await();
                    for (int read = 0; read < 100; read++) {
                        Optional<String> value = db.get("shared");
                        assertTrue(value.isEmpty() || value.orElseThrow().matches("\\d+:\\d+"));
                    }
                    return null;
                });

                start.countDown();
                awaitAll(writers);
                reader.get(30, TimeUnit.SECONDS);
            } finally {
                stopExecutor(executor);
            }
        }

        WriteAheadLog.Entry lastSharedOperation;
        try (WriteAheadLog wal = WriteAheadLog.open(
                databaseDirectory.resolve(WriteAheadLog.FILE_NAME))) {
            lastSharedOperation = wal.replay().stream()
                    .filter(entry -> entry.key().equals("shared"))
                    .reduce((first, second) -> second)
                    .orElseThrow();
        }

        try (DB reopened = DB.open(databaseDirectory.toString())) {
            if (lastSharedOperation.operation() == WriteAheadLog.Operation.DELETE) {
                assertTrue(reopened.get("shared").isEmpty());
            } else {
                assertEquals(lastSharedOperation.value(), reopened.get("shared").orElseThrow());
            }
        }
    }

    @Test
    void concurrentCompactionReadsAndWritesRemainConsistent() throws Exception {
        Path databaseDirectory = tempDir.resolve("concurrent-compaction");
        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("stable", "old");
            db.put("deleted", "old");
            db.delete("deleted");
            db.put("stable", "current");

            ExecutorService executor = Executors.newFixedThreadPool(3);
            try {
                CountDownLatch start = new CountDownLatch(1);
                Future<?> compaction = executor.submit(() -> {
                    start.await();
                    db.compact();
                    return null;
                });
                Future<?> writer = executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < 12; i++) {
                        db.put("post-" + i, "value-" + i);
                    }
                    return null;
                });
                Future<?> reader = executor.submit(() -> {
                    start.await();
                    for (int i = 0; i < 40; i++) {
                        Optional<String> stable = db.get("stable");
                        assertTrue(stable.isEmpty()
                                || stable.orElseThrow().equals("old")
                                || stable.orElseThrow().equals("current"));
                    }
                    return null;
                });

                start.countDown();
                compaction.get(30, TimeUnit.SECONDS);
                writer.get(30, TimeUnit.SECONDS);
                reader.get(30, TimeUnit.SECONDS);
            } finally {
                stopExecutor(executor);
            }

            assertEquals("current", db.get("stable").orElseThrow());
            assertTrue(db.get("deleted").isEmpty());
            for (int i = 0; i < 12; i++) {
                assertEquals("value-" + i, db.get("post-" + i).orElseThrow());
            }
        }

        try (DB reopened = DB.open(databaseDirectory.toString())) {
            assertEquals("current", reopened.get("stable").orElseThrow());
            assertTrue(reopened.get("deleted").isEmpty());
            for (int i = 0; i < 12; i++) {
                assertEquals("value-" + i, reopened.get("post-" + i).orElseThrow());
            }
        }
    }

    @Test
    void closingDuringWritesWaitsForAcknowledgedOperationsAndReleasesOwnership() throws Exception {
        Path databaseDirectory = tempDir.resolve("close-race");
        DB db = DB.open(databaseDirectory.toString());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        AtomicInteger acknowledgedWrites = new AtomicInteger();
        CountDownLatch firstWrite = new CountDownLatch(1);
        Future<?> writer = executor.submit(() -> {
            for (int i = 0; i < 500; i++) {
                try {
                    db.put("key-" + i, "value-" + i);
                    acknowledgedWrites.incrementAndGet();
                    firstWrite.countDown();
                } catch (IOException closed) {
                    break;
                }
            }
            return null;
        });

        try {
            assertTrue(firstWrite.await(30, TimeUnit.SECONDS));
            db.close();
            writer.get(30, TimeUnit.SECONDS);
        } finally {
            stopExecutor(executor);
            db.close();
        }

        int acknowledgedCount = acknowledgedWrites.get();
        try (DB reopened = DB.open(databaseDirectory.toString())) {
            for (int i = 0; i < acknowledgedCount; i++) {
                assertEquals("value-" + i, reopened.get("key-" + i).orElseThrow());
            }
        }
    }

    private static void awaitAll(List<Future<?>> futures) throws Exception {
        for (Future<?> future : futures) {
            future.get(30, TimeUnit.SECONDS);
        }
    }

    private static void stopExecutor(ExecutorService executor) throws InterruptedException {
        executor.shutdownNow();
        assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));
    }
}
