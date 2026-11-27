package com.geniee.lsmtree.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.geniee.lsmtree.entity.DB;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DatabaseCliTest {
    @TempDir
    Path tempDir;

    @Test
    void cliRunsCommandsTracesFlushesCompactsAndReopensDatabase() throws IOException {
        Path databaseDirectory = tempDir.resolve("cli-database");
        String commands = String.join(
                System.lineSeparator(),
                "PUT fruit red delicious",
                "GET fruit",
                "STATUS",
                "FLUSH",
                "TRACE GET fruit",
                "PUT fruit green",
                "FLUSH",
                "COMPACT",
                "GET fruit",
                "DELETE fruit",
                "GET fruit",
                "EXIT",
                "");
        StringWriter captured = new StringWriter();

        DatabaseCli.run(
                databaseDirectory,
                new BufferedReader(new StringReader(commands)),
                new PrintWriter(captured, true));

        String output = captured.toString();
        assertTrue(output.contains("fruit = red delicious"));
        assertTrue(output.contains("Memtable entries: 1"));
        assertTrue(output.contains("SSTable 1:"));
        assertTrue(output.contains("Bloom filter: possibly present"));
        assertTrue(output.contains("Sparse index: floor key fruit"));
        assertTrue(output.contains("OK FLUSH"));
        assertTrue(output.contains("OK COMPACT"));
        assertTrue(output.contains("fruit = green"));
        assertTrue(output.contains("NOT FOUND fruit"));
        assertTrue(output.contains("Goodbye."));

        try (DB reopened = DB.open(databaseDirectory.toString())) {
            assertTrue(reopened.get("fruit").isEmpty());
            assertEquals(1, reopened.status().memtableEntryCount());
        }
    }

    @Test
    void cliReportsInvalidCommandsAndContinues() throws IOException {
        StringWriter captured = new StringWriter();
        DatabaseCli.run(
                tempDir.resolve("cli-errors"),
                new BufferedReader(new StringReader("UNKNOWN\nGET\nEXIT\n")),
                new PrintWriter(captured, true));

        String output = captured.toString();
        assertTrue(output.contains("Error: Unknown command."));
        assertTrue(output.contains("Error: Usage: GET <key>"));
        assertTrue(output.contains("Goodbye."));
    }
}
