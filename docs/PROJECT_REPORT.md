# LSM-Tree Benchmark and Crash-Reliability Report

## Scope and evidence status

This report separates the earlier illustrative numbers from measurements made
with the expanded runner. The expanded runner can configure 100,000 or
1,000,000 operations and at least 100,000 dataset keys; values below are actual
runs completed in this environment, not extrapolations.

The raw measured run records are in
[`benchmark-pilot-results.csv`](../benchmark-pilot-results.csv) and
[`benchmark-scale-write-heavy.csv`](../benchmark-scale-write-heavy.csv).
Final randomized-crash trial records are in
[`crash-test-results.csv`](../crash-test-results.csv).
Machine-specific results are illustrative, not a production performance
claim.

## Previously recorded small benchmark

The former README documented 1,000 operations per workload over 100 keys with
seed 42 and reported 1,751 / 2,688 / 8,504 ops/s for write-heavy / mixed /
read-heavy. It had no run-level CSV, latency percentiles, repeated-run median,
hardware record, or external baseline. Those historical values are retained
here for context; they were not reproduced under the new methodology and must
not be compared directly with the new results.

## New benchmark methodology

- Each workload uses one seeded operation generator for both adapters and all
  independent runs. Dataset key names, initial values, PUT values, operation
  types, and selected key indexes are generated consistently.
- Workload ratios are 95% PUT / 5% GET (write-heavy), 50% / 50% (mixed), and
  5% PUT / 95% GET (read-heavy).
- Each adapter/run gets a new directory. Dataset initialization writes every
  configured unique key and is timed separately. Warm-up is also separate and
  followed by a separately timed pre-measurement flush. If setup leaves entries
  in the memtable, that flush persists them along with warm-up writes; the
  combined flush remains outside the measured interval.
- The measured interval counts successful GET/PUT calls only; the count is
  reported as `actual_operations`. The final flush is timed separately and
  excluded from operation throughput and latency.
- Average latency is the exact sum of measured operation latencies divided by
  the actual operation count. Throughput uses the wall-clock measured interval.
  At most 50,000 latencies are retained in a deterministic-seed uniform
  reservoir; p50 and p99 are exact through 50,000 observations and sampled
  beyond that. No unbounded per-operation latency array is allocated.
- The console prints each run and the median throughput. CSV records every
  run, all configuration, actual counts, timing phases, percentiles, and
  database-directory size. It appends to the selected CSV path.

### Software and hardware environment

| Item | Observed configuration |
|---|---|
| OS | Windows 11 x64 |
| CPU | Intel Core i5-13420H, 8 cores / 12 logical processors |
| Memory | 15.71 GiB visible to Windows |
| Storage | Two SSDs detected: WD Blue SN580 500 GB and HFS512GEJ9X110N ~512 GB; the backing device for the workspace drive was not mapped |
| Java runtime | Oracle Java 27 (build 27+35-2325) |
| Maven | 3.10.1 |
| Project target | Java 17; standalone Maven JAR, no web framework |
| RocksDB JNI | 10.4.2, Windows x64 native classifier |

### Paired pilot results

The completed paired pilot used seed 42, 1,000 measured operations per run,
1,000 preloaded unique keys, 100-byte ASCII values, 100 warm-up operations,
and 3 measured runs per workload and adapter. The workload and database
settings are held constant across adapters. Reported latency values below are
the median of the three run-level average/p50/p99 values; throughput is the
median of the three individual run throughputs. These short runs have
substantial timer and operating-system noise.

| Workload | Adapter | Individual run throughput (ops/s) | Median throughput (ops/s) | Median average latency (us) | Median p50 (us) | Median p99 (us) | Median directory bytes |
|---|---|---:|---:|---:|---:|---:|---:|
| Write-heavy | LSM-tree | 2,810.27 / 3,111.91 / 3,116.76 | 3,111.91 | 316.39 | 279.60 | 1,057.70 | 502,921 |
| Write-heavy | RocksDB | 3,274.77 / 2,842.76 / 3,354.07 | 3,274.77 | 302.50 | 277.10 | 674.80 | 86,793 |
| Mixed | LSM-tree | 2,214.86 / 2,189.62 / 2,211.04 | 2,211.04 | 450.20 | 364.30 | 1,115.90 | 398,654 |
| Mixed | RocksDB | 5,793.92 / 5,385.06 / 6,429.26 | 5,793.92 | 170.74 | 60.20 | 637.50 | 77,183 |
| Read-heavy | LSM-tree | 1,712.12 / 1,741.27 / 1,777.18 | 1,741.27 | 573.14 | 540.40 | 1,431.30 | 284,952 |
| Read-heavy | RocksDB | 53,949.36 / 56,289.83 / 54,160.03 | 54,160.03 | 17.97 | 2.90 | 384.70 | 64,349 |

The LSM-tree was slower in all three measured medians in this pilot. This is a
measured result, not hidden or normalized away. Plausible contributors include
the simpler engine's synchronized lookup and SSTable/index/Bloom-filter work,
and RocksDB's mature native implementation and read path; these are hypotheses,
not isolated causal findings. Per-run and percentile variation is visible in
the CSV.

The directory-byte totals are only rough footprint observations, not an
apples-to-apples size comparison: the LSM implementation retains its WAL,
whereas RocksDB removes WAL files after flushing. The measured values also
include implementation-specific metadata and indexes.

### RocksDB durability and remaining differences

`rocksdbjni` 10.4.2 was compiled and run on this Windows x64 / Java 27
environment. The Maven profile adds the Java artifact and the OS-activated
`win64` native classifier; it does not add RocksDB to the actual database
implementation. The primary comparison sets `WriteOptions.sync=true` for each
RocksDB PUT, matching our DB's force-before-success WAL setting as closely as
the APIs permit. Both adapters use default engine settings other than the
explicit options documented in the CSV. Runtime inspection of rocksdbjni
10.4.2's default `Options` reports Snappy compression, a 64 MiB write buffer,
and two maximum write buffers; the adapter does not supply a custom table
format or block-cache size.

This is not perfect equivalence: RocksDB and this engine have different WAL
formats, synchronization calls, buffering, background work, compaction
policies, lookup implementations, and filesystem metadata behavior. The
benchmark issues PUT and GET operations only; DELETE remains covered by the
crash and correctness tests, not these ratios. A Java 27 restricted-native
access warning was printed by RocksDB JNI, but the library loaded and ran.

## Scale-up results

The runner defaults to 100,000 operations over 100,000 keys and accepts
1,000,000 operations. A paired write-heavy run completed with 100,000 measured
operations over 100,000 unique keys, 100-byte values, seed 42, 1,000 warm-up
operations, and three measured runs per adapter:

| Adapter | Individual run throughput (ops/s) | Median throughput (ops/s) | Median average latency (us) | Median p50 (us) | Median p99 (us) | Median directory bytes |
|---|---:|---:|---:|---:|---:|---:|
| LSM-tree | 2,821.04 / 2,989.84 / 2,857.46 | 2,857.46 | 348.98 | 277.50 | 1,169.90 | 53,332,181 |
| RocksDB | 3,253.84 / 3,292.83 / 3,151.10 | 3,253.84 | 306.23 | 279.70 | 667.70 | 3,932,454 |

RocksDB's measured median throughput was about 13.9% higher for this workload
and configuration. This is a measurement, not a causal explanation or
generalized ranking. The LSM directory-size difference is strongly affected by
its retained WAL; the sizes are not storage-format-equivalent.

The mixed and read-heavy workloads have been compared at 1,000 operations /
1,000 keys as shown in the pilot table. Mixed/read-heavy at 100,000 keys and
all 1,000,000-operation runs remain unmeasured.

## Randomized child-JVM crash test

The opt-in Failsafe test starts a separate worker JVM. The worker emits a
`BEGIN` record before each operation and acknowledges it only after the DB
method returns. The parent journals received acknowledgments outside the
database directory, and separately records operation starts. Its model applies
acknowledged PUT/UPDATE and DELETE records in stream order, then compares every
touched key against the final acknowledged state after a parent-forced
termination. If the last operation has a received `BEGIN` but no
acknowledgment, the checker accepts either its acknowledged predecessor state
or the possible in-flight mutation outcome; that operation is not counted as
acknowledged. Recovery is followed by a new PUT, GET, DELETE, and FLUSH. Each
trial includes PUT, GET, UPDATE, DELETE, FLUSH, and COMPACT operations; random
workload operations continue until the parent terminates the child. Time to
termination is seed-derived and randomized.

The final suite ran with 3 trials, base seed 92001, and a 1,000 ms configured
upper termination delay:

| Seed | Trial | Acknowledged operations | PUT / UPDATE / DELETE / GET / FLUSH / COMPACT | Delay before termination (ms) | Elapsed before kill (ms) | Last BEGIN without ACK | Child exit | Recovery |
|---:|---:|---:|---|---:|---:|---|---:|---|
| 92001 | 1 | 139 | 70 / 3 / 32 / 17 / 10 / 7 | 572 | 744 | COMPACT (seq. 140) | 1 | PASS |
| 92002 | 2 | 254 | 122 / 14 / 55 / 39 / 16 / 8 | 855 | 1,034 | FLUSH (seq. 255) | 1 | PASS |
| 92003 | 3 | 132 | 62 / 3 / 24 / 23 / 12 / 8 | 671 | 847 | FLUSH (seq. 133) | 1 | PASS |

All 3 trials recovered the final parent-acknowledged key state and accepted
post-recovery operations. The run CSV records each seed, trial, counts,
termination timing, exit code, and recovery result. Successful temporary DB
directories are removed; failed trial directories retain their acknowledgment
journal, operation-start log, child stderr, and failure summary.

These are randomized active-workload process-termination observations, not
proof that termination landed inside a particular WAL write, flush, compaction
instruction, or byte-level persistence point. They do not model physical
power loss or storage-device failure.

## Verification and limitations

- Baseline before changes: `mvn test` passed 71 tests.
- Before removing the unused Spring application-context test, `mvnw
  -Pcrash-tests ... verify` passed 76 tests plus the Failsafe crash test and
  all 3 child trials. After the standalone Maven cleanup, `.\mvnw.cmd clean
  test` passed 75 tests and `.\mvnw.cmd package` succeeded on Java 17. The
  crash profile remains configured; it was not rerun during this cleanup.
- RocksDB baseline: profile compilation and the paired pilot completed after
  adding the Windows native classifier. An earlier attempt without that
  classifier failed with `librocksdbjni-win64.dll was not found inside JAR,
  and there is no fallback`; no results were taken from that attempt.
- Mixed/read-heavy workloads at 100,000 keys and all 1,000,000-operation runs
  remain unmeasured; the scale-up write-heavy results are available in their
  separate run-level CSV.

The observed performance and crash tests are evidence for these specific
configurations only. They do not establish production readiness, universal
crash safety, or physical power-loss durability.
