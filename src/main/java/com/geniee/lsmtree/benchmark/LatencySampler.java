package com.geniee.lsmtree.benchmark;

import java.util.Arrays;
import java.util.Random;

/** Uniform reservoir sampling bounds percentile storage independently of run length. */
final class LatencySampler {
    static final int SAMPLE_CAPACITY = 50_000;

    private final long[] samples = new long[SAMPLE_CAPACITY];
    private final Random random;
    private long observations;
    private int size;

    LatencySampler(long seed) {
        random = new Random(seed);
    }

    void add(long latencyNanos) {
        observations++;
        if (size < samples.length) {
            samples[size++] = latencyNanos;
            return;
        }
        long index = random.nextLong(observations);
        if (index < samples.length) {
            samples[(int) index] = latencyNanos;
        }
    }

    int sampleCount() {
        return size;
    }

    double percentileMicros(double percentile) {
        if (size == 0 || !(percentile >= 0.0 && percentile <= 1.0)) {
            throw new IllegalArgumentException("Percentile requires samples and must be in [0, 1]");
        }
        long[] sorted = Arrays.copyOf(samples, size);
        Arrays.sort(sorted);
        int index = Math.max(0, (int) Math.ceil(percentile * size) - 1);
        return sorted[index] / 1_000.0;
    }
}
