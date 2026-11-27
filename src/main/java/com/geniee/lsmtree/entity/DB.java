package com.geniee.lsmtree.entity;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;

/**
 * Single-owner database. A directory lock prevents another instance from
 * opening the same database. Synchronized operations are serialized; each
 * write is appended and forced to the WAL before successful return. A force
 * failure has an uncertain outcome because the operation is already applied
 * in memory.
 */
public class DB implements AutoCloseable {
    private static final String LOCK_FILE_NAME = "db.lock";

    private final Path directory;
    private final DirectoryLock directoryLock;
    private final WriteAheadLog wal;
    private final Memtable memtable;
    private final List<SSTable> sstables;
    private final int sparseIndexInterval;
    private final double bloomFalsePositiveProbability;
    private long checkpointSequenceNumber;
    private long lastSequenceNumber;
    private long nextSSTableId;
    private boolean closed;

    private DB(
            Path directory,
            DirectoryLock directoryLock,
            WriteAheadLog wal,
            Memtable memtable,
            List<SSTable> sstables,
            int sparseIndexInterval,
            double bloomFalsePositiveProbability,
            long checkpointSequenceNumber,
            long lastSequenceNumber,
            long nextSSTableId) {
        this.directory = directory;
        this.directoryLock = directoryLock;
        this.wal = wal;
        this.memtable = memtable;
        this.sstables = sstables;
        this.sparseIndexInterval = sparseIndexInterval;
        this.bloomFalsePositiveProbability = bloomFalsePositiveProbability;
        this.checkpointSequenceNumber = checkpointSequenceNumber;
        this.lastSequenceNumber = lastSequenceNumber;
        this.nextSSTableId = nextSSTableId;
    }

    public static DB open(String path) throws IOException {
        return open(path, Memtable.DEFAULT_SIZE_THRESHOLD_BYTES);
    }

    public static DB open(String path, long memtableSizeThresholdBytes) throws IOException {
        return open(
                path,
                memtableSizeThresholdBytes,
                SSTable.DEFAULT_SPARSE_INDEX_INTERVAL,
                SSTable.DEFAULT_BLOOM_FALSE_POSITIVE_PROBABILITY);
    }

    public static DB open(
            String path,
            long memtableSizeThresholdBytes,
            int sparseIndexInterval,
            double bloomFalsePositiveProbability) throws IOException {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("Database path must not be null or blank");
        }
        if (sparseIndexInterval <= 0) {
            throw new IllegalArgumentException("Sparse index interval must be positive");
        }
        if (!(bloomFalsePositiveProbability > 0.0 && bloomFalsePositiveProbability < 1.0)) {
            throw new IllegalArgumentException("False-positive probability must be between 0 and 1");
        }

        Memtable memtable = new Memtable(memtableSizeThresholdBytes);
        Path directory = Paths.get(path);
        Files.createDirectories(directory);
        DirectoryLock directoryLock = acquireDirectoryLock(directory);
        WriteAheadLog wal = null;
        List<SSTable> sstables = new ArrayList<>();
        try {
            SSTable.recoverInterruptedCreates(directory);
            wal = WriteAheadLog.open(directory.resolve(WriteAheadLog.FILE_NAME));
            discoverSSTables(directory, sstables);

            long checkpointSequenceNumber = 0;
            long previousCheckpoint = 0;
            long highestSSTableId = 0;
            for (int i = sstables.size() - 1; i >= 0; i--) {
                SSTable sstable = sstables.get(i);
                if (sstable.checkpointSequenceNumber() < previousCheckpoint) {
                    throw new IOException("SSTable checkpoints are not increasing by table ID");
                }
                previousCheckpoint = sstable.checkpointSequenceNumber();
                checkpointSequenceNumber = previousCheckpoint;
                highestSSTableId = sstable.id();
            }

            wal.advanceSequenceNumberPast(checkpointSequenceNumber);
            long lastSequenceNumber = checkpointSequenceNumber;
            for (WriteAheadLog.Entry entry : wal.replay()) {
                lastSequenceNumber = Math.max(lastSequenceNumber, entry.sequenceNumber());
                if (entry.sequenceNumber() > checkpointSequenceNumber) {
                    memtable.apply(entry);
                }
            }
            DB db = new DB(
                    directory,
                    directoryLock,
                    wal,
                    memtable,
                    sstables,
                    sparseIndexInterval,
                    bloomFalsePositiveProbability,
                    checkpointSequenceNumber,
                    lastSequenceNumber,
                    highestSSTableId == Long.MAX_VALUE ? 0 : highestSSTableId + 1);
            if (memtable.isThresholdReached()) {
                db.flushMemtable();
            }
            return db;
        } catch (IOException | RuntimeException e) {
            IOException closeFailure = closeResources(wal, sstables);
            if (closeFailure != null) {
                e.addSuppressed(closeFailure);
            }
            IOException lockFailure = closeDirectoryLock(directoryLock);
            if (lockFailure != null) {
                e.addSuppressed(lockFailure);
            }
            throw e;
        }
    }

    public synchronized void put(String key, String value) throws IOException {
        ensureOpen();
        long sequenceNumber = wal.appendPut(key, value);
        lastSequenceNumber = sequenceNumber;
        memtable.put(key, value, sequenceNumber);
        wal.force();
        if (memtable.isThresholdReached()) {
            flushMemtable();
        }
    }

    public synchronized void delete(String key) throws IOException {
        ensureOpen();
        long sequenceNumber = wal.appendDelete(key);
        lastSequenceNumber = sequenceNumber;
        memtable.delete(key, sequenceNumber);
        wal.force();
        if (memtable.isThresholdReached()) {
            flushMemtable();
        }
    }

    public synchronized Optional<String> get(String key) throws IOException {
        ensureOpen();
        Memtable.Entry result = lookup(key, null).result();
        return result == null ? Optional.empty() : valueIfPresent(result);
    }

    public synchronized LookupTrace traceGet(String key) throws IOException {
        ensureOpen();
        List<SSTableLookup> tableLookups = new ArrayList<>();
        Resolution resolution = lookup(key, tableLookups);
        return new LookupTrace(
                key,
                Optional.ofNullable(resolution.memtableEntry()),
                tableLookups,
                Optional.ofNullable(resolution.result()));
    }

    public synchronized void flush() throws IOException {
        ensureOpen();
        flushMemtable();
    }

    public synchronized Status status() throws IOException {
        ensureOpen();
        long totalSSTableBytes = 0;
        for (SSTable sstable : sstables) {
            totalSSTableBytes = Math.addExact(totalSSTableBytes, Files.size(sstable.path()));
            Path indexPath = SSTable.indexPath(sstable.path());
            if (Files.exists(indexPath)) {
                totalSSTableBytes = Math.addExact(totalSSTableBytes, Files.size(indexPath));
            }
            Path bloomPath = SSTable.bloomPath(sstable.path());
            if (Files.exists(bloomPath)) {
                totalSSTableBytes = Math.addExact(totalSSTableBytes, Files.size(bloomPath));
            }
        }
        return new Status(
                memtable.entryCount(),
                memtable.approximateMemoryUsageBytes(),
                wal.sizeBytes(),
                sstables.size(),
                totalSSTableBytes,
                lastSequenceNumber,
                checkpointSequenceNumber);
    }

    private Resolution lookup(String key, List<SSTableLookup> tableLookups) throws IOException {
        Memtable.Entry newestEntry = memtable.getEntry(key).orElse(null);
        Memtable.Entry memtableEntry = newestEntry;
        boolean newestIsInMemtable = newestEntry != null;
        long newestTableId = Long.MIN_VALUE;
        for (SSTable sstable : sstables) {
            Optional<Memtable.Entry> diskEntry;
            if (tableLookups == null) {
                diskEntry = sstable.get(key);
            } else {
                SSTable.LookupDetails details = sstable.lookupDetails(key);
                tableLookups.add(new SSTableLookup(
                        sstable.id(),
                        details.bloomFilterMayContain(),
                        details.sparseIndexAvailable(),
                        details.sparseIndexUsed(),
                        details.startingIndexEntry(),
                        details.startingOffset(),
                        details.recordsScanned(),
                        details.entry()));
                diskEntry = details.entry();
            }
            if (diskEntry.isPresent()) {
                Memtable.Entry candidate = diskEntry.get();
                if (newestEntry == null
                        || candidate.sequenceNumber() > newestEntry.sequenceNumber()
                        || (candidate.sequenceNumber() == newestEntry.sequenceNumber()
                                && !newestIsInMemtable
                                && sstable.id() > newestTableId)) {
                    newestEntry = candidate;
                    newestIsInMemtable = false;
                    newestTableId = sstable.id();
                }
            }
        }
        return new Resolution(memtableEntry, newestEntry);
    }

    /**
     * Merges all current SSTables. Tombstones are first kept in a safe
     * replacement and removed only after older files are no longer active.
     */
    public synchronized void compact() throws IOException {
        ensureOpen();
        if (sstables.size() < 2) {
            return;
        }
        compactSelected(new ArrayList<>(sstables));
    }

    synchronized void compactSSTables(List<Long> sstableIds) throws IOException {
        ensureOpen();
        if (sstableIds == null || sstableIds.size() < 2) {
            throw new IllegalArgumentException("Compaction requires at least two SSTable IDs");
        }
        Set<Long> uniqueIds = new HashSet<>(sstableIds);
        if (uniqueIds.size() != sstableIds.size()) {
            throw new IllegalArgumentException("Compaction SSTable IDs must be unique");
        }

        List<SSTable> selected = new ArrayList<>();
        for (SSTable sstable : sstables) {
            if (uniqueIds.contains(sstable.id())) {
                selected.add(sstable);
            }
        }
        if (selected.size() != uniqueIds.size()) {
            throw new IllegalArgumentException("Compaction references an unknown SSTable ID");
        }
        compactSelected(selected);
    }

    Memtable memtable() {
        return memtable;
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            closed = true;
            IOException failure = null;
            try {
                wal.force();
            } catch (IOException e) {
                failure = e;
            }
            IOException resourcesFailure = closeResources(wal, sstables);
            if (resourcesFailure != null) {
                if (failure == null) {
                    failure = resourcesFailure;
                } else {
                    failure.addSuppressed(resourcesFailure);
                }
            }
            IOException lockFailure = closeDirectoryLock(directoryLock);
            if (lockFailure != null) {
                if (failure == null) {
                    failure = lockFailure;
                } else {
                    failure.addSuppressed(lockFailure);
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    private void flushMemtable() throws IOException {
        if (memtable.entryCount() == 0) {
            return;
        }
        if (nextSSTableId == 0) {
            throw new IOException("SSTable ID space is exhausted");
        }

        NavigableMap<String, Memtable.Entry> snapshot = memtable.entries();
        wal.force();
        SSTable sstable = SSTable.create(
                directory,
                nextSSTableId,
                lastSequenceNumber,
                snapshot,
                sparseIndexInterval,
                bloomFalsePositiveProbability);
        sstables.add(0, sstable);
        checkpointSequenceNumber = lastSequenceNumber;
        nextSSTableId = nextSSTableId == Long.MAX_VALUE ? 0 : nextSSTableId + 1;
        memtable.clear();
    }

    private void compactSelected(List<SSTable> selected) throws IOException {
        if (nextSSTableId == 0) {
            throw new IOException("SSTable ID space is exhausted");
        }
        boolean compactingAllSSTables = selected.size() == sstables.size();
        NavigableMap<String, Memtable.Entry> mergedEntries = mergeSelectedTables(selected);
        boolean hasTombstones = mergedEntries.values().stream()
                .anyMatch(entry -> entry.type() == Memtable.EntryType.TOMBSTONE);

        SSTable replacement = SSTable.create(
                directory,
                nextSSTableId,
                checkpointSequenceNumber,
                mergedEntries,
                sparseIndexInterval,
                bloomFalsePositiveProbability);
        sstables.add(replacement);
        sortSSTablesNewestFirst();
        nextSSTableId = nextSSTableId == Long.MAX_VALUE ? 0 : nextSSTableId + 1;

        SSTable tombstoneFreeReplacement = null;
        if (compactingAllSSTables && hasTombstones) {
            // Keep this copy until the clean output exists and old files are removed.
            if (nextSSTableId == 0) {
                throw new IOException("SSTable ID space is exhausted");
            }
            NavigableMap<String, Memtable.Entry> tombstoneFreeEntries = new TreeMap<>(mergedEntries);
            tombstoneFreeEntries.entrySet().removeIf(
                    entry -> entry.getValue().type() == Memtable.EntryType.TOMBSTONE);
            tombstoneFreeReplacement = SSTable.create(
                    directory,
                    nextSSTableId,
                    checkpointSequenceNumber,
                    tombstoneFreeEntries,
                    sparseIndexInterval,
                    bloomFalsePositiveProbability);
            sstables.add(tombstoneFreeReplacement);
            sortSSTablesNewestFirst();
            nextSSTableId = nextSSTableId == Long.MAX_VALUE ? 0 : nextSSTableId + 1;
        }

        for (SSTable oldTable : selected) {
            removeCompactedSSTable(oldTable);
        }
        if (tombstoneFreeReplacement != null) {
            removeCompactedSSTable(replacement);
        }
    }

    private NavigableMap<String, Memtable.Entry> mergeSelectedTables(List<SSTable> selected)
            throws IOException {
        PriorityQueue<MergeCursor> cursors = new PriorityQueue<>(
                Comparator.comparing((MergeCursor cursor) -> cursor.record.key())
                        .thenComparingLong(cursor -> cursor.table.id()));
        for (SSTable table : selected) {
            SSTable.RecordCursor cursor = table.cursor();
            SSTable.Record firstRecord = cursor.next();
            if (firstRecord != null) {
                cursors.add(new MergeCursor(table, cursor, firstRecord));
            }
        }

        NavigableMap<String, Memtable.Entry> merged = new TreeMap<>();
        while (!cursors.isEmpty()) {
            String key = cursors.peek().record.key();
            Memtable.Entry newestEntry = null;
            long newestTableId = Long.MIN_VALUE;

            while (!cursors.isEmpty() && cursors.peek().record.key().equals(key)) {
                MergeCursor cursor = cursors.remove();
                Memtable.Entry candidate = cursor.record.entry();
                if (newestEntry == null
                        || candidate.sequenceNumber() > newestEntry.sequenceNumber()
                        || (candidate.sequenceNumber() == newestEntry.sequenceNumber()
                                && cursor.table.id() > newestTableId)) {
                    newestEntry = candidate;
                    newestTableId = cursor.table.id();
                }

                cursor.record = cursor.cursor.next();
                if (cursor.record != null) {
                    cursors.add(cursor);
                }
            }
            merged.put(key, newestEntry);
        }
        return merged;
    }

    private void removeCompactedSSTable(SSTable oldTable) throws IOException {
        sstables.remove(oldTable);
        try {
            oldTable.close();
            Files.deleteIfExists(SSTable.indexPath(oldTable.path()));
            Files.deleteIfExists(SSTable.bloomPath(oldTable.path()));
            Files.deleteIfExists(oldTable.path());
        } catch (IOException deleteFailure) {
            if (Files.exists(oldTable.path())) {
                try {
                    sstables.add(SSTable.open(oldTable.path()));
                    sortSSTablesNewestFirst();
                } catch (IOException reopenFailure) {
                    deleteFailure.addSuppressed(reopenFailure);
                }
            }
            throw deleteFailure;
        }
    }

    private void sortSSTablesNewestFirst() {
        sstables.sort(Comparator.comparingLong(SSTable::id).reversed());
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("Database is closed");
        }
    }

    private static Optional<String> valueIfPresent(Memtable.Entry entry) {
        if (entry.type() == Memtable.EntryType.TOMBSTONE) {
            return Optional.empty();
        }
        return Optional.of(entry.value());
    }

    private static void discoverSSTables(Path directory, List<SSTable> sstables) throws IOException {
        try (DirectoryStream<Path> paths = Files.newDirectoryStream(directory)) {
            for (Path path : paths) {
                String name = path.getFileName().toString();
                if (!SSTable.isTableFileName(name)) {
                    continue;
                }
                SSTable sstable = SSTable.open(path);
                if (!SSTable.fileName(sstable.id()).equals(name)) {
                    sstable.close();
                    throw new IOException("SSTable ID does not match its file name: " + path);
                }
                sstables.add(sstable);
            }
        }
        sstables.sort(Comparator.comparingLong(SSTable::id).reversed());
    }

    private static DirectoryLock acquireDirectoryLock(Path directory) throws IOException {
        FileChannel channel = FileChannel.open(
                directory.resolve(LOCK_FILE_NAME),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                throw new IOException("Database directory is already open: " + directory);
            }
            return new DirectoryLock(channel, lock);
        } catch (OverlappingFileLockException e) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw new IOException("Database directory is already open: " + directory, e);
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    private static IOException closeDirectoryLock(DirectoryLock directoryLock) {
        IOException failure = null;
        try {
            directoryLock.lock().release();
        } catch (IOException e) {
            failure = e;
        }
        try {
            directoryLock.channel().close();
        } catch (IOException e) {
            if (failure == null) {
                failure = e;
            } else {
                failure.addSuppressed(e);
            }
        }
        return failure;
    }

    private static IOException closeResources(WriteAheadLog wal, List<SSTable> sstables) {
        IOException failure = null;
        for (SSTable sstable : sstables) {
            try {
                sstable.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (wal != null) {
            try {
                wal.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        return failure;
    }

    public record Status(
            int memtableEntryCount,
            long memtableApproximateBytes,
            long walBytes,
            int sstableCount,
            long sstableBytes,
            long lastSequenceNumber,
            long checkpointSequenceNumber) {
    }

    public record LookupTrace(
            String key,
            Optional<Memtable.Entry> memtableEntry,
            List<SSTableLookup> sstableLookups,
            Optional<Memtable.Entry> result) {
        public LookupTrace {
            sstableLookups = List.copyOf(sstableLookups);
        }
    }

    public record SSTableLookup(
            long sstableId,
            Optional<Boolean> bloomFilterMayContain,
            boolean sparseIndexAvailable,
            boolean sparseIndexUsed,
            Optional<SparseIndex.Entry> startingIndexEntry,
            long startingOffset,
            long recordsScanned,
            Optional<Memtable.Entry> entry) {
    }

    private record Resolution(Memtable.Entry memtableEntry, Memtable.Entry result) {
    }

    private static final class MergeCursor {
        private final SSTable table;
        private final SSTable.RecordCursor cursor;
        private SSTable.Record record;

        private MergeCursor(
                SSTable table,
                SSTable.RecordCursor cursor,
                SSTable.Record record) {
            this.table = table;
            this.cursor = cursor;
            this.record = record;
        }
    }

    private record DirectoryLock(FileChannel channel, FileLock lock) {
    }
}
