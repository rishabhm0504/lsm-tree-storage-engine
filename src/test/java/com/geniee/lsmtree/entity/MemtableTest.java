package com.geniee.lsmtree.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class MemtableTest {
    @Test
    void insertsAndReadsValue() {
        Memtable memtable = new Memtable();

        memtable.put("name", "Rishabh");

        assertEquals("Rishabh", memtable.get("name").orElseThrow());
        assertEquals(1, memtable.entryCount());
    }

    @Test
    void updatingKeyReplacesValueWithoutIncreasingEntryCount() {
        Memtable memtable = new Memtable();
        memtable.put("name", "Rishabh");

        memtable.put("name", "Sam");

        assertEquals("Sam", memtable.get("name").orElseThrow());
        assertEquals(1, memtable.entryCount());
    }

    @Test
    void missingKeyReturnsEmpty() {
        Memtable memtable = new Memtable();

        assertTrue(memtable.get("missing").isEmpty());
        assertTrue(memtable.getEntry("missing").isEmpty());
    }

    @Test
    void deletionStoresDistinguishableTombstone() {
        Memtable memtable = new Memtable();
        memtable.put("name", "Rishabh");

        memtable.delete("name");

        assertTrue(memtable.get("name").isEmpty());
        assertEquals(
                Memtable.Entry.tombstone(),
                memtable.getEntry("name").orElseThrow());
        assertEquals(Memtable.EntryType.TOMBSTONE,
                memtable.getEntry("name").orElseThrow().type());
        assertEquals(1, memtable.entryCount());
    }

    @Test
    void iteratesEntriesInSortedKeyOrder() {
        Memtable memtable = new Memtable();
        memtable.put("c", "third");
        memtable.put("a", "first");
        memtable.put("b", "second");

        assertEquals(List.of("a", "b", "c"), List.copyOf(memtable.entries().keySet()));
        assertEquals("first", memtable.entries().get("a").value());
    }

    @Test
    void tracksApproximateMemoryOnInsertUpdateAndDelete() {
        Memtable memtable = new Memtable();

        memtable.put("ab", "xyz");
        assertEquals(74, memtable.approximateMemoryUsageBytes());

        memtable.put("ab", "x");
        assertEquals(70, memtable.approximateMemoryUsageBytes());

        memtable.delete("ab");
        assertEquals(68, memtable.approximateMemoryUsageBytes());
    }

    @Test
    void detectsConfiguredSizeThreshold() {
        Memtable belowThreshold = new Memtable(71);
        belowThreshold.put("ab", "x");
        assertFalse(belowThreshold.isThresholdReached());

        Memtable atThreshold = new Memtable(70);
        atThreshold.put("ab", "x");
        assertTrue(atThreshold.isThresholdReached());
        assertEquals(70, atThreshold.sizeThresholdBytes());
    }

    @Test
    void appliesWalOperationsAndKeepsTombstones() {
        Memtable memtable = new Memtable();

        memtable.apply(new WriteAheadLog.Entry(1, WriteAheadLog.Operation.PUT, "key", "value"));
        memtable.apply(new WriteAheadLog.Entry(2, WriteAheadLog.Operation.DELETE, "key", null));

        assertEquals(Memtable.EntryType.TOMBSTONE,
                memtable.getEntry("key").orElseThrow().type());
    }

    @Test
    void rejectsWalOperationWithoutType() {
        Memtable memtable = new Memtable();

        assertThrows(
                NullPointerException.class,
                () -> memtable.apply(new WriteAheadLog.Entry(1, null, "key", null)));
    }

    @Test
    void entriesReturnsAnImmutableSnapshot() {
        Memtable memtable = new Memtable();
        memtable.put("key", "value");
        Map<String, Memtable.Entry> snapshot = memtable.entries();

        assertThrows(
                UnsupportedOperationException.class,
                () -> snapshot.put("other", Memtable.Entry.value("value")));
        assertEquals(1, memtable.entryCount());
    }
}
