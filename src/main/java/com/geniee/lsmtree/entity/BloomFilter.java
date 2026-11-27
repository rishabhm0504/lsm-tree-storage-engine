package com.geniee.lsmtree.entity;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Bloom filter sized with m = ceil(-n ln(p)/(ln(2)^2)) bits and
 * k = max(1, round((m/n) ln(2))) hash functions, where n is the expected
 * insertion count and p is the requested false-positive probability. At
 * least 8 bits are allocated.
 *
 * <p>Hashing uses FNV-1a 64-bit over UTF-8 bytes for h1, then a SplitMix64
 * finalizer for h2. The ith bit position is (h1 + i*h2) modulo bitCount.
 * Arithmetic overflow is intentional and deterministic.
 */
public final class BloomFilter {
    private static final double LN_2 = Math.log(2.0);
    private static final double LN_2_SQUARED = LN_2 * LN_2;
    private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
    private static final long FNV_PRIME = 0x100000001b3L;
    private static final long HASH_SEED = 0x9e3779b97f4a7c15L;

    private final int bitCount;
    private final int hashFunctionCount;
    private final byte[] bitArray;

    public BloomFilter(int expectedInsertions, double falsePositiveProbability) {
        if (expectedInsertions <= 0) {
            throw new IllegalArgumentException("Expected insertions must be positive");
        }
        if (!(falsePositiveProbability > 0.0 && falsePositiveProbability < 1.0)) {
            throw new IllegalArgumentException("False-positive probability must be between 0 and 1");
        }

        double calculatedBitCount = Math.ceil(
                -expectedInsertions * Math.log(falsePositiveProbability) / LN_2_SQUARED);
        if (!Double.isFinite(calculatedBitCount) || calculatedBitCount > Integer.MAX_VALUE - 7) {
            throw new IllegalArgumentException("Bloom filter is too large");
        }
        bitCount = Math.max(8, (int) calculatedBitCount);
        hashFunctionCount = Math.max(
                1,
                (int) Math.round((double) bitCount / expectedInsertions * LN_2));
        bitArray = new byte[(bitCount + 7) / 8];
    }

    private BloomFilter(int bitCount, int hashFunctionCount, byte[] bitArray) {
        if (bitCount <= 0 || hashFunctionCount <= 0 || bitArray.length != (bitCount + 7) / 8) {
            throw new IllegalArgumentException("Invalid Bloom filter dimensions");
        }
        this.bitCount = bitCount;
        this.hashFunctionCount = hashFunctionCount;
        this.bitArray = bitArray.clone();
    }

    public void add(String key) {
        Objects.requireNonNull(key, "key");
        long firstHash = hash(key);
        long secondHash = mix64(firstHash + HASH_SEED);
        if (secondHash == 0) {
            secondHash = HASH_SEED;
        }

        for (int i = 0; i < hashFunctionCount; i++) {
            int bitIndex = (int) Long.remainderUnsigned(firstHash + i * secondHash, bitCount);
            bitArray[bitIndex >>> 3] |= (byte) (1 << (bitIndex & 7));
        }
    }

    public boolean mightContain(String key) {
        Objects.requireNonNull(key, "key");
        long firstHash = hash(key);
        long secondHash = mix64(firstHash + HASH_SEED);
        if (secondHash == 0) {
            secondHash = HASH_SEED;
        }

        for (int i = 0; i < hashFunctionCount; i++) {
            int bitIndex = (int) Long.remainderUnsigned(firstHash + i * secondHash, bitCount);
            if ((bitArray[bitIndex >>> 3] & (1 << (bitIndex & 7))) == 0) {
                return false;
            }
        }
        return true;
    }

    public int bitCount() {
        return bitCount;
    }

    public int hashFunctionCount() {
        return hashFunctionCount;
    }

    byte[] bitArrayCopy() {
        return bitArray.clone();
    }

    static BloomFilter fromPersisted(int bitCount, int hashFunctionCount, byte[] bitArray) {
        return new BloomFilter(bitCount, hashFunctionCount, bitArray);
    }

    private static long hash(String key) {
        long hash = FNV_OFFSET_BASIS;
        for (byte value : key.getBytes(StandardCharsets.UTF_8)) {
            hash ^= value & 0xffL;
            hash *= FNV_PRIME;
        }
        return hash;
    }

    private static long mix64(long value) {
        value = (value ^ (value >>> 30)) * 0xbf58476d1ce4e5b9L;
        value = (value ^ (value >>> 27)) * 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }
}
