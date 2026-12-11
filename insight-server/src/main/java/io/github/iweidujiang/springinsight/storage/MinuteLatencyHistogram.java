package io.github.iweidujiang.springinsight.storage;

/**
 * 分钟汇总用的耗时直方图。桶边界固定，用来估算 p95，不保存每一条耗时。
 *
 * @author 苏渡苇
 * @since 2026-12-11
 */
public final class MinuteLatencyHistogram {

    /** 桶的上界（毫秒，含）。最后一桶是更长的耗时。 */
    private static final long[] EDGES_MS = {
            1L, 2L, 5L, 10L, 20L, 50L, 100L, 200L, 500L,
            1_000L, 2_000L, 5_000L, 10_000L, 30_000L, 60_000L
    };

    private MinuteLatencyHistogram() {
    }

    /**
     * @return 桶数量（含超出最后一条边界的那一桶）
     */
    public static int binCount() {
        return EDGES_MS.length + 1;
    }

    /**
     * @param durationMs 耗时；负数按 0
     * @return 落入的桶下标
     */
    public static int binOf(long durationMs) {
        long ms = Math.max(0L, durationMs);
        for (int i = 0; i < EDGES_MS.length; i++) {
            if (ms <= EDGES_MS[i]) {
                return i;
            }
        }
        return EDGES_MS.length;
    }

    /**
     * 按累计次数估算分位，取该桶的上界。最后一桶用见过的最大耗时。
     *
     * @param counts      各桶次数；长度不对或为空时返回 0
     * @param percentile  0～1
     * @param maxDuration 见过的最大耗时
     * @return 估算毫秒
     */
    public static long percentile(long[] counts, double percentile, long maxDuration) {
        if (counts == null || counts.length == 0) {
            return 0L;
        }
        long total = 0L;
        for (long count : counts) {
            if (count > 0L) {
                total += count;
            }
        }
        if (total <= 0L) {
            return 0L;
        }
        double p = Math.min(1.0, Math.max(0.0, percentile));
        long target = (long) Math.ceil(total * p);
        if (target < 1L) {
            target = 1L;
        }
        long seen = 0L;
        for (int i = 0; i < counts.length; i++) {
            long count = Math.max(0L, counts[i]);
            seen += count;
            if (seen >= target) {
                if (i >= EDGES_MS.length) {
                    return Math.max(EDGES_MS[EDGES_MS.length - 1], maxDuration);
                }
                return EDGES_MS[i];
            }
        }
        return Math.max(0L, maxDuration);
    }

    /**
     * @param counts 桶计数；空则写成全 0
     * @return 逗号分隔，长度固定
     */
    public static String encode(long[] counts) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < binCount(); i++) {
            if (i > 0) {
                out.append(',');
            }
            long value = counts != null && i < counts.length ? Math.max(0L, counts[i]) : 0L;
            out.append(value);
        }
        return out.toString();
    }

    /**
     * 解析直方图。空串或坏数据返回全 0，不抛异常。
     *
     * @param raw 逗号分隔
     * @return 长度固定的计数
     */
    public static long[] decode(String raw) {
        long[] counts = new long[binCount()];
        if (raw == null || raw.isBlank()) {
            return counts;
        }
        String[] parts = raw.split(",", -1);
        for (int i = 0; i < counts.length && i < parts.length; i++) {
            try {
                counts[i] = Math.max(0L, Long.parseLong(parts[i].trim()));
            } catch (NumberFormatException ignored) {
                counts[i] = 0L;
            }
        }
        return counts;
    }
}
