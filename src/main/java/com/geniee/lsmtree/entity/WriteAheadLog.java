package com.geniee.lsmtree.entity;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * Append-only operation log.
 *
 * <p>All multi-byte values use big-endian byte order. A record is laid out as:
 * magic (4 bytes), record length (4 bytes), header CRC32 (4 bytes), sequence
 * number (8 bytes), operation (1 byte: 1=PUT, 2=DELETE), key length (4 bytes),
 * value length (4 bytes), UTF-8 key, UTF-8 value for PUT, and record CRC32
 * (4 bytes). Record length counts bytes from sequence number through record
 * CRC32. The header checksum covers magic and record length; the record
 * checksum covers the sequence number through the value.
 *
 * <p>Appending does not force data to stable storage. Call {@link #force()} to
 * request that the operating system flush WAL data and metadata. Database
 * writes call {@code force()} before returning successfully.
 *
 * <p>Recovery truncates only an incomplete trailing record. A complete record
 * with invalid framing, sequence, encoding, or checksum fails open rather than
 * being silently skipped.
 */
public final class WriteAheadLog implements AutoCloseable {
    public static final String FILE_NAME = "wal.log";

    private static final int MAGIC = 0x57414C31;
    private static final int HEADER_SIZE = 12;
    private static final int CHECKSUM_SIZE = 4;
    private static final int FIXED_BODY_SIZE = Long.BYTES + Byte.BYTES + 2 * Integer.BYTES;
    private static final int MIN_RECORD_LENGTH = FIXED_BODY_SIZE + CHECKSUM_SIZE;
    private static final int MAX_RECORD_LENGTH = 64 * 1024 * 1024;
    private static final byte PUT_CODE = 1;
    private static final byte DELETE_CODE = 2;

    private final FileChannel channel;
    private final FileLock fileLock;
    private final List<Entry> entries = new ArrayList<>();
    private long nextSequenceNumber = 1;
    private boolean failed;
    private boolean closed;

    private WriteAheadLog(FileChannel channel, FileLock fileLock) {
        this.channel = channel;
        this.fileLock = fileLock;
    }

    public static WriteAheadLog open(Path path) throws IOException {
        if (path == null) {
            throw new IllegalArgumentException("WAL path must not be null");
        }

        FileChannel channel = FileChannel.open(
                path,
                StandardOpenOption.CREATE,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE);
        FileLock fileLock;
        try {
            fileLock = channel.tryLock();
            if (fileLock == null) {
                throw new IOException("WAL is already open for writing: " + path);
            }
        } catch (OverlappingFileLockException e) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw new IOException("WAL is already open for writing: " + path, e);
        } catch (IOException | RuntimeException e) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }

        WriteAheadLog wal = new WriteAheadLog(channel, fileLock);
        try {
            wal.recover();
            return wal;
        } catch (IOException | RuntimeException e) {
            try {
                fileLock.release();
            } catch (IOException releaseFailure) {
                e.addSuppressed(releaseFailure);
            }
            try {
                channel.close();
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    public synchronized long appendPut(String key, String value) throws IOException {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(value, "value");
        return append(PUT_CODE, key, value);
    }

    public synchronized long appendDelete(String key) throws IOException {
        ensureOpen();
        Objects.requireNonNull(key, "key");
        return append(DELETE_CODE, key, "");
    }

    public synchronized List<Entry> replay() throws IOException {
        ensureOpen();
        return List.copyOf(entries);
    }

    synchronized void advanceSequenceNumberPast(long checkpointSequenceNumber) throws IOException {
        ensureOpen();
        if (checkpointSequenceNumber < 0) {
            throw new IllegalArgumentException("Sequence checkpoint must not be negative");
        }
        if (checkpointSequenceNumber == Long.MAX_VALUE) {
            nextSequenceNumber = 0;
        } else if (nextSequenceNumber != 0
                && nextSequenceNumber <= checkpointSequenceNumber) {
            nextSequenceNumber = checkpointSequenceNumber + 1;
        }
    }

    public synchronized void force() throws IOException {
        ensureOpen();
        channel.force(true);
    }

    public synchronized long sizeBytes() throws IOException {
        ensureOpen();
        return channel.size();
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            IOException failure = null;
            try {
                fileLock.release();
            } catch (IOException e) {
                failure = e;
            }
            try {
                channel.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
            closed = true;
            if (failure != null) {
                throw failure;
            }
        }
    }

    private long append(byte operation, String key, String value) throws IOException {
        if (nextSequenceNumber == 0 || nextSequenceNumber == Long.MAX_VALUE) {
            throw new IOException("WAL sequence number space is exhausted");
        }

        byte[] keyBytes = key.getBytes(StandardCharsets.UTF_8);
        byte[] valueBytes = operation == PUT_CODE ? value.getBytes(StandardCharsets.UTF_8) : new byte[0];
        long recordLengthLong = (long) FIXED_BODY_SIZE + keyBytes.length + valueBytes.length + CHECKSUM_SIZE;
        if (recordLengthLong > MAX_RECORD_LENGTH) {
            throw new IOException("WAL record exceeds the maximum supported size");
        }
        int recordLength = (int) recordLengthLong;

        ByteBuffer body = ByteBuffer.allocate(FIXED_BODY_SIZE + keyBytes.length + valueBytes.length)
                .order(ByteOrder.BIG_ENDIAN);
        body.putLong(nextSequenceNumber)
                .put(operation)
                .putInt(keyBytes.length)
                .putInt(valueBytes.length)
                .put(keyBytes)
                .put(valueBytes);
        byte[] bodyBytes = body.array();

        ByteBuffer headerPrefix = ByteBuffer.allocate(2 * Integer.BYTES).order(ByteOrder.BIG_ENDIAN);
        headerPrefix.putInt(MAGIC).putInt(recordLength);
        byte[] headerBytes = headerPrefix.array();

        ByteBuffer record = ByteBuffer.allocate(HEADER_SIZE + recordLength).order(ByteOrder.BIG_ENDIAN);
        record.put(headerBytes)
                .putInt(checksum(headerBytes, 0, headerBytes.length))
                .put(bodyBytes)
                .putInt(checksum(bodyBytes, 0, bodyBytes.length))
                .flip();

        long recordStart = channel.size();
        try {
            writeFully(record, recordStart);
        } catch (IOException writeFailure) {
            try {
                channel.truncate(recordStart);
            } catch (IOException truncateFailure) {
                writeFailure.addSuppressed(truncateFailure);
                failed = true;
            }
            throw writeFailure;
        }

        long sequenceNumber = nextSequenceNumber;
        entries.add(new Entry(
                sequenceNumber,
                operation == PUT_CODE ? Operation.PUT : Operation.DELETE,
                key,
                operation == PUT_CODE ? value : null));
        nextSequenceNumber++;
        return sequenceNumber;
    }

    private void recover() throws IOException {
        long fileSize = channel.size();
        long offset = 0;
        long previousSequenceNumber = 0;
        boolean truncated = false;

        while (offset < fileSize) {
            long remaining = fileSize - offset;
            if (remaining < HEADER_SIZE) {
                channel.truncate(offset);
                truncated = true;
                break;
            }

            ByteBuffer header = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN);
            readFully(header, offset);
            header.flip();
            int magic = header.getInt();
            int recordLength = header.getInt();
            int headerChecksum = header.getInt();

            if (magic != MAGIC) {
                throw new IOException("Invalid WAL record magic at offset " + offset);
            }
            ByteBuffer headerPrefix = ByteBuffer.allocate(2 * Integer.BYTES).order(ByteOrder.BIG_ENDIAN);
            headerPrefix.putInt(magic).putInt(recordLength);
            if (headerChecksum != checksum(headerPrefix.array(), 0, headerPrefix.capacity())) {
                throw new IOException("WAL header checksum mismatch at offset " + offset);
            }
            if (recordLength < MIN_RECORD_LENGTH || recordLength > MAX_RECORD_LENGTH) {
                throw new IOException("Invalid WAL record length at offset " + offset);
            }

            long recordEnd = offset + HEADER_SIZE + (long) recordLength;
            if (recordEnd > fileSize) {
                channel.truncate(offset);
                truncated = true;
                break;
            }

            byte[] recordBytes = new byte[recordLength];
            readFully(ByteBuffer.wrap(recordBytes), offset + HEADER_SIZE);
            int bodyLength = recordLength - CHECKSUM_SIZE;
            int storedChecksum = ByteBuffer.wrap(recordBytes, bodyLength, CHECKSUM_SIZE)
                    .order(ByteOrder.BIG_ENDIAN)
                    .getInt();
            if (storedChecksum != checksum(recordBytes, 0, bodyLength)) {
                throw new IOException("WAL record checksum mismatch at offset " + offset);
            }

            Entry entry = decodeEntry(recordBytes, bodyLength, offset);
            if (entry.sequenceNumber() <= previousSequenceNumber) {
                throw new IOException("WAL sequence numbers are not strictly increasing at offset " + offset);
            }
            entries.add(entry);
            previousSequenceNumber = entry.sequenceNumber();
            nextSequenceNumber = previousSequenceNumber == Long.MAX_VALUE
                    ? 0
                    : previousSequenceNumber + 1;
            offset = recordEnd;
        }
        if (truncated) {
            channel.force(true);
        }
    }

    private Entry decodeEntry(byte[] recordBytes, int bodyLength, long offset) throws IOException {
        ByteBuffer body = ByteBuffer.wrap(recordBytes, 0, bodyLength).order(ByteOrder.BIG_ENDIAN);
        long sequenceNumber = body.getLong();
        byte operation = body.get();
        int keyLength = body.getInt();
        int valueLength = body.getInt();

        if (sequenceNumber <= 0) {
            throw new IOException("Invalid WAL sequence number at offset " + offset);
        }
        if (operation != PUT_CODE && operation != DELETE_CODE) {
            throw new IOException("Invalid WAL operation type at offset " + offset);
        }
        if (keyLength < 0 || valueLength < 0) {
            throw new IOException("Negative WAL key or value length at offset " + offset);
        }
        if (operation == DELETE_CODE && valueLength != 0) {
            throw new IOException("DELETE WAL records must not contain a value at offset " + offset);
        }
        if ((long) FIXED_BODY_SIZE + keyLength + valueLength != bodyLength) {
            throw new IOException("WAL key or value length does not match record framing at offset " + offset);
        }

        byte[] keyBytes = new byte[keyLength];
        byte[] valueBytes = new byte[valueLength];
        body.get(keyBytes).get(valueBytes);
        String key = decodeUtf8(keyBytes, offset);
        String value = operation == PUT_CODE ? decodeUtf8(valueBytes, offset) : null;
        return new Entry(
                sequenceNumber,
                operation == PUT_CODE ? Operation.PUT : Operation.DELETE,
                key,
                value);
    }

    private static String decodeUtf8(byte[] bytes, long offset) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new IOException("Invalid UTF-8 in WAL record at offset " + offset, e);
        }
    }

    private void readFully(ByteBuffer target, long position) throws IOException {
        while (target.hasRemaining()) {
            int bytesRead = channel.read(target, position);
            if (bytesRead < 0) {
                throw new EOFException("Unexpected end of WAL file");
            }
            if (bytesRead == 0) {
                throw new IOException("Unable to make progress reading WAL file");
            }
            position += bytesRead;
        }
    }

    private void writeFully(ByteBuffer source, long position) throws IOException {
        while (source.hasRemaining()) {
            int bytesWritten = channel.write(source, position);
            if (bytesWritten <= 0) {
                throw new IOException("Unable to make progress writing WAL file");
            }
            position += bytesWritten;
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("WAL is closed");
        }
        if (failed) {
            throw new IOException("WAL is unusable after a failed append rollback");
        }
    }

    private static int checksum(byte[] bytes, int offset, int length) {
        CRC32 crc32 = new CRC32();
        crc32.update(bytes, offset, length);
        return (int) crc32.getValue();
    }

    public enum Operation {
        PUT,
        DELETE
    }

    public record Entry(long sequenceNumber, Operation operation, String key, String value) {
    }
}
