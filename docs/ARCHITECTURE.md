# Architecture Reference

This is a concise diagram reference for the implementation described in the [full project report](../doc.md).

## Components

```mermaid
flowchart TB
    Clients[Java API / CLI / Benchmark] --> DB[DB facade]
    DB --> WAL[WriteAheadLog]
    DB --> MEM[Memtable: TreeMap]
    DB --> SST[SSTable flat sorted files]
    SST --> IDX[.idx sparse index]
    SST --> BF[.bf Bloom filter]
    MEM -->|snapshot and flush| SST
    SST -->|sorted cursors| MERGE[Priority-queue compaction]
    MERGE --> SST
```

### Responsibilities

- **DB** serializes operations, owns the WAL/memtable/SSTable list, assigns ordering through WAL sequence numbers, coordinates flush/compaction, and reports status/trace data.
- **WAL** stores checksummed PUT/DELETE operations and supports replay and force.
- **Memtable** stores the newest in-memory entry for each key in sorted order.
- **SSTable** is an immutable sorted flat file. Its index and filter are optional lookup accelerators; neither contains authoritative values.
- **CLI and benchmark** are clients of the DB API, not alternate storage implementations.
- The project is a standalone Java storage engine; it has no web framework or database HTTP endpoint.

## Write path

```mermaid
sequenceDiagram
    participant Client
    participant DB
    participant WAL
    participant Memtable
    Client->>DB: PUT or DELETE
    DB->>WAL: append record + sequence
    WAL-->>DB: sequence
    DB->>Memtable: apply value/tombstone
    DB->>WAL: force(true)
    opt memtable estimate reaches threshold
        DB->>DB: synchronously flush
    end
    DB-->>Client: success after force (and any threshold flush)
```

## Read path

```mermaid
flowchart LR
    Q[GET key] --> M{Memtable entry?}
    M -->|candidate| V[Compare sequence]
    M -->|miss| T[Visit each SSTable newest-first]
    T --> B{Bloom available?}
    B -->|negative| N[Skip this table]
    B -->|positive or unavailable| I[Sparse-index floor lookup]
    I --> R[Scan sorted records from offset]
    R --> V
    N --> T
    V --> F[Greatest sequence wins; memtable wins an equal sequence]
    F --> O[Value or not found for tombstone/absence]
```

## Flush and compaction

```mermaid
flowchart LR
    A[Snapshot sorted memtable] --> B[Force WAL]
    B --> C[Write and force temp SSTable]
    C --> D[Publish pending marker and final data]
    D --> E[Write optional sidecars and validate]
    E --> F[Register SSTable / update checkpoint]
    F --> G[Clear memtable]
```

```mermaid
flowchart LR
    A[Select at least two tables] --> B[Sorted record cursors]
    B --> C[Priority queue merge by key]
    C --> D[Highest sequence per key]
    D --> E[Write replacement and sidecars]
    E --> F{Compacting all tables?}
    F -->|No| G[Keep tombstones]
    F -->|Yes, with tombstones| H[Install tombstone-safe copy, then clean output]
    F -->|Yes, no tombstones| I[Install merged output]
    G --> J[Remove selected sources after replacement]
    H --> J
    I --> J
```

## Important correctness boundaries

- WAL is retained; checkpoint comparison skips replay of operations already represented by SSTables.
- SSTable data is authoritative; missing/corrupt sidecars disable the optimization and fall back to scanning.
- Partial compaction preserves tombstones. Full compaction removes them only after a tombstone-preserving replacement and clean output are installed.
- DB methods are synchronized and the directory is locked to one DB owner. Calls from multiple threads are safe but serialized.
- `FileChannel.force(true)` is requested before successful DB writes return. This is not a physical power-loss guarantee; there is no manifest or directory fsync.

See the [technical report](../doc.md) for record layouts, recovery details, test evidence, benchmark results, and limitations.
