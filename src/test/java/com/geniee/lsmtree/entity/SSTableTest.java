package com.geniee.lsmtree.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SSTableTest {
    @TempDir
    Path tempDir;

    @Test
    void createsSortedRecordsAndReadsValuesAndTombstones() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = new TreeMap<>();
        entries.put("c", Memtable.Entry.value("third"));
        entries.put("a", Memtable.Entry.value("first"));
        entries.put("b", Memtable.Entry.tombstone());

        try (SSTable table = SSTable.create(tempDir, 1, 3, entries)) {
            assertEquals("first", table.get("a").orElseThrow().value());
            assertEquals(
                    Memtable.EntryType.TOMBSTONE,
                    table.get("b").orElseThrow().type());
            assertTrue(table.get("missing").isEmpty());
            assertEquals(
                    List.of("a", "b", "c"),
                    table.entries().stream().map(SSTable.Record::key).toList());
            assertEquals(SSTable.fileName(1), table.path().getFileName().toString());
        }
    }

    @Test
    void reopensAnExistingSSTable() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = new TreeMap<>();
        entries.put("key", Memtable.Entry.value("value"));
        Path tablePath;
        try (SSTable table = SSTable.create(tempDir, 2, 4, entries)) {
            tablePath = table.path();
        }

        try (SSTable table = SSTable.open(tablePath)) {
            assertEquals(2, table.id());
            assertEquals(4, table.checkpointSequenceNumber());
            assertEquals("value", table.get("key").orElseThrow().value());
        }
    }

    @Test
    void rejectsIncompleteSSTableFiles() throws IOException {
        Path tablePath = tempDir.resolve(SSTable.fileName(1));
        Files.write(tablePath, new byte[] {0x53, 0x53, 0x54});

        assertThrows(IOException.class, () -> SSTable.open(tablePath));
    }

    @Test
    void rejectsTruncatedRecordInSSTable() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = new TreeMap<>();
        entries.put("key", Memtable.Entry.value("value"));
        Path tablePath;
        try (SSTable table = SSTable.create(tempDir, 4, 1, entries)) {
            tablePath = table.path();
        }
        try (FileChannel channel = FileChannel.open(tablePath, StandardOpenOption.WRITE)) {
            channel.truncate(Files.size(tablePath) - 1);
        }

        assertThrows(IOException.class, () -> SSTable.open(tablePath));
    }

    @Test
    void closedSSTableRejectsReads() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = new TreeMap<>();
        entries.put("key", Memtable.Entry.value("value"));
        SSTable table = SSTable.create(tempDir, 3, 0, entries);
        table.close();

        assertThrows(IOException.class, () -> table.get("key"));
    }

    @Test
    void createsSortedSparseIndexAtConfiguredIntervalWithRecordOffsets() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = entries(12);

        try (SSTable table = SSTable.create(tempDir, 5, 12, entries, 3, 0.01)) {
            assertEquals(3, table.sparseIndexInterval());
            assertEquals(
                    List.of("key-00", "key-03", "key-06", "key-09"),
                    table.sparseIndexEntries().stream().map(SparseIndex.Entry::key).toList());
            for (int i = 0; i < table.sparseIndexEntries().size(); i++) {
                assertEquals(
                        32L + i * 3L * 36L,
                        table.sparseIndexEntries().get(i).offset());
            }
        }
    }

    @Test
    void sparseIndexLooksUpIndexedBetweenAndBoundaryKeys() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = entries(12);
        Path tablePath;
        try (SSTable created = SSTable.create(tempDir, 6, 12, entries, 3, 0.01)) {
            tablePath = created.path();
        }
        Files.delete(SSTable.bloomPath(tablePath));

        try (SSTable table = SSTable.open(tablePath)) {
            assertEquals("value", table.get("key-06").orElseThrow().value());
            assertEquals(1, table.recordsScannedForLastLookup());
            assertEquals("value", table.get("key-04").orElseThrow().value());
            assertEquals(2, table.recordsScannedForLastLookup());
            assertTrue(table.get("aaa").isEmpty());
            assertEquals(1, table.recordsScannedForLastLookup());
            assertTrue(table.get("key-03x").isEmpty());
            assertEquals(2, table.recordsScannedForLastLookup());
            assertTrue(table.get("zzz").isEmpty());
            assertEquals(3, table.recordsScannedForLastLookup());
        }
    }

    @Test
    void sparseIndexAndBloomFilterRemainAvailableAfterReopening() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = entries(40);
        Path tablePath;
        try (SSTable created = SSTable.create(tempDir, 7, 40, entries, 4, 0.005)) {
            tablePath = created.path();
        }

        try (SSTable table = SSTable.open(tablePath)) {
            assertTrue(table.hasSparseIndex());
            assertTrue(table.hasBloomFilter());
            for (int i = 0; i < 40; i++) {
                assertTrue(table.get(key(i)).isPresent());
            }
        }
    }

    @Test
    void bloomFilterSkipsSSTableForDefinitelyAbsentKey() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = entries(32);
        try (SSTable table = SSTable.create(tempDir, 12, 32, entries)) {
            boolean skipped = false;
            for (int i = 0; i < 200 && !skipped; i++) {
                assertTrue(table.get("definitely-absent-" + i).isEmpty());
                skipped = table.recordsScannedForLastLookup() == 0;
            }
            assertTrue(skipped);
        }
    }

    @Test
    void corruptedBloomFilterFallsBackToSSTableSearch() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = entries(4);
        Path tablePath;
        try (SSTable created = SSTable.create(tempDir, 8, 4, entries)) {
            tablePath = created.path();
        }
        byte[] bytes = Files.readAllBytes(SSTable.bloomPath(tablePath));
        bytes[bytes.length - 1] ^= 0x01;
        Files.write(SSTable.bloomPath(tablePath), bytes);

        try (SSTable table = SSTable.open(tablePath)) {
            assertFalse(table.hasBloomFilter());
            assertEquals("value", table.get("key-02").orElseThrow().value());
        }
    }

    @Test
    void missingBloomFilterFallsBackToSSTableSearch() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = entries(4);
        Path tablePath;
        try (SSTable created = SSTable.create(tempDir, 13, 4, entries)) {
            tablePath = created.path();
        }
        Files.delete(SSTable.bloomPath(tablePath));

        try (SSTable table = SSTable.open(tablePath)) {
            assertFalse(table.hasBloomFilter());
            assertEquals("value", table.get("key-02").orElseThrow().value());
        }
    }

    @Test
    void missingSparseIndexFallsBackToFullScan() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = entries(20);
        Path tablePath;
        try (SSTable created = SSTable.create(tempDir, 9, 20, entries)) {
            tablePath = created.path();
        }
        Files.delete(SSTable.indexPath(tablePath));

        try (SSTable table = SSTable.open(tablePath)) {
            assertFalse(table.hasSparseIndex());
            assertEquals("value", table.get("key-19").orElseThrow().value());
        }
    }

    @Test
    void corruptedSparseIndexFallsBackToFullScan() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = entries(20);
        Path tablePath;
        try (SSTable created = SSTable.create(tempDir, 11, 20, entries)) {
            tablePath = created.path();
        }
        Path indexPath = SSTable.indexPath(tablePath);
        byte[] bytes = Files.readAllBytes(indexPath);
        bytes[bytes.length - 1] ^= 0x01;
        Files.write(indexPath, bytes);

        try (SSTable table = SSTable.open(tablePath)) {
            assertFalse(table.hasSparseIndex());
            assertEquals("value", table.get("key-19").orElseThrow().value());
        }
    }

    @Test
    void sparseIndexScansFewerRecordsThanFullFileScan() throws IOException {
        NavigableMap<String, Memtable.Entry> entries = entries(64);
        Path indexedPath;
        try (SSTable indexed = SSTable.create(tempDir, 10, 64, entries, 8, 0.01)) {
            indexedPath = indexed.path();
        }
        Path fullScanPath = tempDir.resolve("full-scan-copy.sst");
        Files.copy(indexedPath, fullScanPath);

        try (SSTable indexed = SSTable.open(indexedPath);
                SSTable fullScan = SSTable.open(fullScanPath)) {
            assertEquals("value", indexed.get("key-55").orElseThrow().value());
            long indexedScanCount = indexed.recordsScannedForLastLookup();
            assertEquals("value", fullScan.get("key-55").orElseThrow().value());
            long fullScanCount = fullScan.recordsScannedForLastLookup();

            assertEquals(8, indexedScanCount);
            assertEquals(56, fullScanCount);
            assertTrue(indexedScanCount < fullScanCount);
        }
    }

    private static NavigableMap<String, Memtable.Entry> entries(int count) {
        NavigableMap<String, Memtable.Entry> entries = new TreeMap<>();
        for (int i = 0; i < count; i++) {
            entries.put(key(i), Memtable.Entry.value("value"));
        }
        return entries;
    }

    private static String key(int index) {
        return String.format(java.util.Locale.ROOT, "key-%02d", index);
    }
}
