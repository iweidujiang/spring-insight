package io.github.iweidujiang.springinsight.storage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 分钟汇总直方图：分位落在对应桶上，坏数据不当异常。
 *
 * @author 苏渡苇
 * @since 2026-12-11
 */
class MinuteLatencyHistogramTest {

    @Test
    void percentileUsesBinEdgeAndBlankDecodeStaysZero() {
        long[] counts = new long[MinuteLatencyHistogram.binCount()];
        counts[MinuteLatencyHistogram.binOf(10L)] = 94L;
        counts[MinuteLatencyHistogram.binOf(1_000L)] = 6L;
        assertEquals(1_000L, MinuteLatencyHistogram.percentile(counts, 0.95, 1_000L));

        long[] decoded = MinuteLatencyHistogram.decode(null);
        assertEquals(MinuteLatencyHistogram.binCount(), decoded.length);
        assertEquals(0L, MinuteLatencyHistogram.decode("nope,")[0]);
        assertEquals(94L, MinuteLatencyHistogram.decode(MinuteLatencyHistogram.encode(counts))[MinuteLatencyHistogram.binOf(10L)]);
    }
}
