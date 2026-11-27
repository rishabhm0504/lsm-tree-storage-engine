# LSM-Tree Key-Value Database

A standalone Java 17 Maven project implementing a local persistent string key-value store using a WAL, sorted memtable, immutable SSTables, sparse indexes, Bloom filters, and manual compaction.

## Features

- Checksummed, sequenced WAL; DB writes force the WAL before successful return.
- Sorted memtable with tombstones and size-triggered/manual flush.
- SSTable persistence, sparse-index and Bloom-filter sidecars.
- Recovery, single-owner directory locking, serialized thread-safe DB operations.
- Manual compaction, CLI status, and GET lookup tracing.

This is a storage library with Java API, CLI, and benchmark clients, not a Spring Boot web application. It has no REST endpoint and does not expose database operations over HTTP. It is not a production database: WAL files are not truncated, compaction is synchronous/manual, and physical power-loss durability is not guaranteed.

## Build and test

Requires JDK 17. From PowerShell:

```powershell
.\mvnw.cmd clean test
.\mvnw.cmd package
```

Or, with Maven installed:

```powershell
mvn test
```

## Run the CLI

PowerShell:

```powershell
java -cp target\classes com.geniee.lsmtree.cli.DatabaseCli .\data
```

Git Bash (use forward slashes):

```bash
java -cp target/classes com.geniee.lsmtree.cli.DatabaseCli ./data
```

Commands: `PUT <key> <value...>`, `GET <key>`, `DELETE <key>`, `FLUSH`, `COMPACT`, `STATUS`, `TRACE GET <key>`, `HELP`, `EXIT`. Keys are single tokens; PUT values may contain spaces.

## Benchmark

The benchmark defaults to 100,000 measured operations over 100,000 unique keys,
three measured runs per workload, and 1,000 warm-up operations. Initialization,
warm-up, warm-up flush, measured operations, and final flush are reported
separately. Throughput is the median across runs. Average latency uses every
measured operation; p50 and p99 use a deterministic-seed uniform reservoir of
up to 50,000 samples (exact for runs of 50,000 operations or fewer).

Run the LSM implementation using its defaults:

```powershell
.\mvnw.cmd compile
java -cp target\classes com.geniee.lsmtree.benchmark.DatabaseBenchmark
```

Choose a workload size and output paths explicitly:

```powershell
java -cp target\classes com.geniee.lsmtree.benchmark.DatabaseBenchmark `
  --operations 100000 --dataset-size 100000 --seed 42 --runs 3 --warmup 1000 `
  --value-size 100 --workload all --backend lsm `
  --database-root .\benchmark-data --csv .\benchmark-results.csv
```

Workloads are write-heavy (95% PUT / 5% GET), mixed (50% / 50%), and read-heavy
(5% / 95%). The identical deterministic operation generator is used by both
adapters. CSV rows preserve every measured run and its actual operation count.
The benchmark appends rows to the selected CSV path.
The previously recorded 1,000-operation/100-key rates (1,751 / 2,688 /
8,504 ops/s) are historical illustrative numbers without raw per-run data; the
new pilot methodology and results are documented in the technical report.
A new 100,000-operation / 100,000-key write-heavy run measured median
throughput of 2,857 ops/s for this DB and 3,254 ops/s for RocksDB on the
recorded local environment. These are configuration-specific results; the
report and [pilot CSV](benchmark-pilot-results.csv),
[100k write-heavy CSV](benchmark-scale-write-heavy.csv), and
[crash-trial CSV](crash-test-results.csv) contain run-level evidence and
limitations.

The optional RocksDB JNI baseline uses `rocksdbjni` 10.4.2, kept in an opt-in
Maven profile and outside the LSM implementation:

```powershell
.\mvnw.cmd -Procksdb-benchmark `
  '-Dexec.args=--operations 100000 --dataset-size 100000 --seed 42 --runs 3 --warmup 1000 --value-size 100 --workload all --backend both --database-root target/benchmark-data --csv target/benchmark-results.csv' `
  compile exec:java
```

Both adapters use synchronous writes: our DB forces the WAL for every successful
PUT; RocksDB uses `WriteOptions.sync=true`. They are comparable durability
settings, not byte-for-byte identical implementations. RocksDB keeps default
settings apart from synchronous writes: the inspected JNI defaults use Snappy
compression, a 64 MiB write buffer, and two maximum write buffers, with no
custom table format or block-cache size supplied by the adapter. LSM-tree uses
its configured memtable/SSTable settings.
Directory-size totals are not directly comparable because our WAL is not
truncated and RocksDB removes flushed WAL files.

## Randomized crash-recovery test

The parent-controlled child-JVM crash test is deliberately excluded from the
normal fast test suite. Run it explicitly with:

```powershell
.\mvnw.cmd -Pcrash-tests '-Dcrash.trials=5' `
  '-Dcrash.runtimeMillis=2000' '-Dcrash.seed=92001' verify
```

For the recorded three-trial run, use
`.\mvnw.cmd -Pcrash-tests '-Dcrash.trials=3' '-Dcrash.runtimeMillis=1000' '-Dcrash.seed=92001' verify`.
Each child acknowledges an operation only after its DB call succeeds; the
parent journals received acknowledgments outside the database directory and
checks the final acknowledged key state after a forcible termination. A
`BEGIN` without a received acknowledgment is not counted as acknowledged; the
test allows the possible in-flight mutation outcome. Test run summaries are
written beneath `target/crash-test-evidence` and the final run is retained in
[crash-test-results.csv](crash-test-results.csv). Successful trials remove
their temporary database directories; failed trials retain logs and
reproduction details. Random termination provides evidence of robustness but
does not prove every internal crash point was exercised.

## Documentation

- [Benchmark and crash-recovery report](docs/PROJECT_REPORT.md)
- [Complete technical report and learning guide](doc.md)
- [Architecture diagrams and component reference](docs/ARCHITECTURE.md)
