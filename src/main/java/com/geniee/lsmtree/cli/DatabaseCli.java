package com.geniee.lsmtree.cli;

import com.geniee.lsmtree.entity.DB;
import com.geniee.lsmtree.entity.Memtable;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/** Small line-oriented interface to the existing database API. */
public final class DatabaseCli {
    private DatabaseCli() {
    }

    public static void main(String[] args) {
        if (args.length > 1) {
            System.err.println("Usage: DatabaseCli [database-directory]");
            return;
        }

        try {
            Path directory = args.length == 0 ? Path.of("./data") : Path.of(args[0]);
            run(directory, new BufferedReader(new InputStreamReader(System.in)), new PrintWriter(System.out, true));
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("Database error: " + e.getMessage());
        }
    }

    public static void run(Path directory, BufferedReader input, PrintWriter output) throws IOException {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(output, "output");

        try (DB db = DB.open(directory.toString())) {
            output.println("LSM-tree database: " + directory);
            output.println("Type HELP for commands.");
            String line;
            while ((line = input.readLine()) != null) {
                String commandLine = line.trim();
                if (commandLine.isEmpty()) {
                    continue;
                }
                try {
                    if (!execute(db, directory, commandLine, output)) {
                        break;
                    }
                } catch (IllegalArgumentException | IOException e) {
                    output.println("Error: " + e.getMessage());
                }
            }
        }
        output.flush();
    }

    private static boolean execute(DB db, Path directory, String commandLine, PrintWriter output)
            throws IOException {
        String[] parts = commandLine.split("\\s+", 3);
        String command = parts[0].toUpperCase(Locale.ROOT);
        switch (command) {
            case "PUT" -> {
                if (parts.length != 3 || parts[1].isEmpty() || parts[2].isEmpty()) {
                    throw new IllegalArgumentException("Usage: PUT <key> <value...>");
                }
                db.put(parts[1], parts[2]);
                output.println("OK PUT " + parts[1]);
            }
            case "GET" -> {
                requireArgumentCount(parts, 2, "GET <key>");
                Optional<String> value = db.get(parts[1]);
                output.println(value.map(found -> parts[1] + " = " + found)
                        .orElse("NOT FOUND " + parts[1]));
            }
            case "DELETE" -> {
                requireArgumentCount(parts, 2, "DELETE <key>");
                db.delete(parts[1]);
                output.println("OK DELETE " + parts[1]);
            }
            case "FLUSH" -> {
                requireArgumentCount(parts, 1, "FLUSH");
                db.flush();
                output.println("OK FLUSH");
            }
            case "COMPACT" -> {
                requireArgumentCount(parts, 1, "COMPACT");
                db.compact();
                output.println("OK COMPACT");
            }
            case "STATUS" -> {
                requireArgumentCount(parts, 1, "STATUS");
                printStatus(directory, db.status(), output);
            }
            case "TRACE" -> {
                String[] traceParts = commandLine.split("\\s+", 4);
                if (traceParts.length != 3 || !traceParts[1].equalsIgnoreCase("GET")) {
                    throw new IllegalArgumentException("Usage: TRACE GET <key>");
                }
                printTrace(db.traceGet(traceParts[2]), output);
            }
            case "HELP" -> {
                requireArgumentCount(parts, 1, "HELP");
                printHelp(output);
            }
            case "EXIT", "QUIT" -> {
                requireArgumentCount(parts, 1, "EXIT");
                output.println("Goodbye.");
                return false;
            }
            default -> throw new IllegalArgumentException("Unknown command. Type HELP for commands.");
        }
        return true;
    }

    private static void printStatus(Path directory, DB.Status status, PrintWriter output) {
        output.println("Database status");
        output.println("Directory: " + directory);
        output.println("Memtable entries: " + status.memtableEntryCount());
        output.println("Memtable approximate bytes: " + status.memtableApproximateBytes());
        output.println("WAL bytes: " + status.walBytes());
        output.println("SSTables: " + status.sstableCount());
        output.println("SSTable bytes (data and sidecars): " + status.sstableBytes());
        output.println("Last sequence: " + status.lastSequenceNumber());
        output.println("WAL checkpoint: " + status.checkpointSequenceNumber());
    }

    private static void printTrace(DB.LookupTrace trace, PrintWriter output) {
        output.println("TRACE GET " + trace.key());
        printEntry("Memtable", trace.memtableEntry(), output);
        for (DB.SSTableLookup lookup : trace.sstableLookups()) {
            output.println("SSTable " + lookup.sstableId() + ":");
            if (lookup.bloomFilterMayContain().isEmpty()) {
                output.println("  Bloom filter: unavailable; search continued");
            } else if (lookup.bloomFilterMayContain().orElseThrow()) {
                output.println("  Bloom filter: possibly present");
            } else {
                output.println("  Bloom filter: definitely absent; SSTable skipped");
            }

            if (lookup.bloomFilterMayContain().isPresent()
                    && !lookup.bloomFilterMayContain().orElseThrow()) {
                output.println("  Sparse index: not consulted");
            } else if (!lookup.sparseIndexAvailable()) {
                output.println("  Sparse index: unavailable; scan starts at byte " + lookup.startingOffset());
            } else if (lookup.sparseIndexUsed()) {
                var entry = lookup.startingIndexEntry().orElseThrow();
                output.println("  Sparse index: floor key " + entry.key() + " at byte " + entry.offset());
            } else {
                output.println("  Sparse index: no floor entry; scan starts at byte " + lookup.startingOffset());
            }
            output.println("  Records scanned: " + lookup.recordsScanned());
            printEntry("  SSTable result", lookup.entry(), output);
        }
        printEntry("Final result", trace.result(), output);
    }

    private static void printEntry(String label, Optional<Memtable.Entry> entry, PrintWriter output) {
        if (entry.isEmpty()) {
            output.println(label + ": not found");
        } else if (entry.orElseThrow().type() == Memtable.EntryType.TOMBSTONE) {
            output.println(label + ": tombstone");
        } else {
            output.println(label + ": " + entry.orElseThrow().value());
        }
    }

    private static void printHelp(PrintWriter output) {
        output.println("Commands:");
        output.println("  PUT <key> <value...>  Store a value; the value may contain spaces.");
        output.println("  GET <key>             Read a value.");
        output.println("  DELETE <key>          Store a tombstone.");
        output.println("  FLUSH                 Flush the memtable to an SSTable.");
        output.println("  COMPACT               Compact all current SSTables.");
        output.println("  STATUS                Show storage statistics.");
        output.println("  TRACE GET <key>       Show the lookup path and result.");
        output.println("  HELP                  Show this help.");
        output.println("  EXIT                  Close the database and exit.");
        output.println("Keys are single tokens; values are the remainder of the PUT line.");
    }

    private static void requireArgumentCount(String[] parts, int expected, String usage) {
        if (parts.length != expected) {
            throw new IllegalArgumentException("Usage: " + usage);
        }
    }
}
