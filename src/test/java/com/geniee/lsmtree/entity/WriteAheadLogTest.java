package com.geniee.lsmtree.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WriteAheadLogTest {
    @TempDir
    Path tempDir;

    @Test
    void openCreatesNewWalFile() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);

        try (WriteAheadLog ignored = WriteAheadLog.open(walPath)) {
            assertTrue(Files.isRegularFile(walPath));
            assertEquals(0, Files.size(walPath));
        }
    }

    @Test
    void appendsAndReplaysPutRecord() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);

        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            assertEquals(1, wal.appendPut("name", "Rishabh"));
            assertEquals(
                    List.of(new WriteAheadLog.Entry(1, WriteAheadLog.Operation.PUT, "name", "Rishabh")),
                    wal.replay());
        }
    }

    @Test
    void appendsAndReplaysDeleteRecordWithoutValue() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);

        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            assertEquals(1, wal.appendDelete("age"));
            assertEquals(
                    List.of(new WriteAheadLog.Entry(1, WriteAheadLog.Operation.DELETE, "age", null)),
                    wal.replay());
        }
    }

    @Test
    void assignsIncreasingSequenceNumbers() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);

        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            wal.appendPut("name", "Rishabh");
            wal.appendPut("age", "20");
            wal.appendDelete("age");

            assertEquals(
                    List.of(1L, 2L, 3L),
                    wal.replay().stream().map(WriteAheadLog.Entry::sequenceNumber).toList());
        }
    }

    @Test
    void reopeningPreservesExistingRecords() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);
        WriteAheadLog.Entry first = new WriteAheadLog.Entry(
                1, WriteAheadLog.Operation.PUT, "name", "Rishabh");

        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            wal.appendPut("name", "Rishabh");
        }

        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            assertEquals(List.of(first), wal.replay());
        }
    }

    @Test
    void reopeningContinuesSequenceAndReplaysNewRecords() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);
        WriteAheadLog.Entry first = new WriteAheadLog.Entry(
                1, WriteAheadLog.Operation.PUT, "name", "Rishabh");
        WriteAheadLog.Entry second = new WriteAheadLog.Entry(
                2, WriteAheadLog.Operation.DELETE, "age", null);

        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            wal.appendPut("name", "Rishabh");
        }

        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            assertEquals(2, wal.appendDelete("age"));
            assertEquals(List.of(first, second), wal.replay());
        }
    }

    @Test
    void detectsRecordChecksumMismatch() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);
        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            wal.appendPut("key", "value");
        }

        byte[] bytes = Files.readAllBytes(walPath);
        bytes[bytes.length - 1] ^= 0x01;
        Files.write(walPath, bytes);

        assertThrows(IOException.class, () -> WriteAheadLog.open(walPath));
    }

    @Test
    void detectsInvalidOperationType() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);
        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            wal.appendPut("k", "v");
        }

        byte[] bytes = Files.readAllBytes(walPath);
        ByteBuffer.wrap(bytes).put(HEADER_SIZE + Long.BYTES, (byte) 99);
        updateRecordChecksum(bytes);
        Files.write(walPath, bytes);

        assertThrows(IOException.class, () -> WriteAheadLog.open(walPath));
    }

    @Test
    void detectsInvalidRecordLengths() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);
        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            wal.appendPut("k", "v");
        }

        byte[] bytes = Files.readAllBytes(walPath);
        ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
                .putInt(HEADER_SIZE + Long.BYTES + Byte.BYTES, -1);
        updateRecordChecksum(bytes);
        Files.write(walPath, bytes);

        assertThrows(IOException.class, () -> WriteAheadLog.open(walPath));
    }

    @Test
    void truncatesIncompleteTrailingRecordAndKeepsPriorRecords() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);
        long firstRecordEnd;

        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            wal.appendPut("first", "value");
            firstRecordEnd = Files.size(walPath);
            wal.appendPut("incomplete", "value");
        }

        try (FileChannel channel = FileChannel.open(walPath, StandardOpenOption.WRITE)) {
            channel.truncate(Files.size(walPath) - 2);
        }

        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            assertEquals(
                    List.of(new WriteAheadLog.Entry(1, WriteAheadLog.Operation.PUT, "first", "value")),
                    wal.replay());
            assertEquals(firstRecordEnd, Files.size(walPath));
            assertEquals(2, wal.appendPut("second", "value"));
        }
    }

    @Test
    void closeReleasesFileAndRejectsFurtherOperations() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);
        WriteAheadLog wal = WriteAheadLog.open(walPath);
        wal.close();

        assertThrows(IOException.class, () -> wal.appendPut("key", "value"));
        Files.move(walPath, tempDir.resolve("closed-wal.log"));
    }

    @Test
    void forceFlushesWalWithoutClosingIt() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);

        try (WriteAheadLog wal = WriteAheadLog.open(walPath)) {
            wal.appendPut("key", "value");
            wal.force();
            assertEquals(1, wal.replay().size());
        }
    }

    @Test
    void preventsTwoSimultaneousWritersFromOpeningTheSameWal() throws IOException {
        Path walPath = tempDir.resolve(WriteAheadLog.FILE_NAME);
        WriteAheadLog first = WriteAheadLog.open(walPath);

        assertThrows(IOException.class, () -> WriteAheadLog.open(walPath));
        first.close();

        try (WriteAheadLog reopened = WriteAheadLog.open(walPath)) {
            assertEquals(0, reopened.replay().size());
        }
    }

    private static void updateRecordChecksum(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        int recordLength = buffer.getInt(Integer.BYTES);
        int bodyLength = recordLength - Integer.BYTES;
        CRC32 checksum = new CRC32();
        checksum.update(bytes, HEADER_SIZE, bodyLength);
        buffer.putInt(HEADER_SIZE + bodyLength, (int) checksum.getValue());
    }

    private static final int HEADER_SIZE = 12;
}
