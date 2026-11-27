package com.geniee.lsmtree.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DBTest {
    @TempDir
    Path tempDir;

    @Test
    void openCreatesDirectoryWhenItDoesNotExist() throws IOException {
        Path databaseDirectory = tempDir.resolve("new-database");

        try (DB db = DB.open(databaseDirectory.toString())) {
            assertTrue(Files.isDirectory(databaseDirectory));
        }
    }

    @Test
    void openReusesExistingDirectory() throws IOException {
        Path databaseDirectory = Files.createDirectory(tempDir.resolve("existing-database"));

        try (DB db = DB.open(databaseDirectory.toString())) {
            assertTrue(Files.isDirectory(databaseDirectory));
        }
    }

    @Test
    void openEnforcesExclusiveDirectoryOwnershipAndReleasesItOnClose() throws IOException {
        Path databaseDirectory = tempDir.resolve("shared-database");
        DB first = DB.open(databaseDirectory.toString());

        assertThrows(IOException.class, () -> DB.open(databaseDirectory.toString()));
        first.close();

        try (DB second = DB.open(databaseDirectory.toString())) {
            assertTrue(Files.isDirectory(databaseDirectory));
        }
    }

    @Test
    void openRejectsNullOrBlankPaths() {
        assertThrows(IllegalArgumentException.class, () -> DB.open(null));
        assertThrows(IllegalArgumentException.class, () -> DB.open(" "));
    }

    @Test
    void openFailsWhenPathIsAnExistingFile() throws IOException {
        Path databaseFile = Files.createFile(tempDir.resolve("not-a-directory"));

        assertThrows(IOException.class, () -> DB.open(databaseFile.toString()));
    }

    @Test
    void openInitializesWalAndCloseReleasesIt() throws IOException {
        Path databaseDirectory = tempDir.resolve("database-with-wal");
        Path walPath = databaseDirectory.resolve(WriteAheadLog.FILE_NAME);
        DB db = DB.open(databaseDirectory.toString());

        assertTrue(Files.isRegularFile(walPath));
        db.close();

        Files.move(walPath, tempDir.resolve("closed-database-wal.log"));
    }

    @Test
    void openReplaysWalOperationsIntoMemtable() throws IOException {
        Path databaseDirectory = Files.createDirectory(tempDir.resolve("database-with-recovery"));
        Path walPath = databaseDirectory.resolve(WriteAheadLog.FILE_NAME);
        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            wal.appendPut("keep", "value");
            wal.appendPut("remove", "older-value");
            wal.appendDelete("remove");
        }

        try (DB db = DB.open(databaseDirectory.toString(), 1024)) {
            assertEquals("value", db.memtable().get("keep").orElseThrow());
            assertTrue(db.memtable().get("remove").isEmpty());
            assertEquals(
                    Memtable.EntryType.TOMBSTONE,
                    db.memtable().getEntry("remove").orElseThrow().type());
        }
    }

    @Test
    void flushesMemtableAtThresholdAndReadsFromSSTable() throws IOException {
        Path databaseDirectory = tempDir.resolve("threshold-flush");

        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("key", "value");

            assertEquals(0, db.memtable().entryCount());
            assertEquals("value", db.get("key").orElseThrow());
            assertTrue(Files.exists(databaseDirectory.resolve(SSTable.fileName(1))));
        }
    }

    @Test
    void readsFlushedDataAfterDatabaseReopens() throws IOException {
        Path databaseDirectory = tempDir.resolve("reopen-with-sstable");

        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("name", "Rishabh");
        }

        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            assertEquals("Rishabh", db.get("name").orElseThrow());
            assertEquals(0, db.memtable().entryCount());
        }
    }

    @Test
    void newerSSTableValueTakesPrecedenceOverOlderValue() throws IOException {
        Path databaseDirectory = tempDir.resolve("newest-sstable-wins");

        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("key", "older");
            db.put("key", "newer");
            assertEquals("newer", db.get("key").orElseThrow());
        }

        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            assertEquals("newer", db.get("key").orElseThrow());
        }
    }

    @Test
    void memtableValueTakesPrecedenceOverExistingSSTable() throws IOException {
        Path databaseDirectory = tempDir.resolve("memtable-over-sstable");
        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("key", "older");
        }

        try (DB db = DB.open(databaseDirectory.toString(), 1024)) {
            db.put("key", "newer");
            assertEquals("newer", db.get("key").orElseThrow());
        }
    }

    @Test
    void searchesOlderSSTablesWhenNewestTableDoesNotContainKey() throws IOException {
        Path databaseDirectory = tempDir.resolve("older-table-fallback");

        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("first", "one");
            db.put("second", "two");
            assertEquals("one", db.get("first").orElseThrow());
        }
    }

    @Test
    void flushedTombstoneHidesValueInOlderSSTable() throws IOException {
        Path databaseDirectory = tempDir.resolve("tombstone-over-sstable");

        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("key", "old");
            db.delete("key");
            assertTrue(db.get("key").isEmpty());
        }

        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            assertTrue(db.get("key").isEmpty());
        }
    }

    @Test
    void failedFlushKeepsMemtableContents() throws IOException {
        Path databaseDirectory = tempDir.resolve("failed-flush");
        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            Files.createFile(databaseDirectory.resolve(SSTable.fileName(1)));

            assertThrows(IOException.class, () -> db.put("key", "value"));
            assertEquals("value", db.memtable().get("key").orElseThrow());
            assertEquals("value", db.get("key").orElseThrow());
        }
    }

    @Test
    void compactsMultipleSSTablesAndKeepsNewestSortedRecordsAndMetadata() throws IOException {
        Path databaseDirectory = tempDir.resolve("compaction-merge");
        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("z", "last");
            db.put("a", "old");
            db.put("a", "new");
            assertEquals("new", db.get("a").orElseThrow());

            db.compact();

            assertEquals("new", db.get("a").orElseThrow());
            assertEquals("last", db.get("z").orElseThrow());
            assertFalse(Files.exists(databaseDirectory.resolve(SSTable.fileName(1))));
            assertFalse(Files.exists(databaseDirectory.resolve(SSTable.fileName(2))));
            assertFalse(Files.exists(databaseDirectory.resolve(SSTable.fileName(3))));
            Path compactedPath = databaseDirectory.resolve(SSTable.fileName(4));
            assertTrue(Files.exists(compactedPath));
            try (SSTable compacted = SSTable.open(compactedPath)) {
                assertEquals(List.of("a", "z"),
                        compacted.entries().stream().map(SSTable.Record::key).toList());
                assertEquals(3, compacted.get("a").orElseThrow().sequenceNumber());
                assertTrue(compacted.hasSparseIndex());
                assertTrue(compacted.hasBloomFilter());
            }
        }

        try (DB reopened = DB.open(databaseDirectory.toString(), 1)) {
            assertEquals("new", reopened.get("a").orElseThrow());
            assertEquals("last", reopened.get("z").orElseThrow());
        }
    }

    @Test
    void partialCompactionRetainsTombstonesToHideUnselectedOlderTables() throws IOException {
        Path databaseDirectory = tempDir.resolve("partial-compaction-tombstone");
        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("key", "old");
            db.put("key", "newer");
            db.delete("key");
            db.put("other", "value");

            db.compactSSTables(List.of(2L, 3L));

            assertTrue(db.get("key").isEmpty());
            Path compactedPath = databaseDirectory.resolve(SSTable.fileName(5));
            try (SSTable compacted = SSTable.open(compactedPath)) {
                assertEquals(
                        Memtable.EntryType.TOMBSTONE,
                        compacted.get("key").orElseThrow().type());
            }
            assertTrue(Files.exists(databaseDirectory.resolve(SSTable.fileName(1))));
            assertTrue(Files.exists(databaseDirectory.resolve(SSTable.fileName(4))));
        }

        try (DB reopened = DB.open(databaseDirectory.toString(), 1)) {
            assertTrue(reopened.get("key").isEmpty());
            assertEquals("value", reopened.get("other").orElseThrow());
        }
    }

    @Test
    void fullCompactionRemovesTombstonesOnlyAfterSafeReplacementIsInstalled() throws IOException {
        Path databaseDirectory = tempDir.resolve("full-compaction-tombstone-cleanup");
        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("key", "old");
            db.delete("key");
            assertTrue(db.get("key").isEmpty());

            db.compact();

            assertTrue(db.get("key").isEmpty());
            assertFalse(Files.exists(databaseDirectory.resolve(SSTable.fileName(1))));
            assertFalse(Files.exists(databaseDirectory.resolve(SSTable.fileName(2))));
            assertFalse(Files.exists(databaseDirectory.resolve(SSTable.fileName(3))));
            Path tombstoneFreePath = databaseDirectory.resolve(SSTable.fileName(4));
            assertTrue(Files.exists(tombstoneFreePath));
            try (SSTable compacted = SSTable.open(tombstoneFreePath)) {
                assertEquals(0, compacted.recordCount());
            }
        }

        try (DB reopened = DB.open(databaseDirectory.toString(), 1)) {
            assertTrue(reopened.get("key").isEmpty());
        }
    }

    @Test
    void failedTombstoneCleanupLeavesOriginalTablesReadable() throws IOException {
        Path databaseDirectory = tempDir.resolve("failed-compaction");
        Path collisionPath;
        try (DB db = DB.open(databaseDirectory.toString(), 1)) {
            db.put("key", "old");
            db.delete("key");
            collisionPath = databaseDirectory.resolve(SSTable.fileName(4));
            Files.createFile(collisionPath);

            assertThrows(IOException.class, db::compact);
            assertTrue(db.get("key").isEmpty());
            assertTrue(Files.exists(databaseDirectory.resolve(SSTable.fileName(1))));
            assertTrue(Files.exists(databaseDirectory.resolve(SSTable.fileName(2))));
            assertTrue(Files.exists(databaseDirectory.resolve(SSTable.fileName(3))));
        }
        Files.delete(collisionPath);

        try (DB reopened = DB.open(databaseDirectory.toString(), 1)) {
            assertTrue(reopened.get("key").isEmpty());
        }
    }

    @Test
    void openRemovesInterruptedSSTableArtifactsButKeepsCompletedTables() throws IOException {
        Path databaseDirectory = Files.createDirectory(tempDir.resolve("interrupted-sstable"));
        Path incompleteTable = databaseDirectory.resolve(SSTable.fileName(1));
        Files.write(incompleteTable, new byte[] {0x53, 0x53, 0x54});
        Files.createFile(incompleteTable.resolveSibling(incompleteTable.getFileName() + ".pending"));
        Path temporaryTable = databaseDirectory.resolve(SSTable.fileName(3) + "-partial.tmp");
        Files.write(temporaryTable, new byte[] {0x53});

        Path completedTable = databaseDirectory.resolve(SSTable.fileName(2));
        try (SSTable ignored = SSTable.create(
                databaseDirectory,
                2,
                1,
                new java.util.TreeMap<>(java.util.Map.of("kept", Memtable.Entry.value("value"))))) {
            Files.createFile(completedTable.resolveSibling(completedTable.getFileName() + ".pending"));
        }

        try (DB db = DB.open(databaseDirectory.toString())) {
            assertEquals("value", db.get("kept").orElseThrow());
            assertFalse(Files.exists(incompleteTable));
            assertFalse(Files.exists(temporaryTable));
            assertFalse(Files.exists(completedTable.resolveSibling(completedTable.getFileName() + ".pending")));
            assertTrue(Files.exists(completedTable));
        }
    }

    @Test
    void sequenceNumbersContinuePastSSTableCheckpointWhenWalIsEmpty() throws IOException {
        Path databaseDirectory = Files.createDirectory(tempDir.resolve("checkpoint-sequence"));
        try (SSTable ignored = SSTable.create(
                databaseDirectory,
                1,
                12,
                new TreeMap<>(Map.of("persisted", Memtable.Entry.value("value"))))) {
            // The SSTable is the only persisted source of the sequence checkpoint.
        }

        try (DB db = DB.open(databaseDirectory.toString(), 100_000)) {
            db.put("after-reopen", "value");
        }

        try (WriteAheadLog wal = WriteAheadLog.open(
                databaseDirectory.resolve(WriteAheadLog.FILE_NAME))) {
            assertEquals(13, wal.replay().get(0).sequenceNumber());
        }
    }

    @Test
    void openFailsExplicitlyWhenWalContainsACompleteCorruptRecord() throws IOException {
        Path databaseDirectory = Files.createDirectory(tempDir.resolve("corrupt-wal"));
        Path walPath = databaseDirectory.resolve(WriteAheadLog.FILE_NAME);
        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            wal.appendPut("key", "value");
        }
        byte[] bytes = Files.readAllBytes(walPath);
        bytes[bytes.length - 1] ^= 0x01;
        Files.write(walPath, bytes);

        assertThrows(IOException.class, () -> DB.open(databaseDirectory.toString()));
    }
}
