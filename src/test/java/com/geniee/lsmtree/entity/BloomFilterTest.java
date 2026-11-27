package com.geniee.lsmtree.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class BloomFilterTest {
    @Test
    void insertedKeysAreAlwaysReportedAsPossiblyPresent() {
        BloomFilter filter = new BloomFilter(1000, 0.001);

        for (int i = 0; i < 1000; i++) {
            filter.add("item-" + i);
        }

        for (int i = 0; i < 1000; i++) {
            assertTrue(filter.mightContain("item-" + i));
        }
    }

    @Test
    void definitelyAbsentKeyCanBeRejected() {
        BloomFilter filter = new BloomFilter(1000, 0.001);
        for (int i = 0; i < 1000; i++) {
            filter.add("item-" + i);
        }

        assertFalse(filter.mightContain("definitely-not-inserted"));
    }

    @Test
    void allocatesBitsAndHashFunctionsFromRequestedParameters() {
        int expectedInsertions = 100;
        double falsePositiveProbability = 0.01;
        BloomFilter filter = new BloomFilter(expectedInsertions, falsePositiveProbability);
        double ln2 = Math.log(2.0);
        int expectedBits = (int) Math.ceil(
                -expectedInsertions * Math.log(falsePositiveProbability) / (ln2 * ln2));
        int expectedHashes = Math.max(1, (int) Math.round((double) expectedBits / expectedInsertions * ln2));

        assertEquals(expectedBits, filter.bitCount());
        assertEquals(expectedHashes, filter.hashFunctionCount());
    }
}
