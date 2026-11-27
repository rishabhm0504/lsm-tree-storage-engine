package com.geniee.lsmtree.entity;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Immutable sparse key-to-record-offset index for an SSTable. */
public final class SparseIndex {
    private final int interval;
    private final List<Entry> entries;

    SparseIndex(int interval, List<Entry> entries) {
        if (interval <= 0) {
            throw new IllegalArgumentException("Sparse index interval must be positive");
        }
        this.interval = interval;
        this.entries = List.copyOf(entries);
    }

    public int interval() {
        return interval;
    }

    public List<Entry> entries() {
        return entries;
    }

    public Optional<Entry> floorEntry(String key) {
        Objects.requireNonNull(key, "key");
        int low = 0;
        int high = entries.size() - 1;
        int floorIndex = -1;
        while (low <= high) {
            int middle = low + (high - low) / 2;
            int comparison = entries.get(middle).key().compareTo(key);
            if (comparison <= 0) {
                floorIndex = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return floorIndex < 0 ? Optional.empty() : Optional.of(entries.get(floorIndex));
    }

    public record Entry(String key, long offset) {
        public Entry {
            Objects.requireNonNull(key, "key");
            if (offset < 0) {
                throw new IllegalArgumentException("Sparse index offset must not be negative");
            }
        }
    }
}
