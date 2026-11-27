package com.geniee.lsmtree.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DatabaseBenchmarkTest {
    @TempDir
    Path tempDir;

    @Test
    void workloadSequenceAndValuesAreRepeatableAcrossAdapters() {
        BenchmarkWorkload.Iterator first = BenchmarkWorkload.iterator(42, 100, 32, 50);
        BenchmarkWorkload.Iterator second = BenchmarkWorkload.iterator(42, 100, 32, 50);

        for (int i = 0; i < 1_000; i++) {
            BenchmarkWorkload.Operation firstOperation = first.next();
            BenchmarkWorkload.Operation secondOperation = second.next();
            assertEquals(firstOperation, secondOperation);
            assertTrue(firstOperation.keyIndex() >= 0 && firstOperation.keyIndex() < 100);
            if (firstOperation.put()) {
                assertEquals(32, firstOperation.value().getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
            }
        }
    }

    @Test
    void percentilesUseNearestRankAndMedianHandlesOddAndEvenRunCounts() {
        LatencySampler sampler = new LatencySampler(7);
        sampler.add(4_000);
        sampler.add(1_000);
        sampler.add(3_000);
        sampler.add(2_000);

        assertEquals(2.0, sampler.percentileMicros(0.50));
        assertEquals(4.0, sampler.percentileMicros(0.99));
        assertEquals(5.0, DatabaseBenchmark.median(new double[] {1.0, 3.0, 7.0, 9.0}));
        assertEquals(3.0, DatabaseBenchmark.median(new double[] {1.0, 3.0, 7.0}));
    }

    @Test
    void latencySamplingRemainsBoundedForLongRuns() {
        LatencySampler sampler = new LatencySampler(11);
        for (int i = 0; i < LatencySampler.SAMPLE_CAPACITY + 1_000; i++) {
            sampler.add(i);
        }

        assertEquals(LatencySampler.SAMPLE_CAPACITY, sampler.sampleCount());
        assertTrue(sampler.percentileMicros(0.99) >= 0.0);
    }

    @Test
    void acceptsMillionOperationAndHundredThousandKeyConfigurations() {
        DatabaseBenchmark.Config config = DatabaseBenchmark.Config.parse(new String[] {
            "--operations", "1000000",
            "--dataset-size", "100000",
            "--runs", "3",
            "--workload", "write-heavy",
            "--backend", "both"
        });

        assertEquals(1_000_000, config.operations());
        assertEquals(100_000, config.datasetSize());
        assertEquals(List.of(DatabaseBenchmark.Workload.WRITE_HEAVY), config.workloads());
        assertEquals(List.of("lsm", "rocksdb"), config.adapters());
    }

    @Test
    void benchmarkRunsConfiguredOperationsAndWritesAllRunResultsToCsv() throws Exception {
        Path csv = tempDir.resolve("results.csv");
        DatabaseBenchmark.main(new String[] {
            "--operations", "5",
            "--dataset-size", "2",
            "--seed", "42",
            "--runs", "3",
            "--warmup", "2",
            "--value-size", "24",
            "--backend", "lsm",
            "--database-root", tempDir.resolve("databases").toString(),
            "--csv", csv.toString()
        });

        List<String> lines = Files.readAllLines(csv);
        assertEquals(10, lines.size());
        assertEquals(27, lines.get(0).split(",", -1).length);
        for (String line : lines.subList(1, lines.size())) {
            String[] columns = line.split(",", -1);
            assertEquals(27, columns.length);
            assertEquals("5", columns[2]);
            assertEquals("5", columns[3]);
            assertEquals("2", columns[4]);
        }
    }
}
