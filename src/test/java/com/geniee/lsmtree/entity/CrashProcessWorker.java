package com.geniee.lsmtree.entity;

import java.nio.file.Path;

public final class CrashProcessWorker {
    private static final int CRASH_EXIT_CODE = 73;

    private CrashProcessWorker() {
    }

    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]);
        switch (args[1]) {
            case "wal" -> crashAfterWalWrites(directory);
            case "flush" -> crashAfterFlush(directory);
            case "compaction" -> crashAfterCompaction(directory);
            default -> throw new IllegalArgumentException("Unknown crash scenario: " + args[1]);
        }
    }

    private static void crashAfterWalWrites(Path directory) throws Exception {
        DB db = DB.open(directory.toString(), 10_000_000);
        db.put("recovered", "value");
        db.put("deleted", "old");
        db.delete("deleted");
        Runtime.getRuntime().halt(CRASH_EXIT_CODE);
    }

    private static void crashAfterFlush(Path directory) throws Exception {
        DB db = DB.open(directory.toString(), 1);
        db.put("flushed", "value");
        Runtime.getRuntime().halt(CRASH_EXIT_CODE);
    }

    private static void crashAfterCompaction(Path directory) throws Exception {
        DB db = DB.open(directory.toString(), 1);
        db.put("deleted", "old");
        db.delete("deleted");
        db.put("retained", "old");
        db.put("retained", "new");
        db.compact();
        Runtime.getRuntime().halt(CRASH_EXIT_CODE);
    }
}
