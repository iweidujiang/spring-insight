package io.github.iweidujiang.springinsight.storage.impl;

import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.storage.spi.DependencyEdgeAggregate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 从内存 Span 列表计算依赖边聚合，供 memory / file 与测试对照。
 *
 * @author 苏渡苇
 * @since 2026-11-30
 */
public final class DependencyEdgeCalculator {

    private DependencyEdgeCalculator() {
    }

    /**
     * @param spans           Span 列表
     * @param fromInclusiveMs 起始（含）；{@code <=0} 不限
     * @param toExclusiveMs   结束（不含）；{@code <=0} 不限
     * @return 边聚合（含 JDBC/REDIS/消息；由上层再过滤）
     */
    public static List<DependencyEdgeAggregate> fromSpans(
            List<TraceSpan> spans, long fromInclusiveMs, long toExclusiveMs) {
        record Key(String src, String tgt) {}
        Map<Key, long[]> agg = new HashMap<>();
        Map<Key, String> componentByKey = new HashMap<>();
        Map<Key, String> messagingOpByKey = new HashMap<>();
        if (spans != null) {
            for (TraceSpan s : spans) {
                if (s == null) {
                    continue;
                }
                long t = n(s.getStartTime());
                if (fromInclusiveMs > 0L && t < fromInclusiveMs) {
                    continue;
                }
                if (toExclusiveMs > 0L && t >= toExclusiveMs) {
                    continue;
                }
                String remote = s.getRemoteService();
                if (remote == null || remote.isBlank()) {
                    continue;
                }
                String src = s.getServiceName() != null ? s.getServiceName() : "";
                Key k = new Key(src, remote.trim());
                long[] a = agg.computeIfAbsent(k, x -> new long[]{0L, 0L, 0L, 0L});
                a[0]++;
                a[1] += ServiceAggregateCalculator.durationOf(s);
                if (t > a[2]) {
                    a[2] = t;
                }
                if (ServiceAggregateCalculator.isError(s)) {
                    a[3]++;
                }
                String component = s.getComponent() != null ? s.getComponent().trim() : "";
                if (!component.isEmpty()) {
                    componentByKey.putIfAbsent(k, component);
                }
                String op = messagingOperation(s);
                if (!op.isEmpty()) {
                    messagingOpByKey.putIfAbsent(k, op);
                }
            }
        }
        List<DependencyEdgeAggregate> out = new ArrayList<>();
        for (Map.Entry<Key, long[]> e : agg.entrySet()) {
            long cnt = e.getValue()[0];
            if (cnt <= 0) {
                continue;
            }
            out.add(new DependencyEdgeAggregate(
                    e.getKey().src(),
                    e.getKey().tgt(),
                    cnt,
                    e.getValue()[1],
                    e.getValue()[2],
                    componentByKey.get(e.getKey()),
                    messagingOpByKey.get(e.getKey()),
                    e.getValue()[3]));
        }
        return out;
    }

    /**
     * 仅错误 Span（用于错误拆解，避免全量快照）。
     *
     * @param spans           源列表
     * @param fromInclusiveMs 起始（含）
     * @param toExclusiveMs   结束（不含）
     * @return 错误 Span 快照副本
     */
    public static List<TraceSpan> errorSpans(
            List<TraceSpan> spans, long fromInclusiveMs, long toExclusiveMs) {
        List<TraceSpan> out = new ArrayList<>();
        if (spans == null) {
            return out;
        }
        for (TraceSpan s : spans) {
            if (s == null || !ServiceAggregateCalculator.isError(s)) {
                continue;
            }
            long t = n(s.getStartTime());
            if (fromInclusiveMs > 0L && t < fromInclusiveMs) {
                continue;
            }
            if (toExclusiveMs > 0L && t >= toExclusiveMs) {
                continue;
            }
            out.add(TraceSpan.snapshot(s));
        }
        return out;
    }

    /**
     * @param s Span
     * @return messaging.operation 标签；无则空串
     */
    public static String messagingOperation(TraceSpan s) {
        if (s == null || s.getTags() == null) {
            return "";
        }
        Object v = s.getTags().get("messaging.operation");
        if (v == null) {
            return "";
        }
        String op = String.valueOf(v).trim();
        return op.isEmpty() ? "" : op.toLowerCase(Locale.ROOT);
    }

    private static long n(Long v) {
        return v == null ? 0L : v;
    }
}
