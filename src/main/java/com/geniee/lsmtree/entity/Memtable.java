package com.geniee.lsmtree.entity;

import java.util.Collections;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * In-memory sorted map of the newest value or tombstone for each key.
 * Individual operations and snapshots are synchronized.
 *
 * <p>Memory usage is an estimate: each entry is charged 64 bytes of fixed
 * overhead plus two bytes per UTF-16 character in its key and, for values,
 * two bytes per UTF-16 character in its value. This is not an exact JVM heap
 * measurement.
 */
public final class Memtable {
    public static final long DEFAULT_SIZE_THRESHOLD_BYTES = 4L * 1024 * 1024;

    private static final long ESTIMATED_ENTRY_OVERHEAD_BYTES = 64;

    private final NavigableMap<String, Entry> entries = new TreeMap<>();
    private final long sizeThresholdBytes;
    private long approximateMemoryUsageBytes;

    public Memtable() {
        this(DEFAULT_SIZE_THRESHOLD_BYTES);
    }

    public Memtable(long sizeThresholdBytes) {
        if (sizeThresholdBytes <= 0) {
            throw new IllegalArgumentException("Memtable size threshold must be positive");
        }
        this.sizeThresholdBytes = sizeThresholdBytes;
    }

    public synchronized void put(String key, String value) {
        put(key, value, 0);
    }

    public synchronized void put(String key, String value, long sequenceNumber) {
        Objects.requireNonNull(key, "key");
        Entry entry = Entry.value(value, sequenceNumber);
        store(key, entry);
    }

    public synchronized void delete(String key) {
        delete(key, 0);
    }

    public synchronized void delete(String key, long sequenceNumber) {
        Objects.requireNonNull(key, "key");
        store(key, Entry.tombstone(sequenceNumber));
    }

    public synchronized Optional<String> get(String key) {
        Entry entry = entries.get(Objects.requireNonNull(key, "key"));
        if (entry == null || entry.type() == EntryType.TOMBSTONE) {
            return Optional.empty();
        }
        return Optional.of(entry.value());
    }

    public synchronized Optional<Entry> getEntry(String key) {
        return Optional.ofNullable(entries.get(Objects.requireNonNull(key, "key")));
    }

    public synchronized NavigableMap<String, Entry> entries() {
        return Collections.unmodifiableNavigableMap(new TreeMap<>(entries));
    }

    public synchronized int entryCount() {
        return entries.size();
    }

    public synchronized long approximateMemoryUsageBytes() {
        return approximateMemoryUsageBytes;
    }

    public synchronized long sizeThresholdBytes() {
        return sizeThresholdBytes;
    }

    public synchronized boolean isThresholdReached() {
        return approximateMemoryUsageBytes >= sizeThresholdBytes;
    }

    synchronized void clear() {
        entries.clear();
        approximateMemoryUsageBytes = 0;
    }

    public synchronized void apply(WriteAheadLog.Entry operation) {
        Objects.requireNonNull(operation, "operation");
        switch (Objects.requireNonNull(operation.operation(), "operation type")) {
            case PUT -> put(operation.key(), operation.value(), operation.sequenceNumber());
            case DELETE -> delete(operation.key(), operation.sequenceNumber());
        }
    }

    private void store(String key, Entry entry) {
        Entry previous = entries.get(key);
        long previousEstimate = previous == null ? 0 : estimateEntry(key, previous);
        long updatedMemoryUsage = Math.addExact(
                Math.subtractExact(approximateMemoryUsageBytes, previousEstimate),
                estimateEntry(key, entry));

        entries.put(key, entry);
        approximateMemoryUsageBytes = updatedMemoryUsage;
    }

    private static long estimateEntry(String key, Entry entry) {
        long estimatedCharacters = 2L * key.length();
        if (entry.type() == EntryType.VALUE) {
            estimatedCharacters += 2L * entry.value().length();
        }
        return ESTIMATED_ENTRY_OVERHEAD_BYTES + estimatedCharacters;
    }

    public enum EntryType {
        VALUE,
        TOMBSTONE
    }

    public record Entry(EntryType type, String value, long sequenceNumber) {
        public Entry(EntryType type, String value) {
            this(type, value, 0);
        }

        public Entry {
            Objects.requireNonNull(type, "type");
            Objects.requireNonNull(value, "value");
            if (sequenceNumber < 0) {
                throw new IllegalArgumentException("Sequence number must not be negative");
            }
            if (type == EntryType.TOMBSTONE && !value.isEmpty()) {
                throw new IllegalArgumentException("Tombstone entries cannot contain a value");
            }
        }

        public static Entry value(String value) {
            return value(value, 0);
        }

        public static Entry value(String value, long sequenceNumber) {
            return new Entry(EntryType.VALUE, Objects.requireNonNull(value, "value"), sequenceNumber);
        }

        public static Entry tombstone() {
            return tombstone(0);
        }

        public static Entry tombstone(long sequenceNumber) {
            return new Entry(EntryType.TOMBSTONE, "", sequenceNumber);
        }
    }
}
