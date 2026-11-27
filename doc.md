# LSM-Tree Database: Technical Report and Learning Guide

This report describes the implementation currently in this repository. It distinguishes implemented behavior from general storage-engine theory and records test and benchmark evidence without treating a small local run as a production result.

## Evidence and scope

- The implementation inspected is the Java 17-targeted Maven project in `src/main/java`.
- Before removing the unused Spring application-context test, `.\mvnw.cmd -Pcrash-tests '-Dcrash.trials=3' '-Dcrash.runtimeMillis=1000' '-Dcrash.seed=92001' verify` passed 76 Surefire tests and one Failsafe test, including three randomized child-JVM trials. After the standalone Maven cleanup, `.\mvnw.cmd clean test` passed 75 tests and `.\mvnw.cmd package` succeeded under Java 17. The crash profile remains configured but was not rerun during the cleanup.
- New scalable-benchmark records in Chapter 20 were read from the retained run-level CSVs: an 18-run paired pilot and a six-run paired 100,000-operation write-heavy experiment. The older 1,000-operation/100-key result in Chapter 20 remains historical and is not mixed with those measurements.
- The final randomized crash-trial records in Chapter 21 were retained separately. The test terminates a child JVM while its active worker loop is running, but it does not prove which internal instruction or I/O step was interrupted.
- Process termination and file-reopen tests are not physical-power-loss, operating-system-crash, or storage-device-failure tests.
- “SSTable v1 readable” is implemented in the reader, but the current tests do not include a hand-built v1 fixture.

## Chapter 1: Project Overview

### What the project is

This is a persistent, local key-value database written in Java. A caller supplies a string key and string value; the engine stores the latest value and can retrieve it after the process is restarted. Deletes are represented internally as tombstones. The core API is `DB.open(path)`, `put`, `get`, `delete`, `flush`, `compact`, and `close`, implemented in [`DB.java`](src/main/java/com/geniee/lsmtree/entity/DB.java).

A key-value database is useful when an application needs direct lookup by identifier without modeling relational tables, joins, or SQL. This implementation deliberately restricts its data model to strings and one-key operations to make storage fundamentals visible.

### Why an LSM-tree

An LSM-tree organizes updates as a sequence of writes: operations first enter a sequential log and an in-memory sorted structure, then batches are written as immutable sorted files. This is a useful learning design because it makes write ordering, persistence, indexing, version selection, tombstones, and compaction explicit.

The project is an educational engine, not a production alternative to RocksDB, LevelDB, or a relational database. It now has a limited local RocksDB JNI benchmark comparison, but not a broad production-workload evaluation. It has no replication, transactions spanning keys, or network API for database operations.

### Implemented feature summary

| Area | Actual capability |
|---|---|
| Database lifecycle | Creates/reuses a directory; locks it to one DB owner; discovers SSTables and replays WAL. |
| WAL | Append-only, checksummed, sequenced PUT/DELETE log; DB writes force the WAL before returning successfully. |
| Memtable | Synchronized `TreeMap`, current entry per key, approximate memory threshold and immutable snapshot. |
| SSTable | Immutable sorted records, v2 per-record sequence, v1 reader compatibility, CRC32 validation. |
| Lookup metadata | Persisted sparse-index and Bloom-filter sidecars; data remains searchable when sidecars are missing/invalid. |
| Flush/compaction | Synchronous threshold/manual flush and manual compaction; sequence-aware merge and tombstone policy. |
| Reliability | WAL tail truncation, pending SSTable recovery, file locks, process-crash and concurrency tests. |
| Diagnostics | `STATUS` and `TRACE GET`; scan count is measured by records examined. |
| Benchmarking | Sequential seeded write-heavy, mixed, and read-heavy workloads; per-run CSV, bounded latency sampling, and optional RocksDB JNI adapter. |
| Crash testing | Opt-in Failsafe child-JVM workload with parent-owned ACK journal, randomized `destroyForcibly()`, and post-recovery checks. |
| User interface | Java database API, line-oriented CLI, and standalone benchmark client; no web framework or database HTTP endpoint. |

### Intentional scope limits

This is a standalone Java 17 Maven storage engine, not a Spring Boot web application. It is used through its Java API, CLI, and benchmark client; it has no HTTP endpoint. There is no range-scan API, transaction manager, background compaction in the custom engine, WAL rotation/truncation, replication, or key-value HTTP protocol. The benchmark's RocksDB adapter is an optional comparison client, not part of the custom storage engine.

## Chapter 2: High-Level Architecture

### System architecture

```mermaid
flowchart LR
    User[Java caller / CLI] --> DB[DB API]
    Bench[Benchmark] --> Adapter[Benchmark adapter]
    Adapter --> DB
    Adapter -. optional profile .-> RocksDB[RocksDB JNI]
    DB --> WAL[wal.log]
    DB --> MEM[Memtable: TreeMap]
    DB --> SST[SSTable data files]
    SST --> IDX[.idx sparse index]
    SST --> BF[.bf Bloom filter]
    MEM -->|snapshot on flush| SST
    SST -->|sorted cursors| MERGE[Compaction merge]
    MERGE --> SST
    Crash[Crash-test parent] --> Worker[Child JVM worker]
    Worker --> DB
```

### Components and relationships

```mermaid
flowchart TB
    subgraph Database
        API[DB: lifecycle, synchronization, precedence]
        LOG[WriteAheadLog: append, force, replay]
        TABLE[Memtable: key -> Entry]
        FILES[SSTable: data + optional sidecars]
        INDEX[SparseIndex: key -> byte offset]
        FILTER[BloomFilter: key may be present?]
    end
    API --> LOG
    API --> TABLE
    API --> FILES
    FILES --> INDEX
    FILES --> FILTER
    API -->|flush snapshot| FILES
    API -->|merge selected streams| FILES
```

`DB` owns the WAL, memtable, open SSTable objects, sequence/checkpoint state, the database-directory lock, and settings. The WAL records operations. The memtable exposes the newest in-memory entry for a key. Each SSTable owns an open read channel and optional decoded index/filter metadata. The index and Bloom filter are optimizations, never the source of values.

### Write, read, and delete flows

```mermaid
sequenceDiagram
    participant C as Caller
    participant D as DB
    participant W as WAL
    participant M as Memtable
    C->>D: put(key, value)
    D->>W: append PUT with next sequence
    W-->>D: sequence number
    D->>M: replace key with VALUE(sequence)
    D->>W: force(true)
    opt approximate threshold reached
        D->>D: flush snapshot to SSTable
    end
    D-->>C: return successfully
```

```mermaid
sequenceDiagram
    participant C as Caller
    participant D as DB
    participant M as Memtable
    participant S as SSTables newest-first
    participant B as Bloom / sparse index
    C->>D: get(key)
    D->>M: getEntry(key)
    loop each open SSTable
        D->>B: Bloom check, then index floor lookup
        B-->>S: scan from record offset (or skip on Bloom negative)
        S-->>D: matching entry or absent
    end
    D->>D: choose greatest sequence (memtable wins equal sequence)
    D-->>C: value or Optional.empty()
```

DELETE follows the write path but appends a DELETE record and installs a tombstone in the memtable. A read returns “not found” if that tombstone is the newest version.

### Flush and compaction flows

```mermaid
flowchart LR
    A[Memtable entries] --> B[Create immutable sorted snapshot]
    B --> C[Force WAL]
    C --> D[Write and force SSTable temporary data]
    D --> E[Publish pending marker and move SSTable]
    E --> F[Write optional .idx and .bf sidecars]
    F --> G[Open/validate completed SSTable]
    G --> H[Register table and advance checkpoint]
    H --> I[Clear memtable]
```

```mermaid
flowchart LR
    A[Choose 2+ SSTables] --> B[Open sorted record cursors]
    B --> C[Priority queue merges smallest next key]
    C --> D[Choose highest sequence per key]
    D --> E[Write replacement with index/filter]
    E --> F{All SSTables and tombstones?}
    F -->|yes| G[Install tombstone-safe copy, then tombstone-free copy]
    F -->|no| H[Retain tombstones]
    G --> I[Remove old files only after replacement]
    H --> I
```

These are synchronous operations under the DB monitor. There is no background worker.

## Chapter 3: Project Structure and Code Organization

| Path | Responsibility |
|---|---|
| [`DB.java`](src/main/java/com/geniee/lsmtree/entity/DB.java) | Public database facade; lifecycle, sequence/checkpoint state, locks, recovery orchestration, lookup, flush, compaction, status and trace. |
| [`WriteAheadLog.java`](src/main/java/com/geniee/lsmtree/entity/WriteAheadLog.java) | WAL encoding/decoding, positional append, CRC validation, sequence assignment, replay, force and file lock. |
| [`Memtable.java`](src/main/java/com/geniee/lsmtree/entity/Memtable.java) | Synchronized sorted map of current values/tombstones, snapshot, count and estimated memory accounting. |
| [`SSTable.java`](src/main/java/com/geniee/lsmtree/entity/SSTable.java) | Immutable data file, record codec, validation, sidecar persistence/loading, point lookup and sorted cursor. |
| [`SparseIndex.java`](src/main/java/com/geniee/lsmtree/entity/SparseIndex.java) | Immutable interval and sorted key/offset entries; binary-search floor entry. |
| [`BloomFilter.java`](src/main/java/com/geniee/lsmtree/entity/BloomFilter.java) | In-memory Bloom bit array, sizing, deterministic hashes and membership operations. |
| [`DatabaseCli.java`](src/main/java/com/geniee/lsmtree/cli/DatabaseCli.java) | Text command parser and presentation; delegates all storage work to `DB`. |
| [`DatabaseBenchmark.java`](src/main/java/com/geniee/lsmtree/benchmark/DatabaseBenchmark.java) | Configurable sequential benchmark; phases, run results, median throughput, console output and CSV. |
| [`BenchmarkWorkload.java`](src/main/java/com/geniee/lsmtree/benchmark/BenchmarkWorkload.java) | Seeded key-index, operation-type and fixed-byte-size value generation shared across adapters. |
| [`LatencySampler.java`](src/main/java/com/geniee/lsmtree/benchmark/LatencySampler.java) | Fixed-capacity deterministic reservoir used for p50 and p99. |
| [`DatabaseBenchmarkAdapter.java`](src/main/java/com/geniee/lsmtree/benchmark/DatabaseBenchmarkAdapter.java) | Common sequential PUT/GET/flush interface implemented by the custom DB and optional RocksDB adapter. |
| [`RocksDbAdapter.java`](src/rocksdb-benchmark/java/com/geniee/lsmtree/benchmark/RocksDbAdapter.java) | Optional `rocksdbjni` baseline; only added to compilation by the `rocksdb-benchmark` profile. |
| [`pom.xml`](pom.xml) | Standalone Maven JAR project; Java 17 compiler release, JUnit Jupiter tests, RocksDB benchmark and crash-test profiles. |
| [`DBTest.java`](src/test/java/com/geniee/lsmtree/entity/DBTest.java) | DB lifecycle, recovery, precedence, flush, compaction, tombstones and failure scenarios. |
| [`WriteAheadLogTest.java`](src/test/java/com/geniee/lsmtree/entity/WriteAheadLogTest.java) | WAL framing, replay, sequencing, corruption, tail truncation, force and locking. |
| [`SSTableTest.java`](src/test/java/com/geniee/lsmtree/entity/SSTableTest.java) | Table encoding, index/filter behavior, corruption fallback and scan-count comparison. |
| [`MemtableTest.java`](src/test/java/com/geniee/lsmtree/entity/MemtableTest.java) | Map semantics, ordering, tombstones, estimates, threshold and snapshots. |
| [`BloomFilterTest.java`](src/test/java/com/geniee/lsmtree/entity/BloomFilterTest.java) | Formula sizing, inserted-key membership and absent-key rejection. |
| [`DBConcurrencyTest.java`](src/test/java/com/geniee/lsmtree/entity/DBConcurrencyTest.java) | Multi-threaded writes/reads, compaction and close race. |
| [`ProcessCrashRecoveryTest.java`](src/test/java/com/geniee/lsmtree/entity/ProcessCrashRecoveryTest.java) and [`CrashProcessWorker.java`](src/test/java/com/geniee/lsmtree/entity/CrashProcessWorker.java) | Fast child-JVM abrupt exits after completed writes, flush, or compaction, then reopen. |
| [`RandomizedCrashRecoveryIT.java`](src/test/java/com/geniee/lsmtree/entity/RandomizedCrashRecoveryIT.java) and [`RandomizedCrashProcessWorker.java`](src/test/java/com/geniee/lsmtree/entity/RandomizedCrashProcessWorker.java) | Opt-in Failsafe parent/child test; independent ACK journal, active operations, randomized parent kill and recovery assertions. |
| [`DatabaseBenchmarkTest.java`](src/test/java/com/geniee/lsmtree/benchmark/DatabaseBenchmarkTest.java) | Deterministic generation, nearest-rank percentiles, bounded sample capacity, median aggregation, CLI scale configuration, and CSV/run-count checks. |
| [`DatabaseCliTest.java`](src/test/java/com/geniee/lsmtree/cli/DatabaseCliTest.java) | Command output, trace/status, flush/compact/delete, reopen and invalid commands. |

The `entity` package contains storage concepts; `cli` and `benchmark` are clients. Neither owns storage logic. The test suite creates temporary directories rather than permanent project data.

## Chapter 4: Database Lifecycle

### Opening

`DB.open("./data")` delegates to the overload with the default 4 MiB approximate memtable threshold, sparse-index interval 16, and Bloom false-positive parameter 0.01. The implementation then:

1. Rejects a null/blank string and invalid index/filter configuration; constructs a `Path`.
2. Creates missing directories using `Files.createDirectories`.
3. Opens/locks `db.lock`; a second DB instance for that directory is refused.
4. Calls `SSTable.recoverInterruptedCreates`: validates pending publications, removes invalid pending outputs and temporary table artifacts.
5. Opens `wal.log`, obtains its file lock, and recovers/truncates an incomplete trailing record.
6. Discovers filenames matching `sstable-<20 digits>.sst`, opens and validates each, and sorts by descending ID.
7. Checks that checkpoints do not decrease with table ID. The highest checkpoint is the replay boundary; the highest ID determines the next SSTable ID.
8. Advances the WAL sequence allocator past the checkpoint, replays entries, and applies only entries with sequence greater than the checkpoint to the new memtable.
9. Constructs the DB. If recovered memtable estimate already meets its threshold, it flushes before returning.

There is no separate manifest. Valid data files are found by filename and validated at open. Invalid data-file content causes an open error; optimization sidecars may be discarded and searched around.

### Closing

`close()` is synchronized and idempotent. It marks the DB closed, forces the WAL, closes open SSTable channels and WAL, and releases the directory lock. It does **not** force a memtable flush; unflushed operations remain recoverable from the WAL. Errors are accumulated/suppressed and thrown rather than silently ignored.

### Lifecycle pseudocode

```text
open(path):
    create directories
    acquire directory lock
    recover pending SSTable publications
    open and recover WAL
    discover and validate SSTables
    checkpoint = newest SSTable checkpoint
    next WAL sequence > checkpoint and all WAL sequences
    replay WAL entries where sequence > checkpoint into memtable
    return DB (flush recovered memtable if threshold reached)
```

## Chapter 5: Write-Ahead Log

### Why the WAL exists

If a process stops before its in-memory map is written to an SSTable, the map disappears. The WAL records each operation before the DB reports success, allowing a later open to reconstruct operations newer than its persisted SSTable checkpoint.

### Record encoding

All multibyte values use big-endian byte order. A WAL record is:

| Field | Bytes | Meaning |
|---|---:|---|
| Magic | 4 | `0x57414C31` |
| Record length | 4 | Number of bytes from sequence through record CRC |
| Header CRC32 | 4 | Covers magic and length |
| Sequence | 8 | Positive, increasing operation number |
| Operation | 1 | `1` PUT, `2` DELETE |
| Key length | 4 | UTF-8 key byte count |
| Value length | 4 | UTF-8 value byte count; DELETE requires zero |
| Key/value | variable | UTF-8 key and PUT value |
| Record CRC32 | 4 | Covers sequence through value bytes |

The fixed record portion after the 12-byte header is 21 bytes plus key/value bytes (17-byte operation body prefix plus 4-byte checksum). The maximum record length is 64 MiB. WAL stores every operation, including multiple updates to one key; it does not store a “final value only” log.

### PUT, UPDATE and DELETE

There is no separate UPDATE code. Updating a key is another PUT with a later sequence. DELETE is an operation code with key and zero-length value; replay converts it into a tombstone.

### Exact write order

`DB.put` and `DB.delete` are synchronized. They check open state, append the operation (which allocates and writes its next sequence), update `lastSequenceNumber`, apply the operation to the memtable, call `wal.force()` (`FileChannel.force(true)`), then possibly flush if the estimated threshold is reached. The operation cannot be observed by another DB API thread mid-method because all DB entry points synchronize on the DB instance.

The append is written fully before its entry is added to the WAL’s in-memory replay list. If positional write fails, append attempts to truncate back to the prior file size; if rollback itself fails, the WAL is marked unusable.

### Force and durability

`WriteAheadLog.appendPut` alone does not force the file. The DB API forces before a successful `put`/`delete` return, and DB close forces again. This asks the OS to flush file data and metadata. It is not a universal hardware/power-loss guarantee; the OS, filesystem, virtualization layer and storage device may have volatile caches.

If `force` fails, the operation has an uncertain outcome because it was already appended/applied in memory. Similarly, if a threshold-triggered flush fails after the WAL force, the write may already be in the WAL and memtable even though the call throws. Callers must not treat every thrown write as proof that no update occurred.

### Recovery and corruption

WAL recovery scans from byte 0:

- A tail shorter than the 12-byte header, or a record whose declared end exceeds file length, is truncated at that record’s start and the truncation is forced.
- Invalid magic, header CRC, complete-record CRC, sequence order, operation, length fields or UTF-8 causes open to fail with `IOException`.
- Valid sequences must be strictly increasing.

The WAL reader retains decoded entries in an in-memory list. The DB replays all entries but applies only records above its SSTable checkpoint. This avoids applying already-flushed writes twice, but the unbounded retained log makes both disk use and replay memory/time grow over the database’s lifetime.

There is **no WAL rotation or truncation**. A bounded WAL requires a durable checkpoint/manifest protocol and is future work.

### Crash-state interpretation

| Stop point | What can be said |
|---|---|
| Before a full record is appended | A partial tail is truncated on open; no successful DB return occurred. |
| After complete append, before DB apply/force | Recovery may see a valid record; exact crash timing is not directly injected by tests. |
| After force and successful return | Process-crash tests recover acknowledged writes; physical power-loss behavior is not proven. |
| During tail write | Incomplete record is truncated; complete but checksum-invalid record fails open. |

## Chapter 6: Memtable

A memtable is the mutable in-memory view of the latest key state. It avoids rewriting a sorted disk file for every update and makes reads of recently written data direct. A sorted map also provides the ordering required for writing SSTables.

### Implementation

[`Memtable.java`](src/main/java/com/geniee/lsmtree/entity/Memtable.java) uses `TreeMap<String, Entry>`, so keys are unique and ordered by Java `String` comparison. `Entry` contains `EntryType` (`VALUE` or `TOMBSTONE`), a string value (empty for tombstones), and a sequence number. Updates replace an existing map value, not add another key. `get` hides tombstones; `getEntry` exposes them for the DB’s version logic.

All methods and the snapshot are synchronized. `entries()` returns an unmodifiable copy, not a live view. A snapshot therefore represents a consistent map while DB-level synchronization prevents writes from racing the DB flush.

### Approximate memory and threshold

Each current entry is charged:

```text
64 bytes fixed estimate
+ 2 * UTF-16 character count of key
+ 2 * UTF-16 character count of value for VALUE entries
```

For key `"ab"` and value `"xyz"`, the estimate is `64 + 4 + 6 = 74` bytes. A tombstone for `"ab"` is estimated as 68 bytes. Updating subtracts the old estimate and adds the new one. The default threshold is 4 MiB; it is configurable in `DB.open`. This is a deliberately approximate counter, not a JVM heap measurement.

The map’s one-entry-per-key property is memory-efficient for repeated updates, but it does not preserve prior versions in memory; prior persisted versions remain in SSTables and are compared using sequence numbers.

## Chapter 7: SSTables

An SSTable (Sorted String Table) is an immutable sorted snapshot. Immutability means readers do not need to coordinate with in-place updates to the file, and the same sorted order supports binary search in the sparse index and merge-based compaction.

### Naming and discovery

Files are named `sstable-` plus a zero-padded 20-digit positive ID and `.sst`, for example `sstable-00000000000000000007.sst`. `DB.discoverSSTables` scans the database directory for that exact pattern, checks the ID in the header matches the name, opens and validates the data, then sorts newest ID first. No manifest file is used.

### Current data-file format

All fields are big-endian. The current header is 32 bytes:

| Field | Bytes |
|---|---:|
| Magic `0x53535431` | 4 |
| Version (`2`) | 4 |
| Table ID | 8 |
| WAL checkpoint sequence | 8 |
| Record count | 4 |
| CRC32 of preceding 28 bytes | 4 |

A version 2 record is:

| Field | Bytes |
|---|---:|
| Record length (bytes after this prefix, including record CRC) | 4 |
| Type (`1` value, `2` tombstone) | 1 |
| Sequence | 8 |
| Key byte length | 4 |
| Value byte length | 4 |
| UTF-8 key and optional value | variable |
| CRC32 over type through value bytes | 4 |

Version 1 did not store per-record sequence numbers. The reader assigns those records the table checkpoint sequence. Current output uses version 2.

Records are strictly increasing by key and have at most one record per key within a table. For example:

| Key | Type | Sequence | Value |
|---|---|---:|---|
| `cart:7` | TOMBSTONE | 14 | — |
| `user:42` | VALUE | 15 | `Ada` |
| `user:87` | VALUE | 16 | `Lin` |

The table stores no block index, compression, page directory or separate footer. It is a flat sequence after the fixed header. Record and header CRC32s detect many accidental corruptions; CRC32 is not a cryptographic integrity/authentication mechanism.

### Open, validate and read

`SSTable.open` validates header magic, supported version, ID, checkpoint, count and CRC. It attempts to load sidecars, then scans every data record to validate record framing/checksums, strict key order, sparse-index key/offset correspondence, and Bloom-filter membership for every actual key. It rejects trailing bytes or incomplete records. Thus read lookups can be selective, but startup validation itself scans the full table.

`get` reads a point key. `entries` materializes all records. `cursor` exposes one sorted record at a time for compaction. Sidecars are optional; invalid sidecar metadata is logged and disabled instead of making valid table data inaccessible.

## Chapter 8: Flushing the Memtable

Consider these operations:

```text
PUT user:42 Ada       sequence 1
PUT cart:7 book       sequence 2
PUT user:42 Grace     sequence 3
DELETE cart:7         sequence 4
```

The memtable now has two sorted entries, not four: `cart:7 -> TOMBSTONE(seq 4)` and `user:42 -> VALUE("Grace", seq 3)`. The older values were replaced in memory.

### Flush order

1. The DB checks that the memtable is nonempty and an SSTable ID remains.
2. It creates a consistent, immutable sorted map snapshot via `Memtable.entries()`.
3. It forces the WAL before relying on the snapshot.
4. `SSTable.create` writes the header and sorted records to a temporary file, building index entries and a Bloom filter along the way, then forces the data file.
5. It creates/forces a `.pending` marker, moves the data file to its final name (atomic when supported, otherwise a non-atomic fallback), publishes optional sidecars, opens and validates the final SSTable, and removes the pending marker.
6. Only after create returns does DB register the SSTable, advance checkpoint to `lastSequenceNumber`, advance the next table ID, and clear the memtable.

The order matters: clearing the memtable before durable output would lose the only in-memory copy; relying on the SSTable before forcing the WAL could leave a checkpointed file for operations not safely logged. Here the WAL is kept, so recovery can use both sources.

The WAL is **not deleted or truncated** during flush. On reopen, entries with sequence `<=` the greatest table checkpoint are skipped; newer entries are replayed. A threshold-triggered flush is synchronous inside the write call.

## Chapter 9: Sparse Index

A full index stores every key’s offset, consuming space proportional to every record. A sparse index stores selected keys and uses a short sequential scan within the gap. It trades a smaller metadata file for at most approximately one interval’s worth of record reads on a normal key-range lookup.

### How this project builds and uses it

The default interval is 16. During file creation, record numbers `0, 16, 32, ...` contribute `(key, byteOffset)` entries; the initial record offset is 32, immediately after the SSTable header. The offset is measured in bytes from the beginning of the file.

For keys `a,b,c,d,e,f,g,h` with interval 3, entries are `a@32`, `d@offset(d)`, `g@offset(g)`. To search `e`, binary search finds floor `d`, seeks to its offset, reads `d`, then `e`. To search before `a`, there is no floor entry and scanning begins at the header. To search past the last entry, the scan proceeds from the final floor entry until the end or until a record key exceeds the query.

`SparseIndex.floorEntry` is a binary search over the sorted index keys. The point-read loop stops when it finds an equal key, sees a greater key, or reaches file end. When sidecar loading/validation fails, the table is searched from byte 32.

### Scan-count evidence

`SSTableTest.sparseIndexScansFewerRecordsThanFullFileScan` measures actual records read for key `key-55` in a 64-record file: **8 records** with interval 8, compared with **56 records** from the beginning without usable index metadata. This validates fewer record examinations for that test case; it is not a general latency benchmark.

## Chapter 10: Bloom Filter

A Bloom filter is a compact probabilistic membership structure. It answers “definitely absent” or “possibly present,” never returns a value. Its bit array begins as zeros. Adding a key sets a number of bit positions. Querying the key checks those positions: any zero proves the key was not added to this filter; all ones means the key may have been added, possibly because unrelated keys set the same bits.

### Sizing and hashing

For expected insertions `n` and target false-positive probability `p`:

```text
m = ceil(-n * ln(p) / (ln(2)^2)) bits
k = max(1, round((m/n) * ln(2))) hash functions
```

At least 8 bits are allocated. For `n=100`, `p=0.01`, this is approximately 959 bits and 7 hash functions (120 stored bytes after rounding to bytes).

The first hash is 64-bit FNV-1a over the key’s UTF-8 bytes. The second is a SplitMix64 finalizer of the first hash plus a fixed seed; if it is zero, a fixed nonzero seed is used. Positions use double hashing:

```text
position(i) = unsignedRemainder(h1 + i*h2, m)
```

Java long overflow in the hash arithmetic is intentional and deterministic. `add` sets each bit; `mightContain` checks each bit.

### Integration and persistence

Each SSTable builds a filter from all its keys and writes a `.bf` sidecar with magic/version, table ID, record count, bit count, hash count, byte-array length, bits and CRC32. On open, the filter is checked against every record in the data file; if any actual record tests negative, the filter is disabled. A missing, malformed, CRC-invalid or inconsistent filter also disables it and the data is searched normally. This loading validation is specifically designed to prevent a bad optimization filter from causing inaccessible valid records.

At lookup time a negative skips that SSTable. A positive continues to the sparse index/record scan; it does not mean the key is found. False positives are valid and only cost extra work. For a correctly built/loaded filter, inserted keys remain positive; tests assert inserted-key membership and persisted sidecar use after reopen.

## Chapter 11: Read Path

For `GET user:42`:

1. `DB.get` checks open state and obtains the memtable entry.
2. It iterates open SSTables in descending table ID order. It does not simply return the first table hit: sequence numbers resolve versions, and a higher table ID breaks a tie between disk entries. An equal-sequence memtable entry remains preferred.
3. `SSTable.get` checks the optional Bloom filter. Negative means skip; unavailable means search.
4. If available, the sparse index finds the greatest indexed key `<= user:42`. Its byte offset is used; otherwise scan begins at byte 32.
5. Records are decoded and checksummed until equality, a greater key, or end of file.
6. DB compares candidate sequence numbers and keeps the newest entry.
7. A VALUE becomes `Optional.of(value)`. A newest TOMBSTONE becomes `Optional.empty()`.

Simplified implementation-level pseudocode:

```text
best = memtable.getEntry(key)
bestIsMemtable = (best != null)
for table in SSTables sorted by descending ID:
    candidate = table.get(key)   // Bloom -> sparse offset -> ordered scan
    if candidate exists and (
        best absent
        or candidate.sequence > best.sequence
        or equal sequence and best is a disk entry and table.id > bestTableId
    ):
        best = candidate
return empty if best absent or tombstone; otherwise best.value
```

`TRACE GET` uses the same DB precedence algorithm but collects per-table diagnostic details. It reports memtable entry, Bloom decision availability/result, whether an index entry was used, starting offset, number of data records scanned, per-table result and final result. Normal `GET` does not print trace output.

## Chapter 12: Deletes and Tombstones

An immutable SSTable cannot erase a previous on-disk value in place. If a delete merely removed the memtable key, an older SSTable would still return its value. Instead DELETE installs a tombstone with its own sequence. A tombstone is a versioned record whose type says “deleted,” not an empty string value.

During reads, the greatest-sequence tombstone shadows older values. During partial compaction, tombstones are retained because an unselected older SSTable might still hold the deleted value. During full compaction over all currently discovered SSTables, tombstones may be removed because no older table in that set remains. The implementation makes this safe by first installing a tombstone-preserving replacement, then a tombstone-free output, then deleting old tables and finally deleting the preserving intermediate.

This policy is conservative only relative to the set of current SSTables and the DB’s single-owner lifecycle. A tombstone-free full-compaction output by itself would be unsafe before older files were removed.

## Chapter 13: Compaction

Compaction reduces table count and consolidates old versions. Without it, a point read may probe many files and storage retains obsolete values/tombstones.

### Selection and merge

Public `DB.compact()` compacts all current SSTables only when there are at least two; the CLI calls this method. A package-private selected-ID method is used by tests to exercise partial compaction.

Each table supplies a sorted `RecordCursor`. A priority queue holds the current record from each cursor, ordered by key and then table ID. The merge repeatedly drains records with the same key, chooses the entry with greatest sequence number (higher table ID breaks equal disk sequence ties), advances those cursors, and puts one winner per key in a sorted `TreeMap`. This is a merge of already sorted streams, not an unsorted gather-then-sort; the output winners are still materialized in a `TreeMap` because `SSTable.create` accepts a navigable map.

### Worked version example

Input tables:

| Key | SSTable 1 | SSTable 2 | SSTable 3 |
|---|---|---|---|
| `user:42` | VALUE `Ada`, seq 2 | VALUE `Lin`, seq 8 | TOMBSTONE, seq 11 |
| `user:87` | VALUE `Kai`, seq 3 | — | VALUE `Mina`, seq 9 |

The merge output winners are `user:42 TOMBSTONE(seq 11)` and `user:87 VALUE("Mina", seq 9)`. The resulting records remain key-sorted. If all three inputs are selected, the tombstone can ultimately be omitted only after safe replacement. If an older table is not selected, the tombstone must remain.

### Installation and limitations

The replacement SSTable is created with the normal SSTable path, so it gets new sparse-index and Bloom sidecars. It is opened/validated before registration. Old table objects/files are removed afterward; an exception attempts to re-open an old file that still exists. Moves are atomic where supported with a fallback for the main table file. There is no manifest or transaction spanning all file deletions.

The implementation’s merge queue is streaming over source tables, but the final merged map occupies memory proportional to distinct output keys. Compaction is synchronous, manual, and currently all-table in the public CLI; it is not leveled, size-tiered, background, or incremental. It does not include unflushed memtable entries.

## Chapter 14: Crash Recovery and Durability

### Open-time recovery

Recovery first resolves pending SSTable publications and cleans temporary table files. WAL recovery validates/truncates its tail. SSTables are opened and fully validated. The largest discovered checkpoint becomes the replay boundary; entries above it are applied to a new memtable. The WAL sequence is advanced beyond that checkpoint even if the WAL has no newer entry, preventing sequence reuse.

This prevents ordinary replay of already-checkpointed operations from duplicating their effect. WAL records remain on disk and are all decoded; only application to the memtable is checkpoint-filtered.

### Flush interruption

The memtable is not cleared until `SSTable.create` returns a validated table and DB registers it. A `.pending` marker distinguishes an interrupted publication. If the final table exists and validates, startup keeps it and removes the marker; if it does not validate, startup removes the incomplete pending output and its sidecars. Orphan `.tmp` files matching the table pattern are deleted. WAL is retained, providing a replay source if the flush was not safely installed.

### Compaction interruption

The replacement is written before old SSTables are removed. A process stop after the replacement is visible but before all old files are removed may leave old and new copies; the sequence number and table ID precedence select a winner. For tombstone cleanup, the preserving replacement remains installed until the tombstone-free output has been created and old inputs have been removed.

### What is tested versus not tested

Automated child-process tests use `Runtime.halt(73)` after (1) forced DB WAL writes and a delete, (2) a successful threshold-triggered flush, and (3) successful compaction. Reopen assertions check values and absence of deleted keys. Other tests create synthetic incomplete/pending SSTable artifacts and a truncated/corrupt WAL.

These tests prove process termination **after the tested operation has returned**, not a kill at an arbitrary byte or instruction during an append, flush, or compaction. They are not actual power-failure tests. There is no directory fsync, no manifest transaction and no hardware-cache validation. `FileChannel.force(true)` is the implemented OS flush request, not a blanket physical durability guarantee.

## Chapter 15: Concurrency and Thread Safety

The DB is a single-owner, serialized object:

- Public DB operations (`put`, `delete`, `get`, `flush`, `compact`, `status`, `traceGet`, and `close`) are synchronized on the DB instance. This defines a total order and makes flush/compaction mutually exclusive with reads and writes.
- A `db.lock` OS file lock prevents a second DB instance from owning the same directory.
- The WAL synchronizes methods and holds its own file lock.
- Memtable operations and snapshots are synchronized independently.
- SSTable methods that access its channel are synchronized; records themselves are immutable.

Multiple threads are supported, but not with parallel DB-level read/write execution: synchronized calls serialize. The implementation prioritizes simple correctness over throughput. Sequence assignment occurs inside the serialized DB-to-WAL append path. A write is appended before it is applied to the memtable; a concurrent DB API call cannot see it halfway through the synchronized method.

The concurrency tests exercise distinct-key writers, same-key PUT/DELETE races, a reader alongside writer/compaction calls, and close during writes. These are deterministic correctness assertions for the current model, not a stress proof for every scheduler or filesystem.

## Chapter 16: Command-Line Interface

Launch after compiling:

```powershell
.\mvnw.cmd test
java -cp target\classes com.geniee.lsmtree.cli.DatabaseCli .\data
```

For Git Bash, use slash-separated paths because backslashes are escape characters:

```bash
mvn test
java -cp target/classes com.geniee.lsmtree.cli.DatabaseCli ./data
```

The terminal error observed during use (`ClassNotFoundException: com.geniee.lsmtree.cli.DatabaseCli`) followed a Git Bash command using `target\classes`; that is a shell classpath spelling issue, not evidence that the CLI source failed compilation. A preceding pasted command also contained a stray `[200~` prefix. Build first, then use the shell-appropriate command above.

| Command | Syntax and purpose | Internal behavior / result |
|---|---|---|
| `PUT` | `PUT <key> <value...>` | Key is one token; remaining line is value (spaces supported). Calls `DB.put`; prints `OK PUT key`. |
| `GET` | `GET <key>` | Calls `DB.get`; prints `key = value` or `NOT FOUND key`. |
| `DELETE` | `DELETE <key>` | Calls `DB.delete`; writes a WAL record/tombstone; prints `OK DELETE key`, even if absent before. |
| `FLUSH` | `FLUSH` | Calls public `DB.flush`; empty memtable is a no-op; otherwise publishes a table and prints `OK FLUSH`. |
| `COMPACT` | `COMPACT` | Calls `DB.compact` over all current SSTables; fewer than two is a no-op; prints `OK COMPACT`. |
| `STATUS` | `STATUS` | Reports memtable entries/estimated bytes, WAL bytes, SSTable count/data-plus-sidecar bytes, last sequence and checkpoint. |
| `TRACE GET` | `TRACE GET <key>` | Calls `DB.traceGet`; reports actual path and final value/tombstone/missing state. |
| `HELP` | `HELP` | Prints supported syntax and key/value restrictions. |
| `EXIT` | `EXIT` (also accepts `QUIT`) | Breaks loop; try-with-resources closes DB and forces WAL. |

Command names are case-insensitive. Invalid syntax and per-command I/O errors print `Error: ...` and the loop continues. Invalid path or open/close errors are printed on stderr by `main`. There is no quoting/escape syntax for keys; keys cannot contain whitespace. PUT values are not quoted and occupy the remainder of the line.

### Status and trace calculations

`DB.status()` gets entry count and the memtable estimate directly from the current memtable; WAL bytes from `FileChannel.size`; SSTable count from open tables; SSTable bytes from existing `.sst`, `.idx`, and `.bf` files for those tables. WAL bytes are separate. No byte estimate is invented for heap usage.

`traceGet` runs the same version-selection path as `get`. For each table it captures optional Bloom availability/result, index availability/use and floor entry, starting byte offset, data records scanned, and entry found. Bloom-negative means zero records scanned. Index metadata absent means scan from the 32-byte header. The CLI prints tombstones explicitly in the trace, while a regular `GET` returns missing.

## Chapter 17: Testing and Validation

The project uses JUnit Jupiter through Maven Surefire for the regular suite and
Failsafe for the opt-in randomized child-process integration test. Tests use
temporary directories; process tests launch a JVM using the current Java
installation.

```powershell
.\mvnw.cmd -Pcrash-tests '-Dcrash.trials=3' `
  '-Dcrash.runtimeMillis=1000' '-Dcrash.seed=92001' verify
```

Before removing the unused Spring shell, the combined verification reported
76 Surefire tests and one Failsafe test; the former count included the Spring
application-context smoke test. The standalone build now runs 75 Surefire
tests. After the cleanup, `.\mvnw.cmd clean test` passed all 75 tests and
`.\mvnw.cmd package` completed successfully on Microsoft OpenJDK 17.0.21.1.
The historical Failsafe test ran three child-JVM trials; the crash profile
remains configured but was not rerun as part of this dependency cleanup. The
standard `.\mvnw.cmd test` command runs the Surefire suite only.

| Suite | Count | Coverage and purpose |
|---|---:|---|
| [`DBTest`](src/test/java/com/geniee/lsmtree/entity/DBTest.java) | 21 | Directory creation/reuse and locking, WAL replay, threshold flush, reopen, version precedence, tombstones, failed flush, full/partial compaction, interrupted artifacts, checkpoints and corrupt WAL. |
| [`WriteAheadLogTest`](src/test/java/com/geniee/lsmtree/entity/WriteAheadLogTest.java) | 13 | Empty file, PUT/DELETE framing, sequence progression/reopen, CRC/operation/length corruption, incomplete-tail truncation, close, force and exclusive lock. |
| [`SSTableTest`](src/test/java/com/geniee/lsmtree/entity/SSTableTest.java) | 14 | Sorted values/tombstones, reopen and record corruption, sparse-index offsets/boundaries, sidecar persistence and corruption fallback, Bloom skipping and scan-count comparison. |
| [`MemtableTest`](src/test/java/com/geniee/lsmtree/entity/MemtableTest.java) | 10 | Insert/update/missing/delete/order, memory estimates, threshold, WAL apply, invalid type and immutable snapshot. |
| [`BloomFilterTest`](src/test/java/com/geniee/lsmtree/entity/BloomFilterTest.java) | 3 | Inserted-key positives, an absent-key negative, and sizing/hash formulas. |
| [`DBConcurrencyTest`](src/test/java/com/geniee/lsmtree/entity/DBConcurrencyTest.java) | 4 | Multi-threaded writes, same-key PUT/DELETE ordering from WAL sequence, read/write/compaction interaction and close during writes. DB calls are synchronized, so this is correctness coverage, not parallel throughput testing. |
| [`ProcessCrashRecoveryTest`](src/test/java/com/geniee/lsmtree/entity/ProcessCrashRecoveryTest.java) | 3 | `Runtime.halt(73)` after completed writes, threshold flush and compaction; reopen checks values and tombstones. |
| [`DatabaseCliTest`](src/test/java/com/geniee/lsmtree/cli/DatabaseCliTest.java) | 2 | Command stream for PUT/GET/STATUS/FLUSH/TRACE/COMPACT/DELETE/EXIT, reopen, and invalid-command handling. |
| [`DatabaseBenchmarkTest`](src/test/java/com/geniee/lsmtree/benchmark/DatabaseBenchmarkTest.java) | 5 | Seed-repeatable generation/value lengths, nearest-rank percentiles, odd/even medians, bounded reservoir capacity, million-operation/100,000-key configuration acceptance, configured operation counts and CSV shape. |
| **Surefire total** | **75** | Database, CLI, benchmark, WAL, SSTable, and concurrency tests; excludes the removed Spring application-context test. |
| [`RandomizedCrashRecoveryIT`](src/test/java/com/geniee/lsmtree/entity/RandomizedCrashRecoveryIT.java) (Failsafe profile) | 1 | Parent-controlled child JVM, ACK journal, recovery of acknowledged state, operation coverage and database usability after reopening; three configurable trials in the final run. |

RocksDB is not a JUnit test dependency in the ordinary suite. The optional
adapter was separately compiled and exercised through the paired benchmark
command in Chapter 19; the CSVs retain those actual runs. Benchmark correctness
tests validate generation, timing calculations, configuration and CSV behavior;
the one-million-operation test validates configuration parsing, not a
million-operation performance result.

Representative existing assertions include:

- `DBTest.partialCompactionRetainsTombstonesToHideUnselectedOlderTables` and
  `fullCompactionRemovesTombstonesOnlyAfterSafeReplacementIsInstalled` cover
  tombstone safety across partial/full compaction.
- `SSTableTest.corruptedBloomFilterFallsBackToSSTableSearch` and
  `corruptedSparseIndexFallsBackToFullScan` verify malformed sidecars do not
  make valid data inaccessible.
- `SSTableTest.sparseIndexScansFewerRecordsThanFullFileScan` asserts 8 scanned
  records versus 56 for a particular 64-record table lookup.
- `WriteAheadLogTest.truncatesIncompleteTrailingRecordAndKeepsPriorRecords`
  verifies tail truncation and continuation sequence.
- `DBConcurrencyTest.concurrentSameKeyUpdatesAndDeletesFollowWalSequenceOrder`
  derives expected state from persisted operation order rather than assuming a
  thread schedule.

Unverified test boundaries include a hand-built SSTable v1 compatibility
fixture, physical power-loss behavior, byte-level fault injection, and broad
filesystem/device failure simulation.

## Chapter 18: Benchmark Methodology and Configuration

### Supported arguments and defaults

[`DatabaseBenchmark.java`](src/main/java/com/geniee/lsmtree/benchmark/DatabaseBenchmark.java)
is a sequential client, not a concurrent load generator. With no arguments it
runs all three workloads against the custom LSM implementation using these
defaults:

| Argument | Default | Meaning |
|---|---:|---|
| `--operations N` | `100000` | Measured operations per workload and run; positive integer. One million is accepted by the runner. |
| `--dataset-size N` | `100000` | Number of preloaded unique keys. |
| `--seed N` | `42` | Seed for deterministic measured workload generation and values. |
| `--runs N` | `3` | Independent measured runs; minimum accepted is three. |
| `--warmup N` | `1000` | Number of warm-up operations, excluded from measured count and time. |
| `--value-size N` | `100` | UTF-8 bytes per generated ASCII value. |
| `--workload` | `all` | `all`, `write-heavy`, `mixed`, or `read-heavy`. |
| `--backend` | `lsm` | `lsm`, `rocksdb`, or `both`; RocksDB requires its Maven profile. |
| `--database-root PATH` | `./benchmark-data` | Parent directory for independent per-run databases. |
| `--csv PATH` | `./benchmark-results.csv` | Append destination for run-level results; header written for a new/empty file. |
| `--memtable-bytes N` | `4194304` | Custom LSM estimated memtable threshold (4 MiB). |
| `--sparse-index-interval N` | `128` | Custom LSM index entries per SSTable. This overrides `DB.open`'s ordinary default interval of 16 for benchmark runs. |
| `--bloom-fpp P` | `0.01` | Custom LSM target Bloom false-positive rate. |
| `--help` | — | Prints usage and exits. |

The runner rejects nonpositive operation/key/value/settings values, fewer than
three runs, negative warm-up counts, invalid Bloom probabilities, and unknown
workload/backend names. `--operations 1000000` and
`--dataset-size 100000` are covered by a configuration test; this proves the
runner accepts those values, not that the million-operation workload was run.

Examples from PowerShell after compiling:

```powershell
.\mvnw.cmd compile
java -cp target\classes com.geniee.lsmtree.benchmark.DatabaseBenchmark

java -cp target\classes com.geniee.lsmtree.benchmark.DatabaseBenchmark `
  --operations 100000 --dataset-size 100000 --seed 42 --runs 3 --warmup 1000 `
  --value-size 100 --workload write-heavy --backend lsm `
  --database-root .\benchmark-data --csv .\benchmark-scale.csv
```

To run the optional paired baseline, use the `-Procksdb-benchmark` profile and
`--backend both`. A complete paired example is given in Chapter 19.

### Workload profiles

The generator is implemented in
[`BenchmarkWorkload.java`](src/main/java/com/geniee/lsmtree/benchmark/BenchmarkWorkload.java).
The operation and key choices come from a seeded `java.util.Random`. For every
operation, it independently draws an integer from 0 through 99 and selects
PUT when the draw is below the configured write percentage; it then selects a
key index uniformly from `[0, datasetSize)`. Because the ratio is a
pseudorandom probability rather than a fixed periodic schedule, the observed
PUT/GET count in a run can differ slightly from the nominal percentage. The
CSV stores the configured percentages, not separate realized PUT and GET
counters.

| Workload | PUT probability | GET probability | Intended access pattern and question |
|---|---:|---:|---|
| `write-heavy` | 95% | 5% | Mostly new value versions distributed across the preloaded key range; shows sequential WAL-force costs with some point reads. |
| `mixed` | 50% | 50% | Random reads and writes in a balanced mix; shows the combined write and lookup path for this key-range size. |
| `read-heavy` | 5% | 95% | Mostly point lookups over preloaded keys with occasional updates; highlights read-path and implementation/cache effects. |

These are PUT/GET-only profiles: **measured operations do not include DELETE,
FLUSH, or COMPACT**. Each measured GET can return a present value because there
are no benchmark deletes. Flushes are setup/finalization phases or may occur
automatically as a side effect of a PUT crossing the custom memtable threshold.

Dataset keys are `key-0` through `key-(datasetSize-1)`. Initial values are
generated from the configured seed and key ordinal; measured PUT values are
derived from the workload PRNG and operation ordinal. Values are ASCII and
exactly `--value-size` bytes for the recorded configurations. Dataset keys,
initial values, operation kinds, key indexes and PUT values repeat exactly
when the seed/configuration is repeated. The measured iterator is restarted
from the same seed for every run and adapter, so paired LSM/RocksDB runs receive
the same ordered operation sequence. Warm-up uses a separate seed derived by
XOR with a fixed constant.

### Run lifecycle and timing boundaries

Each `(workload, adapter, run)` opens a fresh database directory under a unique
execution ID. The run phases are:

| Phase | What happens | Timed / included in measured throughput and latency? |
|---|---|---|
| Open | Create/open an empty adapter directory; custom DB performs its normal startup work. | Open duration recorded separately; excluded from measured interval. |
| Dataset initialization | PUT every unique key/value once. Custom DB writes force the WAL per successful PUT; automatic threshold flushes, if any, occur inside this phase. | Duration recorded separately; excluded. |
| Warm-up | Execute configured number of operations with the workload mix and separate warm-up seed. | Duration recorded separately; excluded. |
| Warm-up flush | Explicit adapter flush to persist remaining setup/warm-up state. | Duration recorded separately; excluded. |
| Measured operations | Execute exactly `--operations` sequential generated PUT/GET calls. | The loop wall clock supplies elapsed time and throughput; each database call is timed individually for average/percentiles. |
| Final flush | Explicit flush after all measured operations. | Duration recorded separately; excluded from operation throughput and latency. |
| Directory-size walk | Sum regular-file sizes under the run's database directory after final flush. | Not a latency measurement. The reported byte total includes files present then, including WAL and engine metadata. |
| Close | Close the adapter after result collection. | Outside measured operation interval. |

The pre-measurement flush can persist residual dataset entries and warm-up
changes together. It is intentionally outside measured operations. The
measured interval is sequential: generation/loop overhead is included in
`elapsed_nanos`, while per-operation latency starts after the next operation
has been generated and ends when `put` or `get` returns. Thus throughput is
`actual_operations / measured_loop_elapsed_seconds`, and average latency is
the sum of individual adapter-call latencies divided by the actual operation
count. It is expected that average latency and reciprocal throughput are not
identical because loop/generation overhead is in throughput elapsed time but
not in the per-call latency sum.

### Latencies, medians, and CSV

[`LatencySampler.java`](src/main/java/com/geniee/lsmtree/benchmark/LatencySampler.java)
retains at most 50,000 samples using deterministic uniform reservoir sampling.
For up to 50,000 operations, p50 and p99 use all observations. Above that they
are sample estimates; the all-operation mean and elapsed time remain exact.
Percentiles use nearest-rank indexing, `ceil(p * sampleCount) - 1`. **The
runner reports p50 and p99 only; it does not calculate p95.**

Every measured run is printed and appended as one CSV row. The console also
prints median throughput by workload/adapter. Run-level medians sort the
throughputs and select the middle value; for an even run count they average
the two middle values. Tables below report median throughput and, where
shown, the median of the individual run-level average/p50/p99 values; they do
not pool all observations from different runs into a single latency
distribution. Use a fresh CSV path for a different schema or experiment:
existing nonempty output files are appended without schema validation.

The 27 CSV columns are:

```text
workload, adapter, operation_count, actual_operations, dataset_size, seed,
execution_id, run_number, write_percent, read_percent, value_size_bytes,
warmup_operations, elapsed_nanos, throughput_ops_per_second,
average_latency_micros, p50_latency_micros, p99_latency_micros,
latency_sample_count, latency_sample_capacity, database_size_bytes,
open_initialization_nanos, dataset_initialization_nanos, warmup_nanos,
warmup_flush_nanos, final_flush_nanos, durability, database_configuration
```

`actual_operations` counts successful measured adapter calls, not dataset
initialization or warm-up. CSV records each run separately, all specified
settings, each measured interval, the phase timers, latency sample count and
capacity, post-final-flush directory bytes, and textual durability/config
descriptions.

## Chapter 19: RocksDB JNI Baseline

### Dependency and adapter behavior

RocksDB was selected as a mature embedded LSM-tree reference implementation
with a Java JNI API, not as a claim that two differently engineered engines
can be made perfectly equivalent. `pom.xml` keeps `org.rocksdb:rocksdbjni`
**10.4.2** in the opt-in `rocksdb-benchmark` profile. The profile adds
`src/rocksdb-benchmark/java` only during that build and includes the
`RocksDbAdapter`; OS-activated native classifiers supply Windows x64, Linux
x64, or macOS JNI libraries. The ordinary LSM application does not depend on
or call RocksDB.

Example paired invocation (the same operation generator and run configuration
are used for both adapters):

```powershell
.\mvnw.cmd -Procksdb-benchmark `
  '-Dexec.args=--operations 100000 --dataset-size 100000 --seed 42 --runs 3 --warmup 1000 --value-size 100 --workload write-heavy --backend both --database-root target/benchmark-data --csv target/benchmark-scale-write-heavy.csv' `
  compile exec:java
```

The adapter calls `RocksDB.loadLibrary()`, creates default `Options` with
`createIfMissing=true`, opens each new run directory, uses UTF-8 byte arrays
for keys/values, and closes the DB and its options in the adapter's close
method. PUT uses a `WriteOptions` object configured with `sync=true`. The WAL
is not disabled (`disableWAL` remains at RocksDB's default enabled setting),
so the benchmark asks RocksDB to synchronously persist each successful PUT.
The adapter explicitly final-flushes with `FlushOptions.setWaitForFlush(true)`.
No compression, table-format, block-cache, write-buffer, thread-count, or
compaction overrides are supplied. Runtime inspection of the selected JNI
version's default `Options` reports Snappy compression, a 67,108,864-byte
(64 MiB) write buffer, and two maximum write buffers; `tableFormatConfig()`
returns null, leaving RocksDB's table-format defaults in effect. The adapter
does not set a custom block-cache size. The CSV `database_configuration` and
`durability` fields include the adapter's configured settings.

The measured operations are still only PUT/GET; the adapter exposes no DELETE
operation to the workload generator. Initialization, warm-up, final flush and
per-run directory layout match the LSM adapter. RocksDB receives the same
unique keys, same initial values, same ordered measured operations, same PUT
values and same seed. Each engine/run gets its own fresh directory.

### Comparison boundaries

The LSM engine appends its own checksummed WAL records and calls
`FileChannel.force(true)` for each successful PUT/DELETE before the method
returns. RocksDB uses its WAL by default and requests synchronous PUT writes
with `WriteOptions.sync=true`. These settings target comparable acknowledged
write durability, but they are **not identical guarantees**: WAL record
formats, synchronization implementations, file metadata, filesystem behavior,
buffering and internal group/background work differ. The benchmark does not
alter the custom DB's durability behavior to improve its throughput.

| Concern | Custom engine | RocksDB adapter used here |
|---|---|---|
| API concurrency | Public DB methods are synchronized; one client call is in flight at a time. | The benchmark client is also sequential, but the library has its own internal concurrency/background behavior. |
| Write path | Java `TreeMap` memtable plus append-only custom WAL; force on every successful PUT/DELETE. | Native RocksDB write path and WAL; per-PUT `sync=true`. |
| Sorted files/index | Flat custom SSTable records, a sparse key/offset sidecar, and Bloom sidecar; DB probes each table and resolves sequence numbers. | RocksDB's configured default table format and indexes; no custom SSTable layout is imposed. |
| Cache/memory | Java objects and memtable; no explicit custom block cache. | JNI/native memory and RocksDB default cache/table options; no custom cache size is set by this adapter. |
| Startup validation | Custom open scans and validates SSTable records and sidecars. | RocksDB performs its own open/recovery; startup cost is not benchmarked separately. |
| Compaction/background work | Custom compaction is synchronous/manual; benchmark does not explicitly compact. | RocksDB defaults may schedule background flush/compaction; the adapter does not disable or tune them. |
| Compression | Custom output format does not apply compression. | `Options.compressionType()` reports the JNI default `SNAPPY_COMPRESSION`; the adapter does not override it. |

Per-write sync, Java-vs-native implementation, data structures, table formats,
point-read paths, startup validation, default buffering/cache settings, and
background work can all affect the result. Those are plausible explanatory
factors, not isolated causal measurements. Directory byte totals are not
directly comparable: the custom WAL is retained after flush, whereas RocksDB
may remove obsolete WAL files; implementation-specific metadata also differs.

The native library was successfully loaded on the recorded Windows x64 / Java
27 runtime. An earlier run without the platform classifier failed to load
`librocksdbjni-win64.dll`; no comparison figures came from that attempt. The
successful JNI run emitted a restricted-native-access warning on Java 27.

## Chapter 20: Benchmark Results and Performance Analysis

### Environment and experiment configurations

The experiments were run on the following local system:

| Item | Observed value |
|---|---|
| OS | Windows 11 Pro x64, version `10.0.26300` |
| CPU | 13th Gen Intel Core i5-13420H, 8 cores / 12 logical processors |
| Memory | 16,473,976 KiB visible to Windows (about 15.71 GiB) |
| Storage inventory | WD Blue SN580 500 GB NVMe SSD and HFS512GEJ9X110N ~512 GB SSD; the workspace's backing device was not mapped |
| Runtime used for tests/benchmarks | Oracle Java 27, build `27+35-2325` |
| Project target | Java 17 (`java.version` in Maven) |
| Maven | 3.10.1 |
| RocksDB JNI | 10.4.2 with Windows x64 native classifier |

Both experiments used seed 42, 100-byte ASCII values, three measured runs per
workload/adapter, and a 4 MiB custom memtable threshold, sparse-index interval
128, and Bloom FPP 0.01. The pilot used 1,000 operations, 1,000 unique keys,
and 100 warm-up operations. The scale run used 100,000 measured operations,
100,000 unique keys, and 1,000 warm-up operations; it measured write-heavy
only. Workload percentages are PRNG probabilities. Every measured operation
count matched the requested count. Each run's latency sample count was 1,000
for the pilot and the 50,000-sample capacity for the scale run.

Runs are sequential and run order, OS cache state, JVM/JIT state, machine
load, and storage behavior were not controlled or reset. CSV retains exact
per-run elapsed time, throughput, average/p50/p99 latency, directory bytes,
and configuration. P50/p99 values for runs above 50,000 operations are based
on the bounded reservoir; per-run averages and throughput use all operations.

### Historical small benchmark

The previous report recorded one custom-DB-only run of 1,000 operations over
100 keys, with seed 42: 1,751.28 / 2,687.80 / 8,504.06 ops/s for
write-heavy / mixed / read-heavy. It had no repeated-run median, paired
baseline, or retained raw CSV. These historical figures are preserved for
context; they were not reproduced by the current pilot and must not be
compared directly with the new method.

### Paired 1,000-operation pilot

This pilot covers all workload profiles at 1,000 operations over 1,000 keys;
it is useful as a small paired smoke/performance observation but has substantial
timer and operating-system noise. The entries under “run throughput” list all
three measured runs. Median latency columns are medians of the three
run-level statistics, not pooled percentiles.

| Workload | Adapter | Run throughput (ops/s) | Median throughput | Median avg (us) | Median p50 (us) | Median p99 (us) | Median directory bytes |
|---|---|---:|---:|---:|---:|---:|---:|
| Write-heavy | LSM | 2,810.27 / 3,111.91 / 3,116.76 | 3,111.91 | 316.39 | 279.60 | 1,057.70 | 502,921 |
| Write-heavy | RocksDB | 3,274.77 / 2,842.76 / 3,354.07 | 3,274.77 | 302.50 | 277.10 | 674.80 | 86,793 |
| Mixed | LSM | 2,214.86 / 2,189.62 / 2,211.04 | 2,211.04 | 450.20 | 364.30 | 1,115.90 | 398,654 |
| Mixed | RocksDB | 5,793.92 / 5,385.06 / 6,429.26 | 5,793.92 | 170.74 | 60.20 | 637.50 | 77,183 |
| Read-heavy | LSM | 1,712.12 / 1,741.27 / 1,777.18 | 1,741.27 | 573.14 | 540.40 | 1,431.30 | 284,952 |
| Read-heavy | RocksDB | 53,949.36 / 56,289.83 / 54,160.03 | 54,160.03 | 17.97 | 2.90 | 384.70 | 64,349 |

The LSM median throughput was lower in all three pilot workloads. RocksDB
read-heavy p50 latency was only a few microseconds in this local run, while
the custom engine's point-read path is serialized and searches its Java
memtable/SSTable representation. These are measurements of this setup, not
universal engine rankings or an isolated explanation.

### Paired 100,000-operation write-heavy experiment

The retained scale run used 100,000 measured operations over 100,000 unique
keys, 100-byte values, seed 42, 1,000 warm-up operations, and three measured
runs per adapter. Each row represents 100,000 actual measured calls.

| Adapter | Run throughput (ops/s) | Median throughput | Median avg (us) | Median p50 (us) | Median p99 (us) | Median directory bytes |
|---|---:|---:|---:|---:|---:|---:|
| LSM | 2,821.04 / 2,989.84 / 2,857.46 | 2,857.46 | 348.98 | 277.50 | 1,169.90 | 53,332,181 |
| RocksDB | 3,253.84 / 3,292.83 / 3,151.10 | 3,253.84 | 306.23 | 279.70 | 667.70 | 3,932,454 |

RocksDB's measured median throughput was about 13.9% higher in this paired
configuration. Median p50 was similar, while RocksDB's observed median p99
was lower. The custom directory was much larger, but its retained WAL makes
the sizes especially non-equivalent; this is not a normalized storage
efficiency result. Per-run values varied, so the median is reported rather
than selecting the best run.

### Per-run elapsed time and latency evidence

The following rows contain every retained run's elapsed time, throughput,
average, p50, p99 and directory-byte count. Latencies are microseconds;
directory bytes are post-final-flush. The CSVs retain additional precision.

| Experiment | Workload | Adapter | Run | Elapsed (ms) | Throughput (ops/s) | Avg (us) | p50 (us) | p99 (us) | Directory bytes |
|---|---|---|---:|---:|---:|---:|---:|---:|---:|
| Pilot | Write-heavy | LSM | 1 | 355.837 | 2,810.27 | 348.25 | 286.30 | 1,324.10 | 502,921 |
| Pilot | Write-heavy | LSM | 2 | 321.346 | 3,111.91 | 316.18 | 266.60 | 1,057.70 | 502,921 |
| Pilot | Write-heavy | LSM | 3 | 320.846 | 3,116.76 | 316.39 | 279.60 | 943.30 | 502,921 |
| Pilot | Write-heavy | RocksDB | 1 | 305.365 | 3,274.77 | 302.50 | 277.10 | 674.80 | 90,068 |
| Pilot | Write-heavy | RocksDB | 2 | 351.771 | 2,842.76 | 348.17 | 302.40 | 724.30 | 86,793 |
| Pilot | Write-heavy | RocksDB | 3 | 298.146 | 3,354.07 | 295.53 | 270.60 | 640.40 | 86,793 |
| Pilot | Mixed | LSM | 1 | 451.496 | 2,214.86 | 449.64 | 353.80 | 1,115.90 | 398,654 |
| Pilot | Mixed | LSM | 2 | 456.700 | 2,189.62 | 454.61 | 364.30 | 1,114.40 | 398,654 |
| Pilot | Mixed | LSM | 3 | 452.276 | 2,211.04 | 450.20 | 365.20 | 1,119.70 | 398,654 |
| Pilot | Mixed | RocksDB | 1 | 172.595 | 5,793.92 | 170.74 | 45.20 | 637.50 | 77,183 |
| Pilot | Mixed | RocksDB | 2 | 185.699 | 5,385.06 | 183.97 | 67.10 | 654.20 | 77,183 |
| Pilot | Mixed | RocksDB | 3 | 155.539 | 6,429.26 | 153.90 | 60.20 | 518.30 | 77,183 |
| Pilot | Read-heavy | LSM | 1 | 584.070 | 1,712.12 | 582.95 | 540.40 | 1,486.60 | 284,952 |
| Pilot | Read-heavy | LSM | 2 | 574.295 | 1,741.27 | 573.14 | 542.30 | 1,431.30 | 284,952 |
| Pilot | Read-heavy | LSM | 3 | 562.690 | 1,777.18 | 561.37 | 533.90 | 1,262.90 | 284,952 |
| Pilot | Read-heavy | RocksDB | 1 | 18.536 | 53,949.36 | 18.11 | 2.90 | 386.80 | 64,349 |
| Pilot | Read-heavy | RocksDB | 2 | 17.765 | 56,289.83 | 17.34 | 2.90 | 384.70 | 64,349 |
| Pilot | Read-heavy | RocksDB | 3 | 18.464 | 54,160.03 | 17.97 | 3.00 | 378.00 | 64,349 |
| Scale | Write-heavy | LSM | 1 | 35,447.879 | 2,821.04 | 353.07 | 279.10 | 1,203.00 | 53,332,181 |
| Scale | Write-heavy | LSM | 2 | 33,446.647 | 2,989.84 | 333.47 | 269.50 | 1,169.90 | 53,332,181 |
| Scale | Write-heavy | LSM | 3 | 34,996.175 | 2,857.46 | 348.98 | 277.50 | 1,164.80 | 53,332,181 |
| Scale | Write-heavy | RocksDB | 1 | 30,732.950 | 3,253.84 | 306.23 | 279.70 | 667.70 | 3,932,434 |
| Scale | Write-heavy | RocksDB | 2 | 30,369.053 | 3,292.83 | 302.63 | 276.50 | 647.50 | 3,932,454 |
| Scale | Write-heavy | RocksDB | 3 | 31,734.918 | 3,151.10 | 316.23 | 282.90 | 698.40 | 3,932,454 |

### Raw evidence and unavailable measurements

The exact run-level records are retained in
[`benchmark-pilot-results.csv`](benchmark-pilot-results.csv) (18 run rows) and
[`benchmark-scale-write-heavy.csv`](benchmark-scale-write-heavy.csv) (6 run
rows). They include each run's elapsed time, throughput, average/p50/p99,
operation count, size, seed, ratios, value size, phase times, durability and
configuration.

No 1,000,000-operation performance run is represented here. The runner accepts
that configuration and its test verifies parsing, but it was not run for this
report. Each 100,000-operation write-heavy measured interval took roughly
30–35 seconds per run. At the observed rates, a paired three-run
million-operation write-heavy experiment would take on the order of half an
hour for measured operations alone, plus initialization and flush work; this
is a scheduling estimate, not a benchmark result. No result is extrapolated
from the 100k data.
Mixed/read-heavy workloads at 100,000 keys were also not measured. The pilot's
mixed/read-heavy results are specifically 1,000 operations over 1,000 keys.

### Interpretation and systems trade-offs

The custom engine's per-write `FileChannel.force(true)` is a deliberate
durability cost, and its synchronized DB methods serialize even the
single-client benchmark. Its simple Java `TreeMap`, flat SSTables,
per-table lookup and full validation on open are educationally inspectable,
but not optimized like RocksDB's native implementation. RocksDB also uses
library-default buffering, cache and background behavior which the benchmark
does not disable or normalize. These implementation differences are plausible
contributors to the measured gaps; this experiment did not isolate causal
factors.

The benchmark shows the custom engine can be exercised reproducibly at
100,000 measured operations and 100,000 keys, and makes throughput/latency
costs visible. It does not show production performance, controlled device
latency, scaling beyond this data point, delete cost against RocksDB, or
competitive performance. The value of the comparison is transparent
measurement and architectural learning, including the cases where the
educational implementation is slower.

## Chapter 21: Randomized Child-JVM Crash-Recovery Test

### Worker and parent protocol

The long-running scenario lives in
[`RandomizedCrashRecoveryIT.java`](src/test/java/com/geniee/lsmtree/entity/RandomizedCrashRecoveryIT.java)
and starts
[`RandomizedCrashProcessWorker.java`](src/test/java/com/geniee/lsmtree/entity/RandomizedCrashProcessWorker.java)
as a separate JVM. The worker opens a temporary database with an 8 KiB
memtable threshold. It first performs PUT, GET, UPDATE, DELETE, FLUSH and
COMPACT once each, then loops until killed. The loop uses a seeded PRNG over
512 possible keys: nominally 55% PUT-or-UPDATE, 20% DELETE, 17% GET, 4% FLUSH
and 4% COMPACT. It decides PUT versus UPDATE from keys written/deleted in
that child. It also triggers a manual flush after every 32 loop operations and
compaction after every 64; threshold-triggered flushes can occur during puts.
Compaction can be a no-op if fewer than two tables exist.

For each operation the worker writes a line-based `BEGIN` message containing
sequence, operation, key and value before calling the DB method. If the method
returns successfully, it writes the matching `ACK`. Keys and values in
protocol messages are URL-safe Base64 encoded. The parent verifies sequence
and exact BEGIN/ACK pairing. An operation is counted as acknowledged only
after the parent receives its ACK; it is not inferred from the child WAL or
database contents.

The parent maintains final values for acknowledged PUT/UPDATE and DELETE
operations in stream order, plus the set of touched keys. It writes received
ACK lines to `acknowledgments.log` and BEGIN lines to
`operation-starts.log` in the trial diagnostics directory, **outside** the
child's `database` subdirectory. This independent model is the expected state
after recovery; it does not depend on reading possibly damaged database
metadata to decide what should have been written.

### Timing, termination, and recovery assertions

The parent waits for `READY`, then chooses a seeded delay between half the
configured `crash.runtimeMillis` and that upper bound. `crash.runtimeMillis`
defaults to 2,000 ms and must be at least 200; `crash.trials` defaults to 3
and must be at least 2; `crash.seed` defaults to 42. Each trial seed is
`baseSeed + trial - 1`. Once the delay expires, the parent confirms the
process has not already exited and calls `Process.destroyForcibly()`, waits
for process exit, and reads all protocol output delivered before termination.
Elapsed-before-kill includes child startup/READY time as well as the randomized
post-READY delay; both are recorded separately in the CSV.

The parent reopens the database and compares every key touched by an
acknowledged mutation with the parent-side final value (or absence after
DELETE). A final BEGIN without a matching ACK is not counted. If that
unacknowledged operation is a PUT/UPDATE/DELETE, the checker allows either the
last acknowledged value or that possible in-flight mutation outcome for its
key. An unacknowledged GET/FLUSH/COMPACT does not change the expected logical
key state. This tolerance reflects that DB work might have returned before
the ACK reached the parent; it does not weaken checks for acknowledged
mutations, unexpected values, missing acknowledged values, or resurrected
deleted keys.

After checking recovered keys, the parent writes a new probe key, reads it
back, deletes it, confirms absence, and flushes. Recovery exceptions or
mismatches fail the test and are recorded. The child must have acknowledged
all six operation kinds, remain alive until parent termination, and exit with
a nonzero code. The latest Windows run returned code 1 after the forcible
termination. On failure, trial diagnostics (ACK journal, starts journal,
child stderr, trial summary and recovery failure) remain in the trial
directory; successful temporary DBs are removed.

Run the opt-in scenario using Failsafe:

```powershell
.\mvnw.cmd -Pcrash-tests '-Dcrash.trials=3' `
  '-Dcrash.runtimeMillis=1000' '-Dcrash.seed=92001' verify
```

### Final recorded trial results

The most recent run used base seed 92001 and produced the following three
trials. The operation-count order is PUT / UPDATE / DELETE / GET / FLUSH /
COMPACT. “Last BEGIN without ACK” means the parent saw its start record but no
matching ACK; it does not prove the DB was still executing that operation at
the exact kill instant.

| Seed | Trial | ACKs | Operation counts | Random delay (ms) | Elapsed from launch to kill (ms) | Last BEGIN without ACK | Exit code | Recovery |
|---:|---:|---:|---|---:|---:|---|---:|---|
| 92001 | 1 | 139 | 70 / 3 / 32 / 17 / 10 / 7 | 572 | 744 | COMPACT, sequence 140 | 1 | PASS |
| 92002 | 2 | 254 | 122 / 14 / 55 / 39 / 16 / 8 | 855 | 1,034 | FLUSH, sequence 255 | 1 | PASS |
| 92003 | 3 | 132 | 62 / 3 / 24 / 23 / 12 / 8 | 671 | 847 | FLUSH, sequence 133 | 1 | PASS |
| **Total** | **3 trials** | **525** | — | — | — | — | — | **3/3 recovered and remained usable** |

The machine-readable rows are in
[`crash-test-results.csv`](crash-test-results.csv). The raw test output and
Failsafe report recorded one passing integration-test method covering all
three trials.

## Chapter 22: What the Crash Evidence Establishes

The randomized test demonstrates that, in these three trials on this host,
forcibly terminating a child JVM during an active operation loop did not lose
any operation that had been acknowledged by the parent. It also checked the
final parent-modeled state for updates/deletes and successful database use
after recovery. The earlier process-crash tests separately verify recovery
after selected completed writes, flushes and compaction.

The test uses `Process.destroyForcibly()` against the child process while the
operating system and storage stack remain running. It therefore tests
process-level interruption and reopen from files visible to the same OS. It
does **not** simulate:

- an operating-system crash or kernel panic;
- loss of machine power or volatile device/controller caches;
- storage-device failure, torn sectors or media errors;
- arbitrary filesystem corruption, directory-entry loss or hardware faults;
- every internal instruction, WAL byte boundary, SSTable publication step or
  compaction deletion point.

An acknowledged mutation is checked strictly against the independent parent
journal. An unacknowledged mutation may be present or absent depending on when
termination occurred; the test permits only the explicitly possible state of
that final unacknowledged mutation. These trials are randomized process-crash
evidence, not formal verification, exhaustive state exploration, or proof of
hardware durability.

## Chapter 23: Limitations and Future Improvements

### Current limitations and consequences

- **Unbounded WAL:** flush advances a checkpoint but does not truncate or
  rotate the WAL. Disk usage grows with all operations, and open decodes the
  entire log into memory before applying the checkpoint filter.
- **Full SSTable validation on open:** every table's data records and sidecar
  relationships are scanned before the DB becomes available. This detects
  malformed files but can make startup cost grow with stored data; startup
  latency is not separately benchmarked.
- **Serialized custom DB API:** synchronized public calls protect a simple
  total order but prevent parallel DB-level reads/writes. The benchmark is
  also a single sequential client and says nothing about concurrent
  throughput.
- **Manual custom compaction:** the public compaction path synchronously
  merges all currently discovered SSTables and does not flush pending
  memtable entries first. Large compactions can block calls and materialize
  the merged winner map in memory.
- **Simple storage/read structure:** custom SSTables are flat record files
  with sparse-index and Bloom sidecars, not block-compressed/indexed files.
  Point reads can visit multiple tables; there is no custom block cache.
- **Limited data model/API:** only string point GET/PUT/DELETE is exposed.
  There are no range scans, transactions, replication, or network key-value
  protocol.
- **Single directory owner:** file locking rejects a second DB owner for the
  same directory; there is no multi-process coordination.
- **Benchmark coverage:** all workloads were paired at 1,000 operations over
  1,000 keys; only write-heavy was paired at 100,000 operations over 100,000
  keys. One million operations, large mixed/read-heavy, DELETE workload
  comparison, concurrent clients, and p95 latency were not measured or
  implemented in the runner.
- **External comparison limits:** RocksDB settings are mostly defaults; sync
  writes are comparable in intent but not identical to custom WAL force.
  Compression, cache and background behavior differ and are not normalized.
- **Reliability boundary:** process-crash trials do not certify OS/power-loss
  durability, filesystem behavior or storage hardware.
- **Runtime matrix:** this report's current validation uses Microsoft OpenJDK
  17.0.21.1 on Windows 11 Pro x64. Earlier benchmark data was collected using
  a different Java runtime and remains labeled with its original environment.
- **Legacy compatibility test gap:** the SSTable v1 reader exists but has no
  handcrafted v1 fixture in the test suite.

### Realistic future work

Prioritize a crash-safe manifest/checkpoint design before WAL rotation;
stream compaction output to bound peak heap; add controlled 1M-operation and
large mixed/read-heavy experiments if runtime budgets permit; and add
well-defined filesystem fault injection for publication/recovery paths.
Background/leveled compaction, range scans, broader metrics and a Java 17
runtime CI job are separate improvements. None is claimed as implemented.

## Chapter 24: Learning Guide and Interview Preparation

### Recommended source-reading order

1. Read `Memtable.Entry` and map operations in [`Memtable.java`](src/main/java/com/geniee/lsmtree/entity/Memtable.java).
2. Read WAL encoding and recovery in [`WriteAheadLog.java`](src/main/java/com/geniee/lsmtree/entity/WriteAheadLog.java).
3. Read SSTable record encoding, `open`, `get`, sidecar validation and cursor in [`SSTable.java`](src/main/java/com/geniee/lsmtree/entity/SSTable.java).
4. Read `DB.open`, write/read methods, flush, and compaction in [`DB.java`](src/main/java/com/geniee/lsmtree/entity/DB.java).
5. Follow `DBTest`, `SSTableTest`, `ProcessCrashRecoveryTest`,
   `RandomizedCrashRecoveryIT`, and `DBConcurrencyTest`.
6. Read [`DatabaseCli.java`](src/main/java/com/geniee/lsmtree/cli/DatabaseCli.java)
   and [`DatabaseBenchmark.java`](src/main/java/com/geniee/lsmtree/benchmark/DatabaseBenchmark.java)
   as DB clients; then inspect `BenchmarkWorkload`, `LatencySampler`, the
   adapter interface, and the optional `RocksDbAdapter`.

### Concepts to master

Understand the distinction between an operation log and a sorted snapshot; why immutable files make index construction and merge easier; how sequence numbers establish logical recency independent of filename order; why tombstones must survive until older copies are excluded; how Bloom negatives differ from positives; and why checksums, atomic renames, file locks and force calls each solve different problems.

### Interview questions with implementation-specific answers

**Why choose an LSM-tree here?**  
It demonstrates write batching: append to a WAL, update a sorted in-memory map, then create immutable sorted files. This is a learning design, not an empirically proven win against B-trees in this workload.

**Why have both a WAL and memtable?**  
The memtable gives fast current reads and sorted flush input but is volatile. The WAL records recoverable operations. In this DB, append and memtable apply happen before `force(true)`; successful return follows the force.

**Why are SSTables immutable?**  
An SSTable is a sorted snapshot; immutability avoids in-place record coordination and permits straightforward sequential merge. New values go to a new memtable/table, with version selection handling duplicates.

**What is a tombstone?**  
A versioned DELETE marker. It makes older values logically absent. This code keeps tombstones in partial compaction; full compaction uses a safe replacement before dropping them.

**How does the Bloom filter work?**  
It sets `k` positions in an `m`-bit array for each key. A zero at any queried position proves absence; all ones only suggest presence. The implementation uses FNV-1a and SplitMix-derived double hashing; positives still go through SSTable lookup.

**How does the sparse index help?**  
It stores one key/byte offset every interval (default 16). Binary search finds the floor key; `FileChannel` scanning starts there rather than at byte 32. One test measures 8 record reads versus 56 without the index for a particular lookup.

**What if a key exists in multiple SSTables?**  
The DB considers candidates and selects greatest per-record sequence; for equal disk sequences, higher table ID wins. An equal-sequence memtable record remains preferred.

**How does compaction work?**  
Each table provides a sorted cursor. A priority queue merges the smallest next key; equal-key records are compared by sequence; one winning entry is placed in sorted output. Output gets fresh sidecars. Old files are removed only after output creation.

**What if the process crashes during a write?**  
After a successful DB method return, WAL force has been requested. The
deterministic child-process suite checks selected completed writes; the
randomized suite independently records parent-received acknowledgments and
checks those mutations after termination. A final BEGIN without ACK is
handled as a possible unacknowledged operation. An incomplete trailing WAL
record is truncated; a complete invalid record fails open. No test establishes
physical power-loss guarantees or identifies a particular interrupted WAL
instruction.

**What if it crashes during compaction?**  
The intended install order creates replacement before deleting old files, so
recovery can discover duplicate copies and sequence numbers choose a winner.
The fixed child-process scenario halts after `compact()` returns. The
randomized worker also runs compactions while the parent can terminate it, but
the recorded BEGIN/ACK protocol does not prove a kill occurred inside the
compaction method or its file-install/deletion steps.

**Define read, write and space amplification here.**  
Read amplification is the number of tables/records examined for one logical lookup; Bloom and sparse index reduce work. Write amplification is repeated persistence of a logical value through WAL, flush, and compaction. Space amplification is extra bytes in obsolete versions, sidecars, temporary replacement copies, and retained WAL. One record-scan comparison and sequential paired benchmark runs are measured, but amplification ratios, startup cost, concurrent throughput, and physical-device latency are not measured.

**What are the main limitations?**  
Unbounded WAL, full startup validation/replay costs, serialized API, manual
all-table compaction, no range scans/transactions/network KV API, bounded
benchmark coverage, non-identical RocksDB settings, and no physical-power-loss
or hardware fault evidence.

### Common storage-engine bugs to watch for

- Clearing the memtable before a complete SSTable is installed.
- Reusing a sequence after restart when WAL is empty but SSTables have a higher checkpoint.
- Returning an old table’s value without comparing its sequence to a newer tombstone.
- Dropping a tombstone while an unselected table can still contain an older value.
- Trusting corrupt sidecars as authoritative data.
- Treating a truncated final WAL record the same as a corrupt complete record.
- Deleting source SSTables before a replacement is fully validated.
- Reporting `force()` as proof of physical power-loss survival.

## Chapter 25: Complete End-to-End Example

This example uses the CLI and the actual sequence/checkpoint rules. It illustrates the logical state; it does not assert exact file sizes.

### Process 1: write, update, delete, flush

```text
PUT user:42 Ada
PUT cart:7 book
PUT user:42 Grace
DELETE cart:7
FLUSH
```

| Operation | WAL | Memtable after operation |
|---|---|---|
| PUT user:42 Ada | PUT seq 1 | user:42 = Ada(seq 1) |
| PUT cart:7 book | PUT seq 2 | cart:7 = book(seq 2), user:42 = Ada(seq 1) |
| PUT user:42 Grace | PUT seq 3 | cart:7 = book(seq 2), user:42 = Grace(seq 3) |
| DELETE cart:7 | DELETE seq 4 | cart:7 = tombstone(seq 4), user:42 = Grace(seq 3) |
| FLUSH | Still records 1–4 | Empty after successful install |

The first SSTable contains the sorted current entries: `cart:7 TOMBSTONE(seq 4)`, `user:42 VALUE("Grace", seq 3)`. Its checkpoint is sequence 4. The WAL remains unchanged on disk.

### Process 2: reopen and create a newer table

After restarting with the same data directory, open discovers SSTable 1, obtains checkpoint 4, reads the WAL, and does not reapply sequences 1–4. The recovered memtable starts empty.

```text
GET user:42
```

The memtable misses; SSTable 1’s Bloom filter says possibly present; the sparse index points to a record offset (for a two-record table, its default interval produces the first-key entry); the scan finds Grace at sequence 3. `GET cart:7` finds a tombstone and returns not found.

Now:

```text
PUT user:42 Lin
PUT cache:3 warm
FLUSH
```

The new operations receive sequences 5 and 6. SSTable 2 stores `cache:3 VALUE("warm", seq 6)` and `user:42 VALUE("Lin", seq 5)`, checkpoint 6. WAL has sequences 1–6; memtable is empty.

`GET user:42` considers both SSTables. It may read Lin from newer table 2 and Grace from table 1; sequence 5 wins over 3. `TRACE GET user:42` exposes those per-file decisions and scan counts.

### Delete and safe full compaction

```text
DELETE user:42
FLUSH
COMPACT
STATUS
```

DELETE receives sequence 7; after flush, SSTable 3 stores `user:42 TOMBSTONE(seq 7)` and checkpoint 7. Compaction now has three SSTables. It merges sorted records and selects the sequence-7 tombstone for `user:42`, the sequence-6 `cache:3` value, and the sequence-4 `cart:7` tombstone.

Because all current SSTables are selected, the implementation first installs a replacement retaining tombstones. It then installs a tombstone-free table containing the surviving `cache:3` record, removes old input tables, and finally removes the tombstone-preserving intermediate. Newest visible set now contains only `cache:3`.

`STATUS` reports one SSTable, no current memtable entries, WAL bytes (the WAL remains untruncated), last sequence 7 and checkpoint 7. Exact byte values depend on keys, values and sidecar encoding.

### Final reopen

After `EXIT` closes the DB, start it again with the same path:

```text
GET cache:3
GET user:42
GET cart:7
```

Open discovers the compacted table and checkpoint 7; WAL sequences 1–7 are skipped for application. `cache:3` returns `warm`; `user:42` and `cart:7` are absent because no older input SSTables remain. This is the intended end-to-end relationship among WAL sequencing, snapshots, tombstones, compaction and recovery.
