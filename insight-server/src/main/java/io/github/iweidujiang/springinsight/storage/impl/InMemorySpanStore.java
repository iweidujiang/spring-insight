package io.github.iweidujiang.springinsight.storage.impl;

import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.storage.SpanEnv;
import io.github.iweidujiang.springinsight.storage.spi.DependencyEdgeAggregate;
import io.github.iweidujiang.springinsight.storage.spi.JdbcSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.MongoSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.MessagingSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.ServiceOpSlice;
import io.github.iweidujiang.springinsight.storage.spi.RedisSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.ServiceAggregate;
import io.github.iweidujiang.springinsight.storage.spi.SpanStore;
import io.github.iweidujiang.springinsight.storage.spi.TraceSummary;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 进程内 List 环形缓冲实现（memory / file 的共用内核）。
 *
 * @since 2026-09-13
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
public class InMemorySpanStore implements SpanStore {

    private final InsightServerStorageProperties properties;
    private final String modeLabel;
    private final Object lock = new Object();
    private final List<TraceSpan> spans = new ArrayList<>();
    /** 因上限/时间裁剪累计丢弃条数 */
    private final AtomicLong evictedTotal = new AtomicLong();

    /**
     * @param properties 存储配置（maxSpans 等）
     * @param modeLabel  对外 mode 名
     */
    public InMemorySpanStore(InsightServerStorageProperties properties, String modeLabel) {
        this.properties = properties;
        this.modeLabel = modeLabel != null ? modeLabel : "memory";
    }

    @Override
    public String mode() {
        return modeLabel;
    }

    @Override
    public int saveAll(List<TraceSpan> batch) {
        if (batch == null || batch.isEmpty()) {
            return 0;
        }
        int added = 0;
        synchronized (lock) {
            for (TraceSpan span : batch) {
                if (span == null || span.getTraceId() == null || span.getSpanId() == null) {
                    continue;
                }
                spans.add(TraceSpan.snapshot(span));
                added++;
            }
            evictByCount();
        }
        return added;
    }

    @Override
    public List<TraceSpan> findByTraceId(String traceId) {
        synchronized (lock) {
            return spans.stream()
                    .filter(s -> traceId.equals(s.getTraceId()))
                    .sorted(Comparator.comparing(s -> n(s.getStartTime())))
                    .map(TraceSpan::snapshot)
                    .collect(Collectors.toList());
        }
    }

    @Override
    public List<TraceSpan> findRecent(int lastHours, int limit) {
        long since = sinceEpochMillis(lastHours);
        int max = Math.max(1, limit);
        synchronized (lock) {
            return spans.stream()
                    .filter(s -> n(s.getStartTime()) >= since)
                    .sorted(Comparator.comparing((TraceSpan s) -> n(s.getStartTime())).reversed())
                    .limit(max)
                    .map(TraceSpan::snapshot)
                    .collect(Collectors.toList());
        }
    }

    @Override
    public List<TraceSpan> findByService(String serviceName, int limit) {
        int max = Math.max(1, limit);
        synchronized (lock) {
            return spans.stream()
                    .filter(s -> serviceName.equals(s.getServiceName()))
                    .sorted(Comparator.comparing((TraceSpan s) -> n(s.getStartTime())).reversed())
                    .limit(max)
                    .map(TraceSpan::snapshot)
                    .collect(Collectors.toList());
        }
    }

    @Override
    public List<TraceSpan> snapshot() {
        synchronized (lock) {
            return spans.stream().map(TraceSpan::snapshot).collect(Collectors.toList());
        }
    }

    @Override
    public List<ServiceAggregate> aggregateSnapshot(long sinceEpoch, String service) {
        return aggregateSnapshot(sinceEpoch, 0L, service, null);
    }

    @Override
    public List<ServiceAggregate> aggregateSnapshot(long fromInclusiveMs, long toExclusiveMs,
                                                    String service, String env) {
        synchronized (lock) {
            return ServiceAggregateCalculator.fromSpans(
                    spansInEnv(env), fromInclusiveMs, toExclusiveMs, service);
        }
    }

    @Override
    public List<DependencyEdgeAggregate> aggregateDependencies(long fromInclusiveMs, long toExclusiveMs, String env) {
        synchronized (lock) {
            return DependencyEdgeCalculator.fromSpans(spansInEnv(env), fromInclusiveMs, toExclusiveMs);
        }
    }

    /**
     * 在已有列表上挑出 JDBC 调用，不另复制整表。
     */
    @Override
    public void visitJdbcSpans(long fromInclusiveMs, long toExclusiveMs, String service, String env,
                               Consumer<JdbcSpanSlice> consumer) {
        if (consumer == null) {
            return;
        }
        String filter = service == null ? "" : service.trim();
        String wanted = SpanEnv.normalize(env);
        synchronized (lock) {
            for (TraceSpan span : spans) {
                if (!isJdbc(span)) {
                    continue;
                }
                long start = n(span.getStartTime());
                if (fromInclusiveMs > 0L && start < fromInclusiveMs) {
                    continue;
                }
                if (toExclusiveMs > 0L && start >= toExclusiveMs) {
                    continue;
                }
                if (!filter.isEmpty() && (span.getServiceName() == null || !filter.equals(span.getServiceName()))) {
                    continue;
                }
                if (!SpanEnv.matches(span, wanted)) {
                    continue;
                }
                Map<String, String> tags = span.getTags();
                String sql = tags == null ? null : tags.get("db.sql");
                String sqlType = tags == null ? null : tags.get("db.sql_type");
                boolean slow = tags != null && "true".equalsIgnoreCase(tags.get("db.slow"));
                consumer.accept(new JdbcSpanSlice(
                        span.getTraceId(),
                        span.getSpanId(),
                        span.getServiceName(),
                        span.getOperationName(),
                        span.getRemoteService(),
                        start,
                        ServiceAggregateCalculator.durationOf(span),
                        ServiceAggregateCalculator.isError(span),
                        slow,
                        span.getSuccess(),
                        span.getStatusCode(),
                        span.getErrorCode(),
                        sql,
                        sqlType));
            }
        }
    }

    /**
     * @param span 候选
     * @return component 是否为 JDBC
     */
    private static boolean isJdbc(TraceSpan span) {
        if (span == null || span.getComponent() == null) {
            return false;
        }
        return "JDBC".equalsIgnoreCase(span.getComponent().trim());
    }

    /**
     * 在已有列表上挑出文档库调用，不另复制整表。
     */
    @Override
    public void visitMongoSpans(long fromInclusiveMs, long toExclusiveMs, String service, String env,
                                Consumer<MongoSpanSlice> consumer) {
        if (consumer == null) {
            return;
        }
        String filter = service == null ? "" : service.trim();
        String wanted = SpanEnv.normalize(env);
        synchronized (lock) {
            for (TraceSpan span : spans) {
                if (!isMongo(span)) {
                    continue;
                }
                long start = n(span.getStartTime());
                if (fromInclusiveMs > 0L && start < fromInclusiveMs) {
                    continue;
                }
                if (toExclusiveMs > 0L && start >= toExclusiveMs) {
                    continue;
                }
                if (!filter.isEmpty() && (span.getServiceName() == null || !filter.equals(span.getServiceName()))) {
                    continue;
                }
                if (!SpanEnv.matches(span, wanted)) {
                    continue;
                }
                Map<String, String> tags = span.getTags();
                String collection = tags == null ? null : tags.get("db.collection");
                String operation = tags == null ? null : tags.get("db.operation");
                boolean slow = tags != null && "true".equalsIgnoreCase(tags.get("db.slow"));
                consumer.accept(new MongoSpanSlice(
                        span.getTraceId(),
                        span.getSpanId(),
                        span.getServiceName(),
                        span.getOperationName(),
                        span.getRemoteService(),
                        start,
                        ServiceAggregateCalculator.durationOf(span),
                        ServiceAggregateCalculator.isError(span),
                        slow,
                        span.getSuccess(),
                        span.getStatusCode(),
                        span.getErrorCode(),
                        collection,
                        operation));
            }
        }
    }

    /**
     * @param span 候选
     * @return component 是否为文档库
     */
    private static boolean isMongo(TraceSpan span) {
        if (span == null || span.getComponent() == null) {
            return false;
        }
        return "MONGODB".equalsIgnoreCase(span.getComponent().trim());
    }

    /**
     * 在已有列表上挑出 Redis 调用，不另复制整表。
     */
    @Override
    public void visitRedisSpans(long fromInclusiveMs, long toExclusiveMs, String service, String env,
                                Consumer<RedisSpanSlice> consumer) {
        if (consumer == null) {
            return;
        }
        String filter = service == null ? "" : service.trim();
        String wanted = SpanEnv.normalize(env);
        synchronized (lock) {
            for (TraceSpan span : spans) {
                if (!isRedis(span)) {
                    continue;
                }
                long start = n(span.getStartTime());
                if (fromInclusiveMs > 0L && start < fromInclusiveMs) {
                    continue;
                }
                if (toExclusiveMs > 0L && start >= toExclusiveMs) {
                    continue;
                }
                if (!filter.isEmpty() && (span.getServiceName() == null || !filter.equals(span.getServiceName()))) {
                    continue;
                }
                if (!SpanEnv.matches(span, wanted)) {
                    continue;
                }
                Map<String, String> tags = span.getTags();
                String command = tags == null ? null : tags.get("redis.command");
                String key = tags == null ? null : tags.get("redis.key");
                boolean slow = tags != null && "true".equalsIgnoreCase(tags.get("redis.slow"));
                consumer.accept(new RedisSpanSlice(
                        span.getTraceId(),
                        span.getSpanId(),
                        span.getServiceName(),
                        span.getOperationName(),
                        span.getRemoteService(),
                        start,
                        ServiceAggregateCalculator.durationOf(span),
                        ServiceAggregateCalculator.isError(span),
                        slow,
                        span.getSuccess(),
                        span.getStatusCode(),
                        span.getErrorCode(),
                        command,
                        key));
            }
        }
    }

    /**
     * @param span 候选
     * @return component 是否为 REDIS
     */
    private static boolean isRedis(TraceSpan span) {
        if (span == null || span.getComponent() == null) {
            return false;
        }
        return "REDIS".equalsIgnoreCase(span.getComponent().trim());
    }

    /**
     * 在已有列表上挑出 Rabbit 与 Kafka 调用，不另复制整表。
     */
    @Override
    public void visitMessagingSpans(long fromInclusiveMs, long toExclusiveMs, String service, String env,
                                    Consumer<MessagingSpanSlice> consumer) {
        if (consumer == null) {
            return;
        }
        String filter = service == null ? "" : service.trim();
        String wanted = SpanEnv.normalize(env);
        synchronized (lock) {
            for (TraceSpan span : spans) {
                if (!isMessaging(span)) {
                    continue;
                }
                long start = n(span.getStartTime());
                if (fromInclusiveMs > 0L && start < fromInclusiveMs) {
                    continue;
                }
                if (toExclusiveMs > 0L && start >= toExclusiveMs) {
                    continue;
                }
                if (!filter.isEmpty() && (span.getServiceName() == null || !filter.equals(span.getServiceName()))) {
                    continue;
                }
                if (!SpanEnv.matches(span, wanted)) {
                    continue;
                }
                Map<String, String> tags = span.getTags();
                String operation = tags == null ? null : tags.get("messaging.operation");
                String destination = tags == null ? null : tags.get("messaging.destination");
                String routingKey = tags == null ? null : tags.get("messaging.rabbitmq.routing_key");
                boolean slow = tags != null && ("true".equalsIgnoreCase(tags.get("messaging.rabbitmq.slow"))
                        || "true".equalsIgnoreCase(tags.get("messaging.kafka.slow")));
                consumer.accept(new MessagingSpanSlice(
                        span.getTraceId(),
                        span.getSpanId(),
                        span.getServiceName(),
                        span.getOperationName(),
                        span.getRemoteService(),
                        span.getComponent(),
                        start,
                        ServiceAggregateCalculator.durationOf(span),
                        ServiceAggregateCalculator.isError(span),
                        slow,
                        span.getSuccess(),
                        span.getStatusCode(),
                        span.getErrorCode(),
                        operation,
                        destination,
                        routingKey));
            }
        }
    }

    /**
     * @param span 候选
     * @return component 是否为 Rabbit 或 Kafka
     */
    private static boolean isMessaging(TraceSpan span) {
        if (span == null || span.getComponent() == null) {
            return false;
        }
        String component = span.getComponent().trim();
        return "RABBITMQ".equalsIgnoreCase(component) || "KAFKA".equalsIgnoreCase(component);
    }

    /**
     * 在已有列表上挑出某个服务自己的调用，或指向它的调用，不另复制整表。
     */
    @Override
    public void visitServiceOps(long fromInclusiveMs, long toExclusiveMs, String serviceName,
                                boolean matchRemote, Consumer<ServiceOpSlice> consumer) {
        if (consumer == null) {
            return;
        }
        String filter = serviceName == null ? "" : serviceName.trim();
        if (filter.isEmpty()) {
            return;
        }
        synchronized (lock) {
            for (TraceSpan span : spans) {
                if (span == null) {
                    continue;
                }
                String name = matchRemote ? span.getRemoteService() : span.getServiceName();
                if (name == null || !filter.equals(name)) {
                    continue;
                }
                long start = n(span.getStartTime());
                if (fromInclusiveMs > 0L && start < fromInclusiveMs) {
                    continue;
                }
                if (toExclusiveMs > 0L && start >= toExclusiveMs) {
                    continue;
                }
                consumer.accept(new ServiceOpSlice(
                        span.getOperationName(),
                        ServiceAggregateCalculator.durationOf(span),
                        ServiceAggregateCalculator.isError(span)));
            }
        }
    }

    /**
     * 在已有列表上按服务取最晚开始时间，不另复制整表。
     */
    @Override
    public Map<String, Long> lastActivityEpochMsByService() {
        Map<String, Long> last = new LinkedHashMap<>();
        synchronized (lock) {
            for (TraceSpan span : spans) {
                if (span == null || span.getServiceName() == null || span.getServiceName().isBlank()) {
                    continue;
                }
                long start = n(span.getStartTime());
                if (start <= 0L) {
                    continue;
                }
                last.merge(span.getServiceName(), start, Math::max);
            }
        }
        return last;
    }

    @Override
    public List<TraceSpan> snapshotErrors(long fromInclusiveMs, long toExclusiveMs, String env) {
        synchronized (lock) {
            return DependencyEdgeCalculator.errorSpans(spansInEnv(env), fromInclusiveMs, toExclusiveMs);
        }
    }

    @Override
    public Map<String, List<String>> environmentsByService() {
        synchronized (lock) {
            Map<String, Set<String>> acc = new LinkedHashMap<>();
            for (TraceSpan span : spans) {
                if (span == null || span.getServiceName() == null || span.getServiceName().isBlank()) {
                    continue;
                }
                String env = SpanEnv.of(span);
                if (env.isEmpty()) {
                    continue;
                }
                acc.computeIfAbsent(span.getServiceName().trim(), key -> new TreeSet<>()).add(env);
            }
            Map<String, List<String>> out = new LinkedHashMap<>();
            for (Map.Entry<String, Set<String>> entry : acc.entrySet()) {
                out.put(entry.getKey(), List.copyOf(entry.getValue()));
            }
            return out;
        }
    }

    @Override
    public List<String> listEnvironments() {
        synchronized (lock) {
            Set<String> names = new LinkedHashSet<>();
            for (TraceSpan span : spans) {
                String env = SpanEnv.of(span);
                if (!env.isEmpty()) {
                    names.add(env);
                }
            }
            List<String> out = new ArrayList<>(names);
            out.sort(String::compareTo);
            return out;
        }
    }

    @Override
    public List<TraceSummary> listTraces(long sinceEpoch, String service, String status, String query,
                                          long minDurationMs, String pathPrefix, int offset, int limit,
                                          String sort, String env) {
        synchronized (lock) {
            List<TraceSummary> rows = TraceSummaryCalculator.collect(
                    spans, sinceEpoch, service, status, query, minDurationMs, pathPrefix);
            return TraceSummaryCalculator.page(keepTracesInEnv(rows, sinceEpoch, env), offset, limit, sort);
        }
    }

    @Override
    public long countTraces(long sinceEpoch, String service, String status, String query,
                            long minDurationMs, String pathPrefix, String env) {
        synchronized (lock) {
            List<TraceSummary> rows = TraceSummaryCalculator.collect(
                    spans, sinceEpoch, service, status, query, minDurationMs, pathPrefix);
            return keepTracesInEnv(rows, sinceEpoch, env).size();
        }
    }

    /**
     * 环境为空时返回内部列表本身，调用方不得修改。
     */
    private List<TraceSpan> spansInEnv(String env) {
        String wanted = SpanEnv.normalize(env);
        if (wanted.isEmpty()) {
            return spans;
        }
        List<TraceSpan> out = new ArrayList<>();
        for (TraceSpan span : spans) {
            if (wanted.equals(SpanEnv.of(span))) {
                out.add(span);
            }
        }
        return out;
    }

    /**
     * 链路摘要仍按整条 Trace 统计；指定环境时只留下该环境出现过的 Trace。
     */
    private List<TraceSummary> keepTracesInEnv(List<TraceSummary> rows, long sinceEpoch, String env) {
        String wanted = SpanEnv.normalize(env);
        if (wanted.isEmpty() || rows == null || rows.isEmpty()) {
            return rows;
        }
        long since = Math.max(0L, sinceEpoch);
        Set<String> ids = new LinkedHashSet<>();
        for (TraceSpan span : spans) {
            if (span == null || span.getTraceId() == null || span.getStartTime() == null) {
                continue;
            }
            if (span.getStartTime() < since) {
                continue;
            }
            if (wanted.equals(SpanEnv.of(span))) {
                ids.add(span.getTraceId());
            }
        }
        List<TraceSummary> out = new ArrayList<>();
        for (TraceSummary row : rows) {
            if (row != null && ids.contains(row.traceId())) {
                out.add(row);
            }
        }
        return out;
    }

    /**
     * 用给定列表替换内存内容（file 启动加载用）。
     *
     * @param loaded 已校验的 Span
     */
    public void replaceAll(List<TraceSpan> loaded) {
        synchronized (lock) {
            spans.clear();
            if (loaded != null) {
                for (TraceSpan s : loaded) {
                    if (s == null || s.getTraceId() == null || s.getSpanId() == null) {
                        continue;
                    }
                    spans.add(TraceSpan.snapshot(s));
                }
            }
            evictByCount();
        }
    }

    @Override
    public int size() {
        synchronized (lock) {
            return spans.size();
        }
    }

    @Override
    public long evictedCount() {
        return evictedTotal.get();
    }

    @Override
    public int purgeOlderThan(long cutoffEpochMs) {
        synchronized (lock) {
            int before = spans.size();
            spans.removeIf(s -> n(s.getStartTime()) < cutoffEpochMs);
            int removed = before - spans.size();
            if (removed > 0) {
                evictedTotal.addAndGet(removed);
            }
            return removed;
        }
    }

    @Override
    public int clearAll() {
        synchronized (lock) {
            int removed = spans.size();
            spans.clear();
            if (removed > 0) {
                evictedTotal.addAndGet(removed);
            }
            return removed;
        }
    }

    @Override
    public int purgeByService(String serviceName) {
        if (serviceName == null || serviceName.isBlank()) {
            return 0;
        }
        synchronized (lock) {
            int before = spans.size();
            spans.removeIf(s -> serviceName.equals(s.getServiceName()));
            int removed = before - spans.size();
            if (removed > 0) {
                evictedTotal.addAndGet(removed);
            }
            return removed;
        }
    }

    @Override
    public int enforceMaxCount() {
        synchronized (lock) {
            return evictByCount();
        }
    }

    private int evictByCount() {
        int max = Math.max(1, properties.getMaxSpans());
        int removed = 0;
        while (spans.size() > max) {
            // ArrayList：队头淘汰（FIFO）；勿用 List.removeFirst()（需 JDK 21）
            spans.remove(0);
            removed++;
        }
        if (removed > 0) {
            evictedTotal.addAndGet(removed);
        }
        return removed;
    }

    private static long sinceEpochMillis(int lastHours) {
        if (lastHours <= 0) {
            return 0L;
        }
        return Instant.now().minus(lastHours, ChronoUnit.HOURS).toEpochMilli();
    }

    private static long n(Long v) {
        return v != null ? v : 0L;
    }
}
