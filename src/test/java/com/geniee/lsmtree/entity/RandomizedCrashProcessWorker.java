package com.geniee.lsmtree.entity;

import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

/** Child process for the randomized, parent-terminated crash test. */
public final class RandomizedCrashProcessWorker {
    private RandomizedCrashProcessWorker() {
    }

    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]);
        long seed = Long.parseLong(args[1]);
        Random random = new Random(seed);
        Set<String> knownKeys = new HashSet<>();
        try (DB db = DB.open(directory.toString(), 8 * 1024);
                PrintWriter output = new PrintWriter(
                        new OutputStreamWriter(System.out, StandardCharsets.UTF_8), true)) {
            output.println("READY");
            long sequence = 0;
            String initialKey = "crash-key-initial";
            String initialValue = value(seed, sequence);
            begin(output, sequence + 1, "PUT", initialKey, initialValue);
            db.put(initialKey, initialValue);
            knownKeys.add(initialKey);
            acknowledge(output, ++sequence, "PUT", initialKey, initialValue);
            begin(output, sequence + 1, "GET", initialKey, null);
            db.get(initialKey);
            acknowledge(output, ++sequence, "GET", initialKey, null);
            String updateValue = value(seed, sequence);
            begin(output, sequence + 1, "UPDATE", initialKey, updateValue);
            db.put(initialKey, updateValue);
            acknowledge(output, ++sequence, "UPDATE", initialKey, updateValue);
            begin(output, sequence + 1, "DELETE", initialKey, null);
            db.delete(initialKey);
            knownKeys.remove(initialKey);
            acknowledge(output, ++sequence, "DELETE", initialKey, null);
            begin(output, sequence + 1, "FLUSH", null, null);
            db.flush();
            acknowledge(output, ++sequence, "FLUSH", null, null);
            begin(output, sequence + 1, "COMPACT", null, null);
            db.compact();
            acknowledge(output, ++sequence, "COMPACT", null, null);

            long workloadOperations = 0;
            while (true) {
                int choice = random.nextInt(100);
                String key = "crash-key-" + random.nextInt(512);
                if (choice < 55) {
                    boolean update = knownKeys.contains(key);
                    String value = value(seed, sequence);
                    begin(output, sequence + 1, update ? "UPDATE" : "PUT", key, value);
                    db.put(key, value);
                    knownKeys.add(key);
                    acknowledge(output, ++sequence, update ? "UPDATE" : "PUT", key, value);
                } else if (choice < 75) {
                    begin(output, sequence + 1, "DELETE", key, null);
                    db.delete(key);
                    knownKeys.remove(key);
                    acknowledge(output, ++sequence, "DELETE", key, null);
                } else if (choice < 92) {
                    begin(output, sequence + 1, "GET", key, null);
                    db.get(key);
                    acknowledge(output, ++sequence, "GET", key, null);
                } else if (choice < 96) {
                    begin(output, sequence + 1, "FLUSH", null, null);
                    db.flush();
                    acknowledge(output, ++sequence, "FLUSH", null, null);
                } else {
                    begin(output, sequence + 1, "COMPACT", null, null);
                    db.compact();
                    acknowledge(output, ++sequence, "COMPACT", null, null);
                }

                workloadOperations++;
                if (workloadOperations % 32 == 0) {
                    begin(output, sequence + 1, "FLUSH", null, null);
                    db.flush();
                    acknowledge(output, ++sequence, "FLUSH", null, null);
                }
                if (workloadOperations % 64 == 0) {
                    begin(output, sequence + 1, "COMPACT", null, null);
                    db.compact();
                    acknowledge(output, ++sequence, "COMPACT", null, null);
                }
            }
        }
    }

    private static String value(long seed, long sequence) {
        return "value-" + Long.toUnsignedString(seed, 16) + "-" + sequence + "-xxxxxxxxxxxxxxxx";
    }

    private static void acknowledge(
            PrintWriter output, long sequence, String operation, String key, String value) {
        writeProtocolLine(output, "ACK", sequence, operation, key, value);
    }

    private static void begin(
            PrintWriter output, long sequence, String operation, String key, String value) {
        writeProtocolLine(output, "BEGIN", sequence, operation, key, value);
    }

    private static void writeProtocolLine(
            PrintWriter output, String messageType, long sequence, String operation, String key, String value) {
        output.print(messageType);
        output.print('\t');
        output.print(sequence);
        output.print('\t');
        output.print(operation);
        output.print('\t');
        output.print(encode(key));
        output.print('\t');
        output.println(encode(value));
    }

    private static String encode(String value) {
        return value == null
                ? "-"
                : Base64.getUrlEncoder().withoutPadding()
                        .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
