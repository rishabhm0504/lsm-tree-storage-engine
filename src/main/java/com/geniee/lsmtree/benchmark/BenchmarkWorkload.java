package com.geniee.lsmtree.benchmark;

import java.util.Random;

final class BenchmarkWorkload {
    private BenchmarkWorkload() {
    }

    static Iterator iterator(long seed, int datasetSize, int valueSize, int writePercent) {
        return new Iterator(seed, datasetSize, valueSize, writePercent);
    }

    static String value(long seed, long ordinal, int valueSize) {
        String prefix = "s" + Long.toUnsignedString(seed, 16) + "-" + ordinal + "-";
        if (prefix.length() >= valueSize) {
            return prefix.substring(0, valueSize);
        }
        return prefix + "x".repeat(valueSize - prefix.length());
    }

    record Operation(boolean put, int keyIndex, String value) {
    }

    static final class Iterator {
        private final Random random;
        private final int datasetSize;
        private final int valueSize;
        private final int writePercent;
        private long ordinal;

        private Iterator(long seed, int datasetSize, int valueSize, int writePercent) {
            if (datasetSize <= 0 || valueSize <= 0 || writePercent < 0 || writePercent > 100) {
                throw new IllegalArgumentException("Invalid workload settings");
            }
            this.random = new Random(seed);
            this.datasetSize = datasetSize;
            this.valueSize = valueSize;
            this.writePercent = writePercent;
        }

        Operation next() {
            boolean put = random.nextInt(100) < writePercent;
            int keyIndex = random.nextInt(datasetSize);
            String value = put ? value(random.nextLong(), ordinal, valueSize) : null;
            ordinal++;
            return new Operation(put, keyIndex, value);
        }
    }
}
