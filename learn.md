# Learn This LSM-Tree Database

This guide is a slow, source-grounded course for understanding the complete
project. It assumes you know Java syntax, but does not assume that you know
databases, storage engines, file formats, or performance testing.

The goal is not to memorize every method. The goal is to build a correct mental
model, follow one operation through the code and onto disk, then explain how
recovery reconstructs the same logical state.

## How to use this guide

Treat this as a several-week workbook, not a document to skim once. Keep the
repository open in VS Code. For each topic:

1. Read the explanation in this guide.
2. Open the linked class and read the named methods in order.
3. Run the small example or test command.
4. Draw the data flow by hand before looking at the diagrams again.
5. Answer the checkpoint questions without copying the paragraph above them.

The project’s existing [technical report](doc.md) records format details,
measurements, test evidence, and limitations. The [README](README.md) is the
short operational entry point. This guide focuses on building understanding
from first principles.

## A suggested five-week route

You can go faster, but do not skip the exercises. Each week can be split into
three or four short study sessions.

| Week | Main question | Read and do |
|---|---|---|
| 1. Orientation | What does this program promise, and where does each job live? | Explore the project map, run the tests, use the CLI, trace a `put` and `get` at the API boundary. |
| 2. Memory and logging | How can a successful write survive a process restart? | Study Java `Map`, `TreeMap`, `Optional`, `FileChannel`, the memtable, and WAL append/replay. |
| 3. Sorted disk files | How are values found without scanning every byte? | Study SSTable creation and reading, checksums, sparse indexes, and Bloom filters. |
| 4. Versions and maintenance | How do updates and deletes work across immutable files? | Trace sequence-number precedence, tombstones, flush, and full versus partial compaction. |
| 5. Evidence and limits | What do the tests and measurements actually prove? | Study CLI/benchmark/crash harnesses, run the optional profiles, and write down verified facts versus hypotheses. |

Set aside time after each week to explain the design aloud using only your own
diagram. If a drawing requires phrases like "the newest file wins" without
mentioning sequence numbers and tombstones, revisit the read and compaction
chapters.

---

# Part I - A map of the project

## 1. What the database is

This is a local, persistent key-value store. A caller gives the database a
string key and a string value:

```java
db.put("customer:42", "Mina");
```

Later, a caller can ask for that key:

```java
Optional<String> value = db.get("customer:42");
```

The API also supports deleting a key, explicitly flushing in-memory entries to
disk, compacting existing disk tables, inspecting status, and tracing a read.
The database is used through Java code, a command-line client, and a benchmark.
It is a standalone Maven application, not a web server.

The top-level storage API and most of the coordination live in
[DB.java](src/main/java/com/geniee/lsmtree/entity/DB.java). The engine is
deliberately small enough that you can follow the path of a write from the
public API into files.

## 2. What an LSM-tree means here

LSM is short for **Log-Structured Merge**. The project follows this broad
pattern:

1. Append each change to a sequential write-ahead log.
2. Apply the newest state to a sorted in-memory map.
3. When that map reaches an approximate size threshold, write its sorted
   contents to an immutable disk table.
4. Later, merge multiple immutable tables to reduce old versions and file
   count.

This design turns many small random updates into sequential log appends and
periodic sorted-file writes. It also creates extra work: a key may exist in
memory and in several disk tables, so reads must decide which version is
newest. Compaction performs cleanup, but can be expensive.

This project is an educational engine. It does not have background
compaction, replication, multi-key transactions, WAL rotation, a range-scan
API, or a network database endpoint. Those omissions are important when you
compare it with production systems.

## 3. A source tree tour

The main code is grouped by responsibility:

| File or area | What to look for |
|---|---|
| [DB.java](src/main/java/com/geniee/lsmtree/entity/DB.java) | Public API, lifecycle, single-owner locking, replay, version selection, flush, compaction, status and trace. |
| [WriteAheadLog.java](src/main/java/com/geniee/lsmtree/entity/WriteAheadLog.java) | WAL byte encoding, checksums, sequence allocation, recovery and file locking. |
| [Memtable.java](src/main/java/com/geniee/lsmtree/entity/Memtable.java) | Sorted in-memory map, entries, tombstones, snapshot and approximate memory estimate. |
| [SSTable.java](src/main/java/com/geniee/lsmtree/entity/SSTable.java) | Immutable data-file creation, validation, record reading, sidecars and sorted cursors. |
| [SparseIndex.java](src/main/java/com/geniee/lsmtree/entity/SparseIndex.java) | Binary-searchable key-to-byte-offset samples. |
| [BloomFilter.java](src/main/java/com/geniee/lsmtree/entity/BloomFilter.java) | Probabilistic "possibly present" / "definitely absent" checks. |
| [DatabaseCli.java](src/main/java/com/geniee/lsmtree/cli/DatabaseCli.java) | Text command parsing and output. It delegates storage work to `DB`. |
| [DatabaseBenchmark.java](src/main/java/com/geniee/lsmtree/benchmark/DatabaseBenchmark.java) | Workload orchestration, phase timing, run results, CSV and console summaries. |
| [BenchmarkWorkload.java](src/main/java/com/geniee/lsmtree/benchmark/BenchmarkWorkload.java) | Seeded generation of PUT/GET choices, keys and values. |
| [DatabaseBenchmarkAdapter.java](src/main/java/com/geniee/lsmtree/benchmark/DatabaseBenchmarkAdapter.java) | Small interface that lets the benchmark call different engines. |
| [LatencySampler.java](src/main/java/com/geniee/lsmtree/benchmark/LatencySampler.java) | Bounded memory sampling for percentile estimates. |
| [RocksDbAdapter.java](src/rocksdb-benchmark/java/com/geniee/lsmtree/benchmark/RocksDbAdapter.java) | Optional JNI comparison adapter, only compiled with its Maven profile. |
| [pom.xml](pom.xml) | Java target, dependencies, Maven plugins, and opt-in profiles. |

Tests live below `src/test/java`. Most are fast Surefire tests. The
randomized child-JVM test is a Failsafe integration test enabled separately.
The two directories have distinct jobs:

```text
src/main/java/       code used by the normal application
src/rocksdb-benchmark/ optional comparison-only code
src/test/java/       tests and child-process test workers
```

The `entity` package is the storage engine. `cli` and `benchmark` are clients
of that engine. The optional `RocksDbAdapter` is not part of the LSM-tree
implementation.

## 4. Java ideas you will see repeatedly

### Objects and ownership

An object owns state when it keeps fields that describe a resource or data
structure. A `DB` instance owns a WAL object, a memtable, open SSTable objects,
sequence counters, and file locks. This means `DB` coordinates those
resources; it does not mean every byte lives inside the `DB` object.

### Interfaces and adapters

An interface specifies methods without saying how they are implemented.
`DatabaseBenchmarkAdapter` describes the small set of operations the
benchmark needs. The `LsmAdapter` calls this project’s `DB`; the optional
`RocksDbAdapter` calls RocksDB. The benchmark can then reuse its setup and
operation generator.

### Records and enums

Java records such as `Memtable.Entry` bundle named values into a small
immutable object. Enums such as `EntryType.VALUE` and `EntryType.TOMBSTONE`
make a finite set of states explicit. They are easier to reason about than
unexplained integer flags.

### `Optional`

`Optional<String>` represents either a value or its absence. An absent key and
a deleted key both appear as empty to a normal caller, even though internally
a tombstone must remain visible long enough to hide older values.

### Exceptions

File operations can fail. The engine surfaces `IOException` instead of
silently pretending that a write or open succeeded. A thrown write does not
always prove that no state changed: the operation may already have reached
the WAL or memtable before a later step failed.

### `try`-with-resources

Code such as:

```java
try (DB db = DB.open(path)) {
    db.put("k", "v");
}
```

automatically calls `close()` even if the body throws. This is important for
releasing file locks and channels. The same pattern is used for files,
database objects, and RocksDB resources.

### `synchronized`

The public `DB` operations are synchronized on one `DB` object. Only one such
operation can execute inside that object at a time. This gives a simple order
for concurrent calls, but it does not make operations parallel. The
memtable, WAL and SSTable channels also protect their own operations.

### `Path`, `FileChannel`, and byte buffers

`Path` represents a file or directory location. `FileChannel` reads and writes
bytes and can request a force to stable storage. `ByteBuffer` is a typed view
over bytes; the code explicitly chooses big-endian byte order when encoding
multi-byte numbers.

---

# Part II - Build a mental model of the data

## 5. One key has a history, not just a value

Imagine these operations in order:

```text
PUT account:7 "A"
PUT account:7 "B"
DELETE account:7
```

If you only kept a map, it might seem that the key disappears after the delete.
But the old `"A"` and `"B"` versions may still exist in immutable disk files.
The database therefore needs a way to say which version is newest and whether
the latest state is a deletion.

The project uses a monotonically increasing **sequence number** on each WAL
operation. The same sequence travels into the memtable entry and the v2
SSTable record. In the example:

```text
account:7 -> VALUE("A", sequence 1)
account:7 -> VALUE("B", sequence 2)
account:7 -> TOMBSTONE(sequence 3)
```

The logical state is the entry with the greatest sequence number. The delete
is a **tombstone**: a special record that says "this key is deleted as of this
version." It is not the same thing as storing an empty string.

### First checkpoint

Without looking ahead, answer:

1. Why can a delete not simply remove the key from the memtable?
2. What piece of information distinguishes an old value from a new value?
3. Why might the database need the old version even after a newer version is
   written?

The answers are: an older SSTable may still contain the value; sequence
numbers order versions; and the engine must resolve conflicts until
compaction safely removes obsolete history.

## 6. The four physical states to keep separate

When learning a storage engine, keep these layers distinct:

1. **Caller-visible state**: what `get(key)` returns.
2. **In-memory state**: the current entry in the memtable.
3. **Logged state**: the sequence of operations in `wal.log`.
4. **Sorted-file state**: values and tombstones in one or more SSTables.

One logical key can be present in several physical places. Correctness comes
from sequence-number comparison, replay rules, and tombstone retention; not
from assuming that a value exists in only one file.

## 7. Files in a database directory

A typical database directory can contain:

```text
db.lock
wal.log
sstable-00000000000000000001.sst
sstable-00000000000000000001.sst.idx
sstable-00000000000000000001.sst.bf
```

There may also be temporary `.tmp` files or `.pending` markers while an
SSTable is being published. They are involved in recovery from an interrupted
table creation.

- `wal.log` contains operation history.
- `.sst` contains sorted authoritative data.
- `.idx` is an optional sparse index sidecar.
- `.bf` is an optional Bloom-filter sidecar.
- `db.lock` prevents multiple DB instances from owning the same directory.

There is no manifest. On open, the engine discovers SSTables by filename,
opens them, validates them, and determines the newest checkpoint.

---

# Part III - Follow a write from Java into persistent storage

## 8. Start with the public API

Open [DB.java](src/main/java/com/geniee/lsmtree/entity/DB.java) and find
`put`, `delete`, and `get`. Then trace `put(key, value)`:

1. `ensureOpen()` refuses use after close.
2. `wal.appendPut(key, value)` encodes and writes the next WAL record.
3. The returned sequence number becomes `lastSequenceNumber`.
4. The value is installed in the memtable with that sequence.
5. `wal.force()` requests that the OS flush WAL file data and metadata.
6. If the memtable estimate reaches its threshold, DB flushes it to an
   SSTable before returning.

The ordering is purposeful. If the in-memory process ends, the WAL is the
replay source. The DB's successful write path calls `force()` before a
successful method return.

`delete` follows the same broad order, but appends a DELETE record and installs
a tombstone. `update` is not a special API or WAL operation: it is another
`put` for the same key with a later sequence number.

### What does "successful write" mean here?

It means the Java method returned without throwing after completing its code
path, including WAL force and any threshold-triggered flush. It does not mean
that every storage device in every environment is guaranteed to survive
power loss. The actual contract is narrower: the implementation asks
`FileChannel.force(true)` to flush the WAL before returning.

If a force fails, or if an automatic flush fails after the WAL was forced, the
caller can receive an exception even though the operation may already be in
memory or the WAL. This is an **uncertain outcome**. A caller that needs
retry-safe behavior would need an application-level operation ID or
idempotency design; this project does not provide one.

## 9. Sequence numbers are the ordering authority

`WriteAheadLog` starts allocating sequence numbers at 1. Each appended
operation receives the next available number. Reopening the database examines
both the WAL and SSTable checkpoint so that the next number does not go
backward or repeat an already checkpointed operation.

The sequence does not mean wall-clock time. It is a logical ordering assigned
by the single DB instance. The DB's synchronization means concurrent calls
are serialized at this boundary, so each successful append gets one place in
that order.

If two disk entries have equal sequence numbers, `DB.lookup` uses the higher
SSTable ID as the tie-breaker. A memtable entry takes precedence over an
equal-sequence disk candidate. Normally, new operations have greater
sequences; tie rules make legacy/checkpoint cases deterministic.

## 10. The WAL, in plain language

Open [WriteAheadLog.java](src/main/java/com/geniee/lsmtree/entity/WriteAheadLog.java).
The WAL is an append-only binary log. "Append-only" means new records are
added at the end; normal writes do not seek back and rewrite previous
operations.

The Java `String` key and value are converted to UTF-8 bytes. The WAL stores
lengths so recovery knows where the key ends and value begins. It also stores
checksums so recovery can detect many accidental byte corruptions.

### WAL record layout

Every multibyte field is big-endian. A WAL record contains:

| Field | Size | What it is for |
|---|---:|---|
| Magic | 4 bytes | Identifies this as a WAL record. |
| Record length | 4 bytes | States how many bytes follow in the record body and checksum. |
| Header CRC32 | 4 bytes | Checks the magic and declared length. |
| Sequence number | 8 bytes | Orders this operation against others. |
| Operation code | 1 byte | `1` means PUT; `2` means DELETE. |
| Key length | 4 bytes | Number of UTF-8 bytes in the key. |
| Value length | 4 bytes | Number of UTF-8 bytes in the value; DELETE uses zero. |
| Key and optional value | Variable | Actual UTF-8 data. |
| Record CRC32 | 4 bytes | Checks the body from sequence through value bytes. |

The total fixed part after the header is 21 bytes plus the key and value byte
lengths. The maximum supported record length is bounded in the source.

CRC32 is an error-detection checksum, not encryption and not a
cryptographic-authentication mechanism. It catches many accidental changes;
it does not protect against a maliciously rewritten file.

### WAL append, step by step

The `append` method:

1. Rejects sequence-number exhaustion.
2. Encodes the key/value as UTF-8.
3. Calculates and bounds the record length.
4. Builds the record body and checksums in `ByteBuffer`s.
5. Writes the complete buffer using positional `FileChannel` writes.
6. If writing fails, attempts to truncate back to the original file size.
7. Adds the decoded operation to the in-memory replay list only after the
   write completes.
8. Advances the next sequence number and returns the assigned number.

The append itself does not force the file. The database API calls `force()`
after applying the change to the memtable. This distinction is why reading
`WriteAheadLog.appendPut` alone does not tell you the whole durability
contract.

### WAL recovery, step by step

When `WriteAheadLog.open` starts, `recover()` scans from byte offset zero:

1. Read the fixed header.
2. Validate magic, header checksum, and record length.
3. Check that the full declared record fits in the file.
4. Read the full body and validate its checksum.
5. Validate operation, lengths, sequence order, and strict UTF-8 decoding.
6. Add the decoded entry and continue at the next record.

An incomplete final header or a record that extends past the file end is
treated as a partial trailing write: recovery truncates to the start of that
record and forces the truncation. A **complete** record with invalid framing,
checksum, sequence, operation, or encoding fails open. The engine does not
silently skip arbitrary corruption.

The recovered entries are kept in an in-memory list. The WAL is not rotated or
truncated by this project, so disk usage and replay work grow as the log
accumulates.

## 11. The memtable: a sorted current-state map

Open [Memtable.java](src/main/java/com/geniee/lsmtree/entity/Memtable.java).
The memtable uses a `TreeMap<String, Entry>`. A map stores one value for each
key; a `TreeMap` also keeps keys sorted.

For example:

```text
put("b", "first")
put("a", "second")
put("b", "updated")
```

The map contains two keys in sorted order:

```text
a -> "second"
b -> "updated"
```

The old `"first"` value was replaced in memory. Previous versions may remain
in the WAL and SSTables.

Each `Entry` records:

- whether it is a value or tombstone;
- the string value (empty for a tombstone);
- its sequence number.

`get()` hides tombstones and returns an `Optional<String>`.
`getEntry()` exposes the complete entry for version resolution.
`entries()` makes an unmodifiable copy, which is important because flush
needs a stable snapshot rather than a live map that might keep changing.

### The size threshold is an estimate

The default threshold is 4 MiB. The memtable estimates an entry as 64 bytes
of fixed overhead plus two bytes per UTF-16 character in its key and, for a
value, two bytes per character in its value. This is intentionally a rough
counter, not a measurement of actual Java heap use. Object headers, map nodes,
alignment, and other JVM details are not measured exactly.

Updating an existing key replaces its previous estimate rather than adding a
second key to the count. Tombstones count as entries too.

### Snapshot and flush

`DB.flushMemtable()`:

1. Returns immediately if the memtable is empty.
2. Copies its sorted entries.
3. Forces the WAL.
4. Creates and validates a new SSTable using the next ID.
5. Registers the table and updates the checkpoint.
6. Clears the memtable only after the table is successfully created.

The WAL is retained. The SSTable checkpoint tells recovery which older WAL
operations are already represented by durable table state.

---

# Part IV - Read the sorted files and accelerators

## 12. An SSTable is immutable sorted data

An SSTable is a **Sorted String Table**: a file containing records ordered by
key. Once it is published, this engine does not update a record inside it.
Newer operations go to the WAL and memtable and later become a different
SSTable.

The files are named with a zero-padded numeric ID, for example:

```text
sstable-00000000000000000007.sst
```

On open, DB searches the directory for names matching that pattern, opens
each table, checks that the filename ID agrees with the ID in its header, and
sorts the list newest first.

## 13. SSTable header and record format

Open [SSTable.java](src/main/java/com/geniee/lsmtree/entity/SSTable.java).
The file is binary, not a text document. All multibyte integers use
big-endian byte order.

### Current header (version 2)

The fixed header is 32 bytes:

| Field | Bytes | Purpose |
|---|---:|---|
| Magic | 4 | Identifies the file as an SSTable. |
| Version | 4 | Current writer emits version 2. |
| Table ID | 8 | Matches the numeric filename suffix. |
| WAL checkpoint sequence | 8 | Highest operation sequence represented by this flush. |
| Record count | 4 | Number of sorted key records in this file. |
| Header CRC32 | 4 | Checks the preceding header bytes. |

### Current record (version 2)

Each record starts after the header:

| Field | Bytes | Purpose |
|---|---:|---|
| Record length | 4 | Number of bytes after this prefix, including the record checksum. |
| Type | 1 | Value or tombstone. |
| Sequence number | 8 | Version ordering. |
| Key length | 4 | UTF-8 key size in bytes. |
| Value length | 4 | UTF-8 value size in bytes; tombstone uses zero. |
| Key and optional value | Variable | Payload. |
| Record CRC32 | 4 | Checks type through payload. |

Keys in one table must be strictly increasing according to Java's
`String.compareTo` order. This matters because the read path stops as soon as
it encounters a key greater than the query.

### Compatibility note: version 1

The reader accepts SSTable version 1 as well as version 2. Version 1 did not
store sequence numbers on individual records; its records are interpreted
using the table checkpoint sequence. Current table creation writes version 2.
This project promises that the v1 reader remains, but the existing test suite
does not include a hand-built v1 fixture. Treat v1 compatibility as
implemented but not as fully fixture-verified.

### Opening and validation cost

`SSTable.open` validates the header, loads optional sidecars, and scans every
record to check framing, checksums, ordering, sidecar consistency, and the
absence of trailing data. A later point lookup can examine only a small
portion of the table, but startup validation itself reads through the full
table. Keep those different costs separate when interpreting benchmarks.

## 14. How a sparse index helps

A full key index would store an offset for every key. That can be large. A
sparse index stores only periodic samples:

```text
interval = 3
records = a, b, c, d, e, f, g, h
index = a@offset(a), d@offset(d), g@offset(g)
```

To find `e`, binary search finds the greatest indexed key less than or equal
to `e`: `d`. The SSTable seeks to `d` and scans forward until it finds `e` or
passes it.

The index is implemented by [SparseIndex.java](src/main/java/com/geniee/lsmtree/entity/SparseIndex.java).
Its `floorEntry` method is a binary search. The sidecar is optional: if it is
missing or invalid, the data file is still searched from the first record.

The DB API's ordinary defaults use SSTable's interval of 16. The benchmark
has its own LSM configuration default of 128 and passes that value into
`DB.open`. They are different entry points with different defaults; do not
assume that every benchmark uses the API default.

The important trade-off is:

- smaller interval: more index entries and a shorter average scan;
- larger interval: fewer index entries and a longer average scan.

This is a record-count trade-off, not a promise of a particular latency.
Disk caching, record sizes, operating-system behavior, and the number of
SSTables also matter.

## 15. What a Bloom filter can and cannot tell you

A Bloom filter is a compact membership test. It can say:

- **definitely absent**: the key is not in this table;
- **possibly present**: the key may be in this table.

It cannot return the stored value. A positive answer is not proof of
membership; it can be a false positive. A correct filter must not claim that a
stored key is absent.

The implementation is in [BloomFilter.java](src/main/java/com/geniee/lsmtree/entity/BloomFilter.java).
It calculates bit-array size `m` and hash count `k` from the expected number
of keys and a requested false-positive probability `p`:

```text
m = ceil(-n * ln(p) / (ln(2)^2))
k = max(1, round((m/n) * ln(2)))
```

It hashes UTF-8 bytes using FNV-1a and derives additional bit positions using
a SplitMix64 finalizer. The project uses double hashing rather than computing
a separate expensive hash from scratch for each bit.

Each table gets a `.bf` sidecar. When an SSTable opens, it checks that every
actual table key tests positive. If the filter is missing, malformed, corrupt,
or inconsistent, the table disables it and searches the data normally. This
is a fail-open-for-performance policy: damaged optimization metadata should
not make valid table records unreachable.

## 16. Follow a GET all the way through

Read `DB.lookup`, `SSTable.lookupDetails`, `SparseIndex.floorEntry`, and
`SSTable.readRecord` in that order.

For a query key:

1. DB checks the memtable and keeps that entry as a candidate.
2. DB visits every SSTable, newest table ID first.
3. An available Bloom filter can skip a table on a definite negative.
4. Otherwise, a sparse index chooses a starting offset, if available.
5. SSTable decodes records and stops on equality, a greater key, or end of
   file.
6. DB compares returned entries by sequence number and applies the tie rules.
7. A value becomes `Optional.of(value)`; no result or a newest tombstone
   becomes `Optional.empty()`.

The engine does **not** return the first table hit. A lower-ID table can still
contain a higher-sequence version, and a tombstone must be allowed to beat an
older value. This is why the implementation reads candidates and compares
versions.

`DB.traceGet` follows the same selection logic while recording diagnostic
details. The CLI's `TRACE GET key` prints whether a Bloom filter skipped a
table, which sparse-index entry was chosen, how many records were scanned,
and which value/tombstone won.

### Read-path drawing exercise

Draw three boxes labelled `Memtable`, `SSTable 3`, and `SSTable 2`. Put these
entries inside:

```text
Memtable: key -> VALUE("C", seq 12)
SSTable 3: key -> VALUE("B", seq 8)
SSTable 2: key -> VALUE("A", seq 4)
```

Now remove the memtable entry and replace the SSTable 3 entry with
`TOMBSTONE(seq 8)`. For each diagram, write what `get(key)` returns and why.
Do not base the answer on table order alone; compare sequence and entry type.

---

# Part V - Flush, delete, compaction, and recovery

## 17. Flush is a persistence transition

The memtable is mutable; an SSTable is immutable. Flush moves the current
memtable snapshot into a new sorted file.

In the current implementation, SSTable creation:

1. Writes a temporary data file with a header and all sorted records.
2. Builds sparse-index samples and adds every key to a Bloom filter.
3. Forces the data file.
4. Encodes optional index and Bloom metadata.
5. Creates and forces a `.pending` marker.
6. Moves the table to its final filename, using an atomic move when supported
   and a fallback otherwise.
7. Publishes optional sidecars.
8. Opens and validates the final table.
9. Removes the pending marker and returns the open table to DB.

Only after `SSTable.create` returns does DB add the table to its live list,
advance the checkpoint, and clear the memtable. That ordering prevents
clearing the only current map before a usable replacement exists.

Automatic threshold flush occurs inside `put` or `delete` after the WAL force.
It is synchronous; there is no background flush thread. The public `flush()`
does the same work immediately. Calling it when the memtable is empty is a
no-op.

## 18. Why deletes need tombstones

Suppose an SSTable contains:

```text
email:4 -> "a@example.test"
```

A later delete cannot edit that immutable file. If it only removed the
memtable entry, a GET could fall through and rediscover the old value.
Instead, DB appends a DELETE and stores:

```text
email:4 -> TOMBSTONE(sequence newer than the value)
```

The read path sees the tombstone and returns empty. The tombstone must be
written to disk too if it is to continue hiding the older table after restart.

## 19. Compaction merges sorted streams

The public `compact()` compacts all current SSTables when there are at least
two. It does not implicitly flush the memtable first, and it does not run in
the background.

Each SSTable supplies a `RecordCursor`. A cursor reads one record at a time
from a sorted file. DB puts the first record from each selected table in a
priority queue ordered by key. It repeatedly:

1. Looks at the smallest current key.
2. Removes all cursors currently positioned at that key.
3. Chooses the entry with the greatest sequence number (higher table ID
   breaks a disk tie).
4. Advances those cursors and puts their next records back in the queue.
5. Adds one winner for that key to the output map.

This is a **k-way merge**: it combines already sorted input streams instead
of first collecting every record and sorting them all again. The winning
output entries are still materialized in a `TreeMap`, so output memory grows
with the number of distinct keys.

### The tombstone rule is the subtle part

Partial compaction means some older SSTable remains outside the merge. A
tombstone in the output must remain, or the unselected old value could
reappear.

Full compaction across all current SSTables can eventually remove tombstones,
but not before the old data is safely hidden. This code uses a conservative
sequence:

1. Write a merged replacement that still contains tombstones.
2. If all tables are being compacted and tombstones exist, write a second,
   tombstone-free output.
3. Remove old source tables.
4. Remove the tombstone-preserving intermediate only after the safe output
   exists and the old files are removed.

This is a valuable example of why compaction is a correctness operation, not
just a speed optimization. Tests in [DBTest.java](src/test/java/com/geniee/lsmtree/entity/DBTest.java)
cover partial compaction, full tombstone cleanup, and a failure during
tombstone cleanup.

## 20. Checkpoints connect SSTables back to the WAL

Each SSTable has a checkpoint sequence in its header. A flushed table
represents the memtable state through `lastSequenceNumber` at flush time.
Because the WAL is retained, startup can:

1. Find the greatest checkpoint among discovered SSTables.
2. Decode WAL records.
3. Apply only entries with sequence greater than that checkpoint.

Older WAL entries are not applied again to the memtable because their current
state is already represented by a table. They still remain in the file and
are decoded during recovery.

If the WAL is empty but an SSTable checkpoint is nonzero, the allocator still
advances beyond that checkpoint. Otherwise the next write could reuse a
sequence already represented on disk.

## 21. Opening and closing the DB

The `DB.open` path does more than instantiate Java objects:

1. Validate arguments and create the directory if needed.
2. Acquire the `db.lock` file lock.
3. Clean up or resolve interrupted SSTable creations.
4. Open and recover the WAL.
5. Discover and fully validate SSTables.
6. Check checkpoint order and find the next table ID.
7. Advance WAL sequence allocation beyond the checkpoint.
8. Replay operations newer than the checkpoint into a new memtable.
9. Flush recovered contents if the approximate memtable threshold is already
   reached.

If setup fails, DB closes resources and releases locks before rethrowing the
failure.

`close()` is synchronized and idempotent. It forces the WAL, closes open
SSTable channels and the WAL, and releases the directory lock. It does not
flush the memtable. This is safe for normal process restart because unflushed
updates are still represented in the WAL.

## 22. Concurrency and ownership

The engine is a **single-owner** database directory:

- `db.lock` prevents another DB instance from opening the same directory at
  the same time.
- The WAL also holds a file lock while open.
- Public DB methods are synchronized, so concurrent calls on one instance
  take turns.
- Memtable and file-reading methods protect their own state/resources too.

The concurrency tests exercise multiple writer threads, same-key updates and
deletes, reads alongside compaction, and close during writes. They check
correctness under concurrent callers, not parallel throughput: DB-level
synchronization serializes the operations.

---

# Part VI - Run and learn from the clients

## 23. Build and run the normal project

Use the existing Maven Wrapper from the project root. It selects the Maven
version configured by this repository, so a separate Maven installation is
not required.

```powershell
.\mvnw.cmd clean test
.\mvnw.cmd package
```

The project targets Java 17 using Maven's `release` setting. Check the runtime
you are actually using with:

```powershell
java -version
```

Run the CLI after compiling:

```powershell
java -cp target\classes com.geniee.lsmtree.cli.DatabaseCli .\data
```

The [CLI](src/main/java/com/geniee/lsmtree/cli/DatabaseCli.java) understands:

| Command | Example | What it teaches |
|---|---|---|
| `PUT` | `PUT user:42 Mina` | A write call persists a value through the DB API. |
| `GET` | `GET user:42` | A read returns a value or a not-found result. |
| `DELETE` | `DELETE user:42` | Deletion creates a tombstone rather than editing old files. |
| `FLUSH` | `FLUSH` | Current memtable state becomes an SSTable. |
| `COMPACT` | `COMPACT` | Current SSTables are merged synchronously. |
| `STATUS` | `STATUS` | Counts, estimated memtable bytes, WAL bytes, SSTables and sequences. |
| `TRACE GET` | `TRACE GET user:42` | Exposes the lookup path and per-table decisions. |
| `HELP` | `HELP` | Prints commands and input restrictions. |
| `EXIT` | `EXIT` | Closes the DB and releases its locks. |

Keys are single tokens in the CLI; PUT values are the remainder of the line
and may contain spaces. This is a property of the text parser, not a
restriction of the Java storage API.

### A first hands-on sequence

Start the CLI with a fresh temporary directory, then run:

```text
PUT user:42 Ada
GET user:42
STATUS
FLUSH
STATUS
TRACE GET user:42
EXIT
```

Restart the CLI with the same directory and GET the key again. Then delete
the key, flush, restart, and GET it once more. Record which files appeared
and how the status output changed.

Do not delete or overwrite a database directory you care about while doing
these exercises. Use a disposable path such as `.\learn-data`.

## 24. How the tests teach the design

Run the regular suite with:

```powershell
.\mvnw.cmd test
```

Tests use temporary directories, so they do not depend on a pre-populated
database under the project root.

Read the test classes in this order:

1. [MemtableTest.java](src/test/java/com/geniee/lsmtree/entity/MemtableTest.java):
   map updates, sorted order, tombstones, accounting, snapshots.
2. [WriteAheadLogTest.java](src/test/java/com/geniee/lsmtree/entity/WriteAheadLogTest.java):
   encoding, sequences, replay, corruption, locks, and incomplete tail
   truncation.
3. [SSTableTest.java](src/test/java/com/geniee/lsmtree/entity/SSTableTest.java):
   sorted records, lookup bounds, sidecar persistence, corrupt/missing
   metadata fallback, and scan counts.
4. [DBTest.java](src/test/java/com/geniee/lsmtree/entity/DBTest.java):
   lifecycle, replay, threshold flush, precedence, compaction and recovery
   artifacts.
5. [DBConcurrencyTest.java](src/test/java/com/geniee/lsmtree/entity/DBConcurrencyTest.java):
   synchronized API ordering and directory lifecycle under concurrent calls.
6. [DatabaseCliTest.java](src/test/java/com/geniee/lsmtree/cli/DatabaseCliTest.java)
   and [DatabaseBenchmarkTest.java](src/test/java/com/geniee/lsmtree/benchmark/DatabaseBenchmarkTest.java):
   client behavior and reproducible benchmark mechanics.
7. [ProcessCrashRecoveryTest.java](src/test/java/com/geniee/lsmtree/entity/ProcessCrashRecoveryTest.java):
   child JVM exits after completed writes, flush, or compaction.

When a test fails, start from its assertion, then follow the call path into
the implementation. Avoid starting with a random production method; tests
give you a small reproducible example of the intended behavior.

## 25. Randomized process-crash test

The randomized test is separate from the fast suite. Enable it with the
`crash-tests` Maven profile:

```powershell
.\mvnw.cmd -Pcrash-tests `
  '-Dcrash.trials=5' `
  '-Dcrash.runtimeMillis=2000' `
  '-Dcrash.seed=92001' `
  verify
```

The exact profile and integration test are configured in [pom.xml](pom.xml)
and [RandomizedCrashRecoveryIT.java](src/test/java/com/geniee/lsmtree/entity/RandomizedCrashRecoveryIT.java).
The child worker is
[RandomizedCrashProcessWorker.java](src/test/java/com/geniee/lsmtree/entity/RandomizedCrashProcessWorker.java).

### Parent/child protocol

The parent launches a separate JVM. The worker opens a temporary database and
prints `READY`. It then sends one `BEGIN` message before an operation and one
`ACK` after the DB method returns successfully. Each protocol line contains a
message type, sequence, operation, and encoded key/value fields.

The parent counts an operation as acknowledged only after it has received
the matching ACK. It independently writes its acknowledgment journal outside
the database directory. Thus the test's expected state does not depend on the
database's WAL or on a child-authored file inside the database directory.

The worker performs PUT, GET, UPDATE, DELETE, FLUSH and COMPACT operations.
It uses a seed to make its operation choices repeatable, periodically
requests flushes and compactions, and continues in a loop. The parent chooses
a seed-derived delay and forcibly terminates the child while it is active.

After termination, the parent reopens the database. It applies the
acknowledged writes and deletes in protocol order to its own model, then
checks the final values for every touched key. If a `BEGIN` was received
without a matching ACK, the operation was not acknowledged; the check allows
the acknowledged prior state or the possible outcome of that single
in-flight write/delete. It then verifies that the recovered DB accepts a new
PUT, GET, DELETE and FLUSH.

The worker also emits explicit early operations so each trial can demonstrate
all the operation categories before continuing randomized work. The test
records per-trial seeds, counts, timing, child exit and recovery result under
`target/crash-test-evidence`.

### What this test establishes

This is process-kill testing: the parent terminates a Java child process.
The operating system and its page cache remain running. It provides evidence
about the engine reopening after abrupt process termination during an active
workload. It does not prove that the kill occurred during a particular byte
write, CPU instruction, or compaction step; nor does it test physical power
loss, a kernel crash, controller caches, or media failure.

The separate [ProcessCrashRecoveryTest.java](src/test/java/com/geniee/lsmtree/entity/ProcessCrashRecoveryTest.java)
uses a different strategy: a child deliberately calls `Runtime.halt` after
the named operation completed. It is useful for focused restart cases, but
does not interrupt the operation itself.

## 26. The benchmark: learn to read the measurement

The benchmark is implemented in [DatabaseBenchmark.java](src/main/java/com/geniee/lsmtree/benchmark/DatabaseBenchmark.java).
It is a sequential benchmark client, not a multi-threaded load generator.

Its default configuration is:

| Setting | Default |
|---|---:|
| Measured operations per workload/run | 100,000 |
| Dataset keys | 100,000 |
| Seed | 42 |
| Independent measured runs | 3 |
| Warm-up operations | 1,000 |
| Value size | 100 bytes |
| Workload selection | all three |
| Backend | LSM |
| LSM memtable threshold | 4 MiB estimate |
| LSM sparse-index interval | 128 |
| Bloom false-positive parameter | 0.01 |

The run count must be at least three. `--operations 1000000` is accepted, but
accepting a setting is not evidence that a million-operation run has actually
been completed.

### Workloads

`BenchmarkWorkload` uses a seeded `java.util.Random`. It draws an operation
type and a key index for each operation. PUT values are also generated
deterministically. Repeating the seed and configuration repeats the
operation sequence. The adapter receives keys named `key-0`, `key-1`, and so
on.

| Workload | PUT probability | GET probability |
|---|---:|---:|
| Write-heavy | 95% | 5% |
| Mixed | 50% | 50% |
| Read-heavy | 5% | 95% |

The percentages are random probabilities, not an exact fixed count in every
run. The current measured operations include PUT and GET, not DELETE or
COMPACT. A PUT can trigger an automatic flush if it reaches the configured
memtable threshold.

### Phases and timing boundaries

Each run gets a fresh database directory. The benchmark separates:

1. Database open and initialization.
2. Initial dataset population.
3. Warm-up operations.
4. Warm-up flush.
5. Exactly the requested measured operations.
6. Final flush.
7. A file-size walk and close.

Only phase 5 contributes to measured operation count and elapsed throughput.
Open, dataset setup, warm-up, warm-up flush and final flush are reported
separately. A threshold-triggered flush during phase 5 is part of the timed
operation that caused it.

Average latency is the sum of individual adapter-call latencies divided by
the actual measured operation count. Throughput divides the count by the
whole measured loop elapsed time, which also includes some loop/workload
generation overhead. Consequently, average latency need not be exactly the
reciprocal of throughput.

### Percentiles and bounded memory

Storing a latency for every operation would use memory proportional to run
length. `LatencySampler` stores at most 50,000 samples using uniform reservoir
sampling. For a run with at most 50,000 measured operations, p50 and p99 use
all observations. For a longer run, those percentiles estimate the full-run
distribution from the bounded sample. The arithmetic mean and elapsed time
still use all measured calls.

The percentile uses nearest-rank indexing:

```text
rank = ceil(percentile * sample count)
selected zero-based index = rank - 1
```

The benchmark reports p50 and p99, not p95. Run-level throughput is summarized
using the median; the runner also prints each run so slow or noisy results
remain visible.

### CSV and configuration caveats

The CSV records workload/backend, requested and actual operation counts,
dataset size, seed, execution ID, run, workload percentages, value size,
warm-up count, elapsed time, throughput, average/p50/p99 latency, sample
capacity, directory bytes, phase timers, durability and configuration.
The runner appends to a CSV and writes a header only if the output file is
new or empty; it does not check that an existing file has the same schema.
Use a new output filename for a distinct experiment.

Runs are grouped by adapter in the current loop order; there is no
`--interleave` option. The CSV schema does not record a Git commit, Java
version, or run-order index. The console prints OS, Java version and processor
count. Record source revision and environment separately when conducting
careful experiments.

Example LSM-only command from PowerShell:

```powershell
.\mvnw.cmd compile
java -cp target\classes com.geniee.lsmtree.benchmark.DatabaseBenchmark `
  --operations 100000 `
  --dataset-size 100000 `
  --seed 42 `
  --runs 3 `
  --warmup 1000 `
  --value-size 100 `
  --workload read-heavy `
  --backend lsm `
  --database-root .\learn-benchmark-data `
  --csv .\learn-read-heavy.csv
```

Avoid reusing the same database-root experiment directories for manual
measurements unless the benchmark itself creates a unique execution
subdirectory as expected. Keep output CSVs so you can explain exactly which
configuration produced a result.

### Optional RocksDB comparison

The RocksDB JNI dependency is isolated in the `rocksdb-benchmark` profile.
The adapter uses the same workload generator and sets RocksDB
`WriteOptions.sync=true` for PUT operations. The LSM API forces its WAL for
each successful write. These settings aim for comparable synchronous-write
durability but are not perfectly identical: the engines have different
implementations, formats, caching, background work, and filesystem behavior.

The paired benchmark can be run with:

```powershell
.\mvnw.cmd -Procksdb-benchmark `
  '-Dexec.args=--operations 100000 --dataset-size 100000 --seed 42 --runs 3 --warmup 1000 --value-size 100 --workload all --backend both --database-root target/learn-benchmark-data --csv target/learn-benchmark.csv' `
  compile exec:java
```

RocksDB numbers are an external baseline for a specific setup, not proof that
one engine is always faster. Directory sizes are not directly comparable:
this LSM implementation retains its WAL, while RocksDB may delete obsolete
WAL files.

---

# Part VII - A complete worked example

## 27. Trace a write, update, delete, flush and restart

Assume a fresh directory, a large memtable threshold, and the following calls:

```java
db.put("pet", "cat");
db.put("pet", "dog");
db.put("bird", "finch");
db.delete("pet");
db.flush();
```

### After the first PUT

The WAL gets a PUT for `pet=cat` with sequence 1. The memtable contains:

```text
pet -> VALUE("cat", seq 1)
```

Then DB forces the WAL before the method returns.

### After the update

The WAL gets a second PUT for `pet=dog`, sequence 2. The memtable replaces
the prior map entry:

```text
pet -> VALUE("dog", seq 2)
```

The WAL still has both operations; the memtable has one current entry for the
key.

### After adding another key and deleting `pet`

The current map is:

```text
bird -> VALUE("finch", seq 3)
pet  -> TOMBSTONE(seq 4)
```

The sorted order shown is Java string ordering. The old `pet=cat` and
`pet=dog` operations remain in the WAL, but the latest logical state of `pet`
is deleted.

### After flush

DB snapshots the map, forces the WAL, then creates an SSTable with two
records. The table checkpoint is sequence 4. The memtable is cleared only
after a validated table has been registered. A later GET sees the tombstone
and returns empty.

### After restart

DB discovers the table and checkpoint 4, recovers the WAL, and skips applying
the WAL records with sequences 1 through 4 to the memtable because they are
already represented by the table. The table itself still has the tombstone,
so `get("pet")` remains empty.

If a new PUT after restart gets sequence 5, it is newer than the old
tombstone. The sequence, not physical file order by itself, explains why the
new value wins.

## 28. Trace an interrupted flush

During flush, SSTable creation uses temporary paths and a `.pending` marker.
If the process stops, on the next open the engine checks the pending table:

- if the final table opens and validates, it keeps the table and removes the
  marker;
- if the final table is incomplete or invalid, it removes that output and
  its associated sidecars/marker;
- matching temporary table files are cleaned.

Because the WAL is retained, recovery still has a log of writes. The design
tries to make a completed SSTable publication distinguishable from a partial
one, but it does not use a manifest transaction or directory `fsync`.

## 29. Trace a compaction conflict

Suppose the inputs contain:

```text
old table: key -> VALUE("old", seq 5)
new table: key -> TOMBSTONE(seq 8)
```

The merge sees the same key from both sorted cursors and selects sequence 8.
The replacement must contain the tombstone. If an even older table were not
selected, dropping that tombstone could expose an older value after reopen.
Only after all current source tables are safely replaced can full compaction
write an output without the tombstone.

---

# Part VIII - Exercises and self-checks

## 30. Week 1: orient yourself

1. Build the project and run the fast tests.
2. Find the `DB.open` overloads and list their default parameters.
3. Draw the client/storage boundary: CLI -> DB -> WAL/memtable/SSTables.
4. Use the CLI to PUT, GET, STATUS, FLUSH, TRACE, EXIT, then reopen.
5. List the files created in your disposable data directory.

**You are ready to move on when:** you can explain which classes are clients
and which classes own storage state, without calling this a web service.

## 31. Week 2: memory and WAL

1. Read `Memtable.Entry` and explain why it stores both a type and sequence.
2. Change the same key several times in a tiny in-memory example. Count map
   entries separately from WAL operations.
3. Read `WriteAheadLog.append` and sketch its byte layout.
4. Read `recover()` and distinguish an incomplete final record from a
   complete record with a bad checksum.
5. Explain why `appendPut()` and `DB.put()` have different force semantics.

**You are ready to move on when:** you can explain why a process restart can
reconstruct an unflushed memtable from the WAL.

## 32. Week 3: sorted files and indexes

1. Read the SSTable header and one record into a field-by-field table.
2. Follow `SSTable.create` from temporary file through final publication.
3. Follow `SSTable.open` and list the validation checks it performs.
4. For an interval of 4, draw sparse-index entries for keys 0 through 11.
5. Explain why a Bloom-filter negative skips disk work and a positive does
   not prove the key exists.
6. Read the missing/corrupt sidecar tests and explain why each expects
   successful value reads.

**You are ready to move on when:** you can explain the difference between
authoritative `.sst` bytes and optional `.idx` / `.bf` hints.

## 33. Week 4: versions and compaction

1. Make a table of three versions of one key and identify the visible one.
2. Repeat with the newest version a tombstone.
3. Trace the DB lookup loop and state why it doesn't return the first hit.
4. Draw a two-way priority-queue merge for two sorted tables.
5. Explain why partial compaction retains tombstones.
6. Explain the two-output tombstone cleanup sequence used for a full
   compaction.

**You are ready to move on when:** you can explain how compaction can cause
data resurrection if tombstones are removed too soon.

## 34. Week 5: validation and evidence

1. Run the regular test suite and read one failed assertion path even if no
   test fails (start with a tombstone or recovery test).
2. Run a small benchmark with a new CSV path and verify `actual_operations`
   equals the requested count for each row.
3. Compare the measured interval with the separate setup and flush timers.
4. Run the crash profile with a small configured trial count, and inspect
   one trial's summary and acknowledgment log.
5. Write two lists: "observed by the code/test" and "not established by the
   code/test."

**You are ready to finish when:** you can state exactly what process-crash
testing proves and why it is not a power-loss test.

## 35. Questions to answer without looking

1. What is the WAL for if the memtable already has the latest value?
2. Why does the engine store both WAL sequence numbers and SSTable
   checkpoints?
3. Why is the SSTable immutable?
4. How can the sparse index reduce record scanning without storing every
   key?
5. What does a Bloom-filter false positive cost? What would a false negative
   risk?
6. Why can a tombstone not be dropped by partial compaction?
7. Why is the memory threshold approximate?
8. Why can the database throw from `put` after the operation has already
   affected state?
9. Which part of the benchmark time includes dataset initialization?
10. Which artifact independently records the expected state in randomized
    crash testing?
11. Why is `FileChannel.force(true)` not a proof of physical power-loss
    durability?
12. What work happens on every open that can make open time grow with the
    number and size of SSTables?

If you can answer these with references to classes or methods, you have a
useful working understanding of the project.

---

# Part IX - Limits, careful claims, and next directions

## 36. What this project does not promise

Use these limitations when explaining or extending the project:

- It has no range scans, multi-key transactions, replication, remote API, or
  background compaction.
- The public compaction operation is synchronous and only considers current
  SSTables; it does not implicitly flush the memtable.
- The WAL is never rotated or truncated, and recovery decodes its full
  history into memory.
- Every open validates SSTable records; startup can therefore involve work
  proportional to stored data.
- The memtable byte count is an estimate rather than a heap profiler.
- SSTable sidecars are accelerators; a bad one is disabled and can make
  lookup slower.
- The v1 SSTable reader exists, but the current tests do not include a
  hand-built v1 compatibility fixture.
- The benchmark is sequential and does not model concurrent application
  load.
- Its current benchmark runner does not interleave adapters and does not
  write source commit/runtime/run-order fields to its CSV schema.
- RocksDB's synchronous-write setting is comparable in intent, not an
  identical implementation or guarantee.
- Process-kill tests do not simulate OS crash, physical power loss, or
  storage-device failure.
- `FileChannel.force(true)` is the implemented OS flush request, not a
  universal hardware guarantee.
- No benchmark result by itself establishes production readiness.

The project report in [doc.md](doc.md) separates historical small results,
newer measurements, test outcomes, and limitations. Consult the run-level
CSV files under `results/` before quoting performance numbers.

## 37. Safe next learning projects

These are study exercises, not claims that the current engine already has
these features:

1. **Add a tiny format reader exercise.** Write a separate test helper that
   prints the fields in one WAL record without changing the engine.
2. **Measure scan counts.** Use `TRACE GET` to compare index intervals and
   explain scan-count changes before discussing time.
3. **Add a hand-built v1 fixture test.** Confirm the legacy reader behavior
   with explicit bytes and a documented checkpoint.
4. **Design a WAL checkpoint protocol on paper.** Before implementing
   truncation, define how a crash during checkpoint publication avoids losing
   operations.
5. **Explore a manifest design.** Specify how the DB would atomically
   publish a set of SSTables and checkpoints; do not start by deleting files.
6. **Design background compaction.** First identify synchronization,
   lifetime, and tombstone-safety requirements; then consider implementation.
7. **Improve benchmark metadata.** Propose recording commit, runtime,
   operating system, and run order while retaining every run result.
8. **Separate claims from hypotheses.** For any performance explanation,
   design an experiment that isolates one cause before calling it causal.

Never change a persistent format casually. If an on-disk format changes,
keep the required old readers and add fixtures/tests proving old files remain
readable. Never improve benchmark throughput by weakening the default
write-durability behavior.

## 38. Glossary

| Term | Plain-language meaning in this project |
|---|---|
| Adapter | A small wrapper that lets benchmark code call one of multiple database implementations. |
| Append-only | New log records are added to the end rather than editing earlier records. |
| Bloom filter | A compact test that can rule out a key but cannot prove it is present. |
| Checkpoint | A sequence number recorded by an SSTable to mark which WAL operations it represents. |
| Compaction | A merge that chooses the newest version per key and replaces input tables. |
| CRC32 | A checksum used to detect many accidental byte changes; not cryptographic security. |
| Durability | The promise about whether acknowledged data survives failures; actual guarantees depend on the OS and hardware too. |
| Flush | Persist the current memtable snapshot as a new immutable SSTable. |
| Immutable | Not modified in place after publication. |
| LSM-tree | A write-optimized design that logs updates, accumulates sorted memory state, flushes sorted files, and merges files later. |
| Memtable | The sorted in-memory map of current entries. |
| Sequence number | A logical order assigned to operations; larger means newer. |
| Sparse index | A sampled set of key/byte-offset entries used to start a short scan. |
| SSTable | Sorted String Table: an immutable sorted disk file. |
| Tombstone | A versioned record stating that a key is deleted. |
| WAL | Write-ahead log: an operation history used to recover changes not yet represented by a flushed table. |

## 39. The one-sentence model

When you feel lost, return to this:

> Every write gets an ordered WAL record, updates the current sorted memtable,
> and is forced before successful return; flush turns a snapshot into an
> immutable sorted table; reads compare versions across memory and tables;
> tombstones preserve deletes until compaction can safely remove old data.

