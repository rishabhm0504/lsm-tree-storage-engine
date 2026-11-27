package com.geniee.lsmtree.benchmark;

interface DatabaseBenchmarkAdapter extends AutoCloseable {
    void put(String key, String value) throws Exception;

    void get(String key) throws Exception;

    void flush() throws Exception;

    String durabilityDescription();

    String configurationDescription();

    @Override
    void close() throws Exception;
}
