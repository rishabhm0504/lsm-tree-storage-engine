package com.geniee.lsmtree.entity;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Logger;
import java.util.zip.CRC32;

/**
 * Immutable sorted table file.
 *
 * <p>All multi-byte values are big-endian. The 32-byte header contains magic
 * (4 bytes), version (4), table ID (8), WAL checkpoint sequence (8), record
 * count (4), and header CRC32 (4), which covers the preceding 28 bytes.
 * Version 2 records contain a 4-byte length (bytes after this prefix, including
 * checksum), type (1 byte: 1=value, 2=tombstone), sequence number (8), key
 * length (4), value length (4), UTF-8 key, UTF-8 value for value records, and
 * record CRC32 (4), which covers type through value bytes. Version 1 records
 * omit the sequence number; readers assign them the file checkpoint sequence.
 * Sparse-index and Bloom-filter sidecars have
 * their own versioned headers and CRC32 checksums. The .idx sidecar contains
 * magic (4), version (4), table ID (8), interval (4), record count (4), index
 * count (4), repeated key length (4), record offset (8), UTF-8 key entries,
 * then a checksum (4) over the preceding bytes. The .bf sidecar contains
 * magic (4), version (4), table ID (8), record count (4), bit count (4), hash
 * count (4), bit-array length (4), bit-array bytes, then a checksum (4) over
 * the preceding bytes.
 */
public final class SSTable implements AutoCloseable {
    public static final int DEFAULT_SPARSE_INDEX_INTERVAL = 16;
    public static final double DEFAULT_BLOOM_FALSE_POSITIVE_PROBABILITY = 0.01;

    private static final int MAGIC = 0x53535431;
    private static final int VERSION = 2;
    private static final int LEGACY_VERSION = 1;
    private static final int HEADER_PREFIX_SIZE = 28;
    private static final int HEADER_SIZE = HEADER_PREFIX_SIZE + Integer.BYTES;
    private static final int RECORD_FIXED_SIZE = Byte.BYTES + Long.BYTES
            + 2 * Integer.BYTES + Integer.BYTES;
    private static final int LEGACY_RECORD_FIXED_SIZE = Byte.BYTES
            + 2 * Integer.BYTES + Integer.BYTES;
    private static final int MAX_RECORD_LENGTH = 64 * 1024 * 1024;
    private static final byte VALUE_CODE = 1;
    private static final byte TOMBSTONE_CODE = 2;
    private static final String FILE_PREFIX = "sstable-";
    private static final String FILE_SUFFIX = ".sst";
    private static final String PENDING_SUFFIX = ".pending";
    private static final int INDEX_MAGIC = 0x49445831;
    private static final int BLOOM_MAGIC = 0x424C4D31;
    private static final int METADATA_VERSION = 1;
    private static final int INDEX_HEADER_PREFIX_SIZE = 28;
    private static final int BLOOM_HEADER_PREFIX_SIZE = 32;
    private static final int METADATA_CHECKSUM_SIZE = Integer.BYTES;
    private static final int MAX_METADATA_SIZE = 128 * 1024 * 1024;
    private static final Logger LOGGER = Logger.getLogger(SSTable.class.getName());

    private final Path path;
    private final int version;
    private final long id;
    private final long checkpointSequenceNumber;
    private final FileChannel channel;
    private final int recordCount;
    private SparseIndex sparseIndex;
    private BloomFilter bloomFilter;
    private long lastLookupRecordsScanned;
    private boolean closed;

    private SSTable(
            Path path,
            int version,
            long id,
            long checkpointSequenceNumber,
            int recordCount,
            FileChannel channel) {
        this.path = path;
        this.version = version;
        this.id = id;
        this.checkpointSequenceNumber = checkpointSequenceNumber;
        this.recordCount = recordCount;
        this.channel = channel;
    }

    public static SSTable create(
            Path directory,
            long id,
            long checkpointSequenceNumber,
            NavigableMap<String, Memtable.Entry> entries) throws IOException {
        return create(
                directory,
                id,
                checkpointSequenceNumber,
                entries,
                DEFAULT_SPARSE_INDEX_INTERVAL,
                DEFAULT_BLOOM_FALSE_POSITIVE_PROBABILITY);
    }

    public static SSTable create(
            Path directory,
            long id,
            long checkpointSequenceNumber,
            NavigableMap<String, Memtable.Entry> entries,
            int sparseIndexInterval,
            double bloomFalsePositiveProbability) throws IOException {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(entries, "entries");
        if (id <= 0) {
            throw new IllegalArgumentException("SSTable ID must be positive");
        }
        if (checkpointSequenceNumber < 0) {
            throw new IllegalArgumentException("WAL checkpoint sequence must not be negative");
        }
        if (!Files.isDirectory(directory)) {
            throw new IOException("SSTable directory does not exist: " + directory);
        }
        if (sparseIndexInterval <= 0) {
            throw new IllegalArgumentException("Sparse index interval must be positive");
        }
        BloomFilter bloomFilter = new BloomFilter(Math.max(1, entries.size()), bloomFalsePositiveProbability);

        Path target = directory.resolve(fileName(id));
        Path pending = pendingPath(target);
        if (Files.exists(target) || Files.exists(pending)) {
            throw new FileAlreadyExistsException(target.toString());
        }
        Path temporary = Files.createTempFile(directory, fileName(id), ".tmp");
        List<SparseIndex.Entry> indexEntries = new ArrayList<>();
        byte[] indexMetadata = null;
        byte[] bloomMetadata = null;
        boolean published = false;
        boolean pendingCreated = false;
        SSTable opened = null;
        try {
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                writeHeader(output, id, checkpointSequenceNumber, entries.size());
                String previousKey = null;
                long offset = HEADER_SIZE;
                int recordNumber = 0;
                for (Map.Entry<String, Memtable.Entry> entry : entries.entrySet()) {
                    if (entry.getKey() == null || entry.getValue() == null) {
                        throw new IOException("SSTable entries must not contain null keys or values");
                    }
                    if (previousKey != null && previousKey.compareTo(entry.getKey()) >= 0) {
                        throw new IOException("SSTable keys must be strictly sorted");
                    }
                    if (recordNumber % sparseIndexInterval == 0) {
                        indexEntries.add(new SparseIndex.Entry(entry.getKey(), offset));
                    }
                    bloomFilter.add(entry.getKey());
                    offset += writeRecord(output, entry.getKey(), entry.getValue());
                    previousKey = entry.getKey();
                    recordNumber++;
                }
                output.force(true);
            }
            try {
                indexMetadata = encodeSparseIndex(id, entries.size(), sparseIndexInterval, indexEntries);
            } catch (IOException e) {
                LOGGER.warning("Could not encode sparse index for " + target + ": " + e.getMessage());
            }
            try {
                bloomMetadata = encodeBloomFilter(id, entries.size(), bloomFilter);
            } catch (IOException e) {
                LOGGER.warning("Could not encode Bloom filter for " + target + ": " + e.getMessage());
            }

            Files.createFile(pending);
            pendingCreated = true;
            try (FileChannel marker = FileChannel.open(pending, StandardOpenOption.WRITE)) {
                marker.force(true);
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
                published = true;
            } catch (AtomicMoveNotSupportedException e) {
                try {
                    Files.move(temporary, target);
                    published = true;
                } catch (IOException fallbackFailure) {
                    fallbackFailure.addSuppressed(e);
                    try {
                        Files.deleteIfExists(target);
                    } catch (IOException cleanupFailure) {
                        fallbackFailure.addSuppressed(cleanupFailure);
                    }
                    published = Files.exists(target);
                    throw fallbackFailure;
                }
            }
            if (indexMetadata != null) {
                publishMetadata(indexPath(target), indexMetadata);
            }
            if (bloomMetadata != null) {
                publishMetadata(bloomPath(target), bloomMetadata);
            }
            opened = open(target);
            Files.deleteIfExists(pending);
            pendingCreated = false;
            return opened;
        } catch (IOException | RuntimeException e) {
            if (opened != null) {
                try {
                    opened.close();
                } catch (IOException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
            }
            try {
                Files.deleteIfExists(temporary);
            } catch (IOException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            }
            if (published) {
                for (Path output : List.of(indexPath(target), bloomPath(target), target)) {
                    try {
                        Files.deleteIfExists(output);
                    } catch (IOException cleanupFailure) {
                        e.addSuppressed(cleanupFailure);
                    }
                }
            }
            if (pendingCreated) {
                try {
                    Files.deleteIfExists(pending);
                } catch (IOException cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                }
            }
            throw e;
        }
    }

    public static SSTable open(Path path) throws IOException {
        Objects.requireNonNull(path, "path");
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ);
        try {
            if (channel.size() < HEADER_SIZE) {
                throw new IOException("Incomplete SSTable header: " + path);
            }

            ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN);
            readFully(channel, header, 0);
            header.flip();
            int magic = header.getInt();
            int version = header.getInt();
            long id = header.getLong();
            long checkpointSequenceNumber = header.getLong();
            int recordCount = header.getInt();
            int headerChecksum = header.getInt();

            ByteBuffer headerPrefix = ByteBuffer.allocate(HEADER_PREFIX_SIZE).order(ByteOrder.BIG_ENDIAN);
            headerPrefix.putInt(magic)
                    .putInt(version)
                    .putLong(id)
                    .putLong(checkpointSequenceNumber)
                    .putInt(recordCount);
            if (magic != MAGIC) {
                throw new IOException("Invalid SSTable magic: " + path);
            }
            if (version != VERSION && version != LEGACY_VERSION) {
                throw new IOException("Unsupported SSTable version: " + version);
            }
            if (id <= 0 || checkpointSequenceNumber < 0 || recordCount < 0) {
                throw new IOException("Invalid SSTable header values: " + path);
            }
            if (headerChecksum != checksum(headerPrefix.array(), 0, HEADER_PREFIX_SIZE)) {
                throw new IOException("SSTable header checksum mismatch: " + path);
            }

            SSTable table = new SSTable(
                    path,
                    version,
                    id,
                    checkpointSequenceNumber,
                    recordCount,
                    channel);
            table.sparseIndex = table.loadSparseIndex();
            table.bloomFilter = table.loadBloomFilter();
            table.validateRecords();
            return table;
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    public synchronized Optional<Memtable.Entry> get(String key) throws IOException {
        return lookupDetails(key).entry();
    }

    public synchronized LookupDetails lookupDetails(String key) throws IOException {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        lastLookupRecordsScanned = 0;
        Optional<Boolean> bloomFilterMayContain = bloomFilter == null
                ? Optional.empty()
                : Optional.of(bloomFilter.mightContain(key));
        if (bloomFilterMayContain.isPresent() && !bloomFilterMayContain.orElseThrow()) {
            return new LookupDetails(
                    Optional.empty(),
                    bloomFilterMayContain,
                    sparseIndex != null,
                    false,
                    Optional.empty(),
                    HEADER_SIZE,
                    0);
        }

        long offset = HEADER_SIZE;
        Optional<SparseIndex.Entry> startingIndexEntry = Optional.empty();
        if (sparseIndex != null) {
            startingIndexEntry = sparseIndex.floorEntry(key);
            if (startingIndexEntry.isPresent()) {
                offset = startingIndexEntry.orElseThrow().offset();
            }
        }
        long fileSize = channel.size();
        while (offset < fileSize) {
            DecodedRecord record = readRecord(offset);
            lastLookupRecordsScanned++;
            int comparison = record.key().compareTo(key);
            if (comparison == 0) {
                return lookupResult(
                        Optional.of(record.entry()),
                        bloomFilterMayContain,
                        startingIndexEntry);
            }
            if (comparison > 0) {
                return lookupResult(
                        Optional.empty(),
                        bloomFilterMayContain,
                        startingIndexEntry);
            }
            offset = record.nextOffset();
        }
        return lookupResult(
                Optional.empty(),
                bloomFilterMayContain,
                startingIndexEntry);
    }

    private LookupDetails lookupResult(
            Optional<Memtable.Entry> entry,
            Optional<Boolean> bloomFilterMayContain,
            Optional<SparseIndex.Entry> startingIndexEntry) {
        return new LookupDetails(
                entry,
                bloomFilterMayContain,
                sparseIndex != null,
                startingIndexEntry.isPresent(),
                startingIndexEntry,
                startingIndexEntry.map(SparseIndex.Entry::offset).orElse((long) HEADER_SIZE),
                lastLookupRecordsScanned);
    }

    public synchronized List<Record> entries() throws IOException {
        ensureOpen();
        List<Record> records = new ArrayList<>(recordCount);
        long offset = HEADER_SIZE;
        for (int i = 0; i < recordCount; i++) {
            DecodedRecord record = readRecord(offset);
            records.add(new Record(record.key(), record.entry()));
            offset = record.nextOffset();
        }
        return List.copyOf(records);
    }

    public synchronized RecordCursor cursor() throws IOException {
        ensureOpen();
        return new RecordCursor(this);
    }

    public int recordCount() {
        return recordCount;
    }

    public long id() {
        return id;
    }

    public long checkpointSequenceNumber() {
        return checkpointSequenceNumber;
    }

    public Path path() {
        return path;
    }

    public List<SparseIndex.Entry> sparseIndexEntries() {
        return sparseIndex == null ? List.of() : sparseIndex.entries();
    }

    public int sparseIndexInterval() {
        return sparseIndex == null ? 0 : sparseIndex.interval();
    }

    public boolean hasSparseIndex() {
        return sparseIndex != null;
    }

    public boolean hasBloomFilter() {
        return bloomFilter != null;
    }

    synchronized long recordsScannedForLastLookup() {
        return lastLookupRecordsScanned;
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            try {
                channel.close();
            } finally {
                closed = true;
            }
        }
    }

    static String fileName(long id) {
        return String.format(java.util.Locale.ROOT, FILE_PREFIX + "%020d" + FILE_SUFFIX, id);
    }

    static boolean isTableFileName(String name) {
        if (!name.startsWith(FILE_PREFIX) || !name.endsWith(FILE_SUFFIX)) {
            return false;
        }
        String id = name.substring(FILE_PREFIX.length(), name.length() - FILE_SUFFIX.length());
        return id.length() == 20 && id.chars().allMatch(Character::isDigit);
    }

    static void recoverInterruptedCreates(Path directory) throws IOException {
        try (DirectoryStream<Path> pendingFiles =
                Files.newDirectoryStream(directory, FILE_PREFIX + "*.sst" + PENDING_SUFFIX)) {
            for (Path pending : pendingFiles) {
                String pendingName = pending.getFileName().toString();
                String tableName = pendingName.substring(0, pendingName.length() - PENDING_SUFFIX.length());
                if (!isTableFileName(tableName)) {
                    continue;
                }

                Path tablePath = pending.resolveSibling(tableName);
                if (Files.exists(tablePath)) {
                    SSTable table;
                    try {
                        table = open(tablePath);
                    } catch (IOException incompleteTable) {
                        LOGGER.warning("Removing incomplete SSTable publication " + tablePath + ": "
                                + incompleteTable.getMessage());
                        Files.deleteIfExists(indexPath(tablePath));
                        Files.deleteIfExists(bloomPath(tablePath));
                        Files.deleteIfExists(tablePath);
                        Files.deleteIfExists(pending);
                        continue;
                    }
                    table.close();
                }
                Files.deleteIfExists(pending);
            }
        }

        try (DirectoryStream<Path> temporaryFiles =
                Files.newDirectoryStream(directory, FILE_PREFIX + "*.sst*.tmp")) {
            for (Path temporary : temporaryFiles) {
                Files.deleteIfExists(temporary);
            }
        }
    }

    static Path indexPath(Path tablePath) {
        return tablePath.resolveSibling(tablePath.getFileName().toString() + ".idx");
    }

    static Path bloomPath(Path tablePath) {
        return tablePath.resolveSibling(tablePath.getFileName().toString() + ".bf");
    }

    private static Path pendingPath(Path tablePath) {
        return tablePath.resolveSibling(tablePath.getFileName().toString() + PENDING_SUFFIX);
    }

    private void validateRecords() throws IOException {
        long fileSize = channel.size();
        long offset = HEADER_SIZE;
        String previousKey = null;
        SparseIndex index = sparseIndex;
        BloomFilter filter = bloomFilter;
        int indexEntryNumber = 0;
        for (int i = 0; i < recordCount; i++) {
            DecodedRecord record = readRecord(offset);
            if (previousKey != null && previousKey.compareTo(record.key()) >= 0) {
                throw new IOException("SSTable records are not in strictly sorted order: " + path);
            }
            if (index != null && i % index.interval() == 0) {
                SparseIndex.Entry indexEntry = index.entries().get(indexEntryNumber);
                if (!indexEntry.key().equals(record.key()) || indexEntry.offset() != offset) {
                    LOGGER.warning("Invalid sparse index; using full SSTable scan: " + path);
                    sparseIndex = null;
                    index = null;
                } else {
                    indexEntryNumber++;
                }
            }
            if (filter != null && !filter.mightContain(record.key())) {
                LOGGER.warning("Invalid Bloom filter; searching SSTable without it: " + path);
                bloomFilter = null;
                filter = null;
            }
            previousKey = record.key();
            offset = record.nextOffset();
        }
        if (index != null && indexEntryNumber != index.entries().size()) {
            LOGGER.warning("Incomplete sparse index; using full SSTable scan: " + path);
            sparseIndex = null;
        }
        if (offset != fileSize) {
            throw new IOException("SSTable contains trailing or incomplete data: " + path);
        }
    }

    private SparseIndex loadSparseIndex() {
        Path metadataPath = indexPath(path);
        if (!Files.exists(metadataPath)) {
            return null;
        }
        try {
            byte[] bytes = readMetadata(metadataPath);
            if (bytes.length < INDEX_HEADER_PREFIX_SIZE + METADATA_CHECKSUM_SIZE
                    || !hasValidMetadataChecksum(bytes)) {
                throw new IOException("Invalid sparse-index checksum or size");
            }

            ByteBuffer input = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
            int magic = input.getInt();
            int version = input.getInt();
            long metadataTableId = input.getLong();
            int interval = input.getInt();
            int metadataRecordCount = input.getInt();
            int indexEntryCount = input.getInt();
            if (interval <= 0) {
                throw new IOException("Invalid sparse-index interval");
            }
            long expectedIndexEntryCount = (recordCount + (long) interval - 1) / interval;
            if (magic != INDEX_MAGIC
                    || version != METADATA_VERSION
                    || metadataTableId != id
                    || metadataRecordCount != recordCount
                    || indexEntryCount < 0
                    || indexEntryCount != expectedIndexEntryCount
                    || expectedIndexEntryCount
                    > (bytes.length - INDEX_HEADER_PREFIX_SIZE - METADATA_CHECKSUM_SIZE)
                    / (Integer.BYTES + Long.BYTES)) {
                throw new IOException("Invalid sparse-index header");
            }

            List<SparseIndex.Entry> indexEntries = new ArrayList<>(indexEntryCount);
            String previousKey = null;
            long fileSize = channel.size();
            for (int i = 0; i < indexEntryCount; i++) {
                if (input.remaining() < Integer.BYTES + Long.BYTES + METADATA_CHECKSUM_SIZE) {
                    throw new IOException("Incomplete sparse-index entry");
                }
                int keyLength = input.getInt();
                long offset = input.getLong();
                if (keyLength < 0 || keyLength > input.remaining() - METADATA_CHECKSUM_SIZE
                        || offset < HEADER_SIZE || offset >= fileSize) {
                    throw new IOException("Invalid sparse-index key length or offset");
                }
                byte[] keyBytes = new byte[keyLength];
                input.get(keyBytes);
                String key = decodeUtf8(keyBytes, offset);
                if (previousKey != null && previousKey.compareTo(key) >= 0) {
                    throw new IOException("Sparse-index keys are not strictly sorted");
                }
                indexEntries.add(new SparseIndex.Entry(key, offset));
                previousKey = key;
            }
            if (input.position() != bytes.length - METADATA_CHECKSUM_SIZE) {
                throw new IOException("Sparse-index has trailing data");
            }
            return new SparseIndex(interval, indexEntries);
        } catch (IOException | IllegalArgumentException | java.nio.BufferUnderflowException e) {
            LOGGER.warning("Ignoring invalid sparse index and using full scan for " + path + ": "
                    + e.getMessage());
            return null;
        }
    }

    private BloomFilter loadBloomFilter() {
        Path metadataPath = bloomPath(path);
        if (!Files.exists(metadataPath)) {
            return null;
        }
        try {
            byte[] bytes = readMetadata(metadataPath);
            if (bytes.length < BLOOM_HEADER_PREFIX_SIZE + METADATA_CHECKSUM_SIZE
                    || !hasValidMetadataChecksum(bytes)) {
                throw new IOException("Invalid Bloom-filter checksum or size");
            }

            ByteBuffer input = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
            int magic = input.getInt();
            int version = input.getInt();
            long metadataTableId = input.getLong();
            int metadataRecordCount = input.getInt();
            int bitCount = input.getInt();
            int hashFunctionCount = input.getInt();
            int bitArrayLength = input.getInt();
            if (magic != BLOOM_MAGIC
                    || version != METADATA_VERSION
                    || metadataTableId != id
                    || metadataRecordCount != recordCount
                    || bitCount <= 0
                    || bitCount > MAX_METADATA_SIZE * 8L
                    || hashFunctionCount <= 0
                    || hashFunctionCount > 1024
                    || bitArrayLength != (bitCount + 7L) / 8
                    || bitArrayLength > input.remaining() - METADATA_CHECKSUM_SIZE
                    || input.remaining() != bitArrayLength + METADATA_CHECKSUM_SIZE) {
                throw new IOException("Invalid Bloom-filter header");
            }
            byte[] bitArray = new byte[bitArrayLength];
            input.get(bitArray);
            return BloomFilter.fromPersisted(bitCount, hashFunctionCount, bitArray);
        } catch (IOException | IllegalArgumentException | java.nio.BufferUnderflowException e) {
            LOGGER.warning("Ignoring invalid Bloom filter and searching " + path + ": "
                    + e.getMessage());
            return null;
        }
    }

    private static byte[] readMetadata(Path metadataPath) throws IOException {
        long size = Files.size(metadataPath);
        if (!Files.isRegularFile(metadataPath) || size > MAX_METADATA_SIZE) {
            throw new IOException("Optimization metadata is not a supported regular file");
        }
        return Files.readAllBytes(metadataPath);
    }

    private static boolean hasValidMetadataChecksum(byte[] bytes) {
        int checksumOffset = bytes.length - METADATA_CHECKSUM_SIZE;
        int storedChecksum = ByteBuffer.wrap(bytes, checksumOffset, METADATA_CHECKSUM_SIZE)
                .order(ByteOrder.BIG_ENDIAN)
                .getInt();
        return storedChecksum == checksum(bytes, 0, checksumOffset);
    }

    private static byte[] encodeSparseIndex(
            long id,
            int recordCount,
            int interval,
            List<SparseIndex.Entry> entries) throws IOException {
        long size = INDEX_HEADER_PREFIX_SIZE + METADATA_CHECKSUM_SIZE;
        for (SparseIndex.Entry entry : entries) {
            size += Integer.BYTES + Long.BYTES
                    + entry.key().getBytes(StandardCharsets.UTF_8).length;
        }
        if (size > MAX_METADATA_SIZE) {
            throw new IOException("Sparse-index metadata exceeds the maximum supported size");
        }

        ByteBuffer output = ByteBuffer.allocate((int) size).order(ByteOrder.BIG_ENDIAN);
        output.putInt(INDEX_MAGIC)
                .putInt(METADATA_VERSION)
                .putLong(id)
                .putInt(interval)
                .putInt(recordCount)
                .putInt(entries.size());
        for (SparseIndex.Entry entry : entries) {
            byte[] keyBytes = entry.key().getBytes(StandardCharsets.UTF_8);
            output.putInt(keyBytes.length).putLong(entry.offset()).put(keyBytes);
        }
        output.putInt(checksum(output.array(), 0, output.position()));
        return output.array();
    }

    private static byte[] encodeBloomFilter(long id, int recordCount, BloomFilter filter) throws IOException {
        byte[] bitArray = filter.bitArrayCopy();
        long size = BLOOM_HEADER_PREFIX_SIZE + (long) bitArray.length + METADATA_CHECKSUM_SIZE;
        if (size > MAX_METADATA_SIZE) {
            throw new IOException("Bloom-filter metadata exceeds the maximum supported size");
        }

        ByteBuffer output = ByteBuffer.allocate((int) size).order(ByteOrder.BIG_ENDIAN);
        output.putInt(BLOOM_MAGIC)
                .putInt(METADATA_VERSION)
                .putLong(id)
                .putInt(recordCount)
                .putInt(filter.bitCount())
                .putInt(filter.hashFunctionCount())
                .putInt(bitArray.length)
                .put(bitArray);
        output.putInt(checksum(output.array(), 0, output.position()));
        return output.array();
    }

    private static void publishMetadata(Path metadataPath, byte[] bytes) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile(
                    metadataPath.getParent(),
                    metadataPath.getFileName().toString(),
                    ".tmp");
            try (FileChannel output = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                writeFully(output, ByteBuffer.wrap(bytes));
                output.force(true);
            }
            Files.move(
                    temporary,
                    metadataPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            LOGGER.warning("Could not persist SSTable optimization metadata " + metadataPath + ": "
                    + e.getMessage());
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException cleanupFailure) {
                    e.addSuppressed(cleanupFailure);
                    LOGGER.warning("Could not remove temporary metadata file " + temporary + ": "
                            + cleanupFailure.getMessage());
                }
            }
        }
    }

    private DecodedRecord readRecord(long offset) throws IOException {
        ByteBuffer lengthBuffer = ByteBuffer.allocate(Integer.BYTES).order(ByteOrder.BIG_ENDIAN);
        readFully(channel, lengthBuffer, offset);
        lengthBuffer.flip();
        int recordLength = lengthBuffer.getInt();
        int fixedRecordSize = version == LEGACY_VERSION
                ? LEGACY_RECORD_FIXED_SIZE
                : RECORD_FIXED_SIZE;
        if (recordLength < fixedRecordSize || recordLength > MAX_RECORD_LENGTH) {
            throw new IOException("Invalid SSTable record length at offset " + offset);
        }

        long nextOffset = offset + Integer.BYTES + (long) recordLength;
        if (nextOffset > channel.size()) {
            throw new EOFException("Incomplete SSTable record at offset " + offset);
        }
        byte[] recordBytes = new byte[recordLength];
        readFully(channel, ByteBuffer.wrap(recordBytes), offset + Integer.BYTES);
        int bodyLength = recordLength - Integer.BYTES;
        int storedChecksum = ByteBuffer.wrap(recordBytes, bodyLength, Integer.BYTES)
                .order(ByteOrder.BIG_ENDIAN)
                .getInt();
        if (storedChecksum != checksum(recordBytes, 0, bodyLength)) {
            throw new IOException("SSTable record checksum mismatch at offset " + offset);
        }

        ByteBuffer body = ByteBuffer.wrap(recordBytes, 0, bodyLength).order(ByteOrder.BIG_ENDIAN);
        byte type = body.get();
        long sequenceNumber = version == LEGACY_VERSION
                ? checkpointSequenceNumber
                : body.getLong();
        int keyLength = body.getInt();
        int valueLength = body.getInt();
        if (type != VALUE_CODE && type != TOMBSTONE_CODE) {
            throw new IOException("Invalid SSTable record type at offset " + offset);
        }
        if (keyLength < 0 || valueLength < 0) {
            throw new IOException("Negative SSTable key or value length at offset " + offset);
        }
        if (sequenceNumber < 0) {
            throw new IOException("Negative SSTable sequence number at offset " + offset);
        }
        if (type == TOMBSTONE_CODE && valueLength != 0) {
            throw new IOException("SSTable tombstone must not contain a value at offset " + offset);
        }
        long sequenceFieldSize = version == LEGACY_VERSION ? 0 : Long.BYTES;
        if ((long) Byte.BYTES + sequenceFieldSize + 2L * Integer.BYTES
                + keyLength + valueLength != bodyLength) {
            throw new IOException("SSTable lengths do not match record framing at offset " + offset);
        }

        byte[] keyBytes = new byte[keyLength];
        byte[] valueBytes = new byte[valueLength];
        body.get(keyBytes).get(valueBytes);
        String key = decodeUtf8(keyBytes, offset);
        Memtable.Entry entry = type == VALUE_CODE
                ? Memtable.Entry.value(decodeUtf8(valueBytes, offset), sequenceNumber)
                : Memtable.Entry.tombstone(sequenceNumber);
        return new DecodedRecord(key, entry, nextOffset);
    }

    private static void writeHeader(
            FileChannel output,
            long id,
            long checkpointSequenceNumber,
            int recordCount) throws IOException {
        ByteBuffer prefix = ByteBuffer.allocate(HEADER_PREFIX_SIZE).order(ByteOrder.BIG_ENDIAN);
        prefix.putInt(MAGIC)
                .putInt(VERSION)
                .putLong(id)
                .putLong(checkpointSequenceNumber)
                .putInt(recordCount);
        byte[] prefixBytes = prefix.array();
        ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN);
        header.put(prefixBytes)
                .putInt(checksum(prefixBytes, 0, prefixBytes.length))
                .flip();
        writeFully(output, header);
    }

    private static int writeRecord(
            FileChannel output,
            String key,
            Memtable.Entry entry) throws IOException {
        byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        byte[] valueBytes = entry.type() == Memtable.EntryType.VALUE
                ? entry.value().getBytes(StandardCharsets.UTF_8)
                : new byte[0];
        long recordLengthLong = (long) RECORD_FIXED_SIZE + keyBytes.length + valueBytes.length;
        if (recordLengthLong > MAX_RECORD_LENGTH) {
            throw new IOException("SSTable record exceeds the maximum supported size");
        }
        int recordLength = (int) recordLengthLong;

        ByteBuffer body = ByteBuffer.allocate(recordLength - Integer.BYTES).order(ByteOrder.BIG_ENDIAN);
        body.put(entry.type() == Memtable.EntryType.VALUE ? VALUE_CODE : TOMBSTONE_CODE)
                .putLong(entry.sequenceNumber())
                .putInt(keyBytes.length)
                .putInt(valueBytes.length)
                .put(keyBytes)
                .put(valueBytes);
        byte[] bodyBytes = body.array();
        ByteBuffer record = ByteBuffer.allocate(Integer.BYTES + recordLength).order(ByteOrder.BIG_ENDIAN);
        record.putInt(recordLength)
                .put(bodyBytes)
                .putInt(checksum(bodyBytes, 0, bodyBytes.length))
                .flip();
        writeFully(output, record);
        return Integer.BYTES + recordLength;
    }

    private static void writeFully(FileChannel output, ByteBuffer source) throws IOException {
        while (source.hasRemaining()) {
            int bytesWritten = output.write(source);
            if (bytesWritten <= 0) {
                throw new IOException("Unable to make progress writing SSTable");
            }
        }
    }

    private static void readFully(FileChannel input, ByteBuffer target, long position) throws IOException {
        while (target.hasRemaining()) {
            int bytesRead = input.read(target, position);
            if (bytesRead < 0) {
                throw new EOFException("Unexpected end of SSTable file");
            }
            if (bytesRead == 0) {
                throw new IOException("Unable to make progress reading SSTable");
            }
            position += bytesRead;
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("SSTable is closed");
        }
    }

    private static String decodeUtf8(byte[] bytes, long offset) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new IOException("Invalid UTF-8 in SSTable record at offset " + offset, e);
        }
    }

    private static int checksum(byte[] bytes, int offset, int length) {
        CRC32 crc32 = new CRC32();
        crc32.update(bytes, offset, length);
        return (int) crc32.getValue();
    }

    public record Record(String key, Memtable.Entry entry) {
    }

    public record LookupDetails(
            Optional<Memtable.Entry> entry,
            Optional<Boolean> bloomFilterMayContain,
            boolean sparseIndexAvailable,
            boolean sparseIndexUsed,
            Optional<SparseIndex.Entry> startingIndexEntry,
            long startingOffset,
            long recordsScanned) {
    }

    public static final class RecordCursor {
        private final SSTable table;
        private long offset = HEADER_SIZE;
        private int recordsRead;

        private RecordCursor(SSTable table) {
            this.table = table;
        }

        public synchronized Record next() throws IOException {
            synchronized (table) {
                table.ensureOpen();
                if (recordsRead >= table.recordCount) {
                    return null;
                }
                DecodedRecord record = table.readRecord(offset);
                offset = record.nextOffset();
                recordsRead++;
                return new Record(record.key(), record.entry());
            }
        }
    }

    private record DecodedRecord(String key, Memtable.Entry entry, long nextOffset) {
    }
}
