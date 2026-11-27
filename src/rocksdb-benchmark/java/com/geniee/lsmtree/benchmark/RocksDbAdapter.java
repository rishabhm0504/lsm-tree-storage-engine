package com.geniee.lsmtree.benchmark;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.rocksdb.FlushOptions;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.WriteOptions;

/** Compiled only by the optional rocksdb-benchmark Maven profile. */
final class RocksDbAdapter implements DatabaseBenchmarkAdapter {
    private final Options options;
    private final WriteOptions writeOptions;
    private final FlushOptions flushOptions;
    private final RocksDB database;

    private RocksDbAdapter(
            Options options, WriteOptions writeOptions, FlushOptions flushOptions, RocksDB database) {
        this.options = options;
        this.writeOptions = writeOptions;
        this.flushOptions = flushOptions;
        this.database = database;
    }

    static RocksDbAdapter open(Path directory) throws Exception {
        RocksDB.loadLibrary();
        Options options = new Options().setCreateIfMissing(true);
        WriteOptions writeOptions = new WriteOptions().setSync(true);
        FlushOptions flushOptions = new FlushOptions().setWaitForFlush(true);
        try {
            RocksDB database = RocksDB.open(options, directory.toString());
            return new RocksDbAdapter(options, writeOptions, flushOptions, database);
        } catch (Exception e) {
            flushOptions.close();
            writeOptions.close();
            options.close();
            throw e;
        }
    }

    @Override
    public void put(String key, String value) throws Exception {
        database.put(
                writeOptions,
                key.getBytes(StandardCharsets.UTF_8),
                value.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void get(String key) throws Exception {
        database.get(key.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void flush() throws Exception {
        database.flush(flushOptions);
    }

    @Override
    public String durabilityDescription() {
        return "RocksDB WriteOptions.sync=true for each PUT; explicit wait-for-flush final flush";
    }

    @Override
    public String configurationDescription() {
        return "rocksdbjni=10.4.2; default RocksDB options except createIfMissing=true; "
                + "writeBufferSize=RocksDB default; sync=true";
    }

    @Override
    public void close() {
        database.close();
        writeOptions.close();
        flushOptions.close();
        options.close();
    }
}
