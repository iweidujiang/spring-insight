package io.github.iweidujiang.springinsight.storage.service;

import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.storage.SnapshotQueryTooLargeException;
import io.github.iweidujiang.springinsight.storage.SpanEnv;
import io.github.iweidujiang.springinsight.storage.QueryWindow;
import io.github.iweidujiang.springinsight.storage.SqlFingerprintNormalizer;
import io.github.iweidujiang.springinsight.storage.impl.TraceSummaryCalculator;
import io.github.iweidujiang.springinsight.storage.spi.DependencyEdgeAggregate;
import io.github.iweidujiang.springinsight.storage.spi.JdbcSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.MongoSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.MessagingSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.ServiceOpSlice;
import io.github.iweidujiang.springinsight.storage.spi.RedisSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.ServiceAggregate;
import io.github.iweidujiang.springinsight.storage.spi.SpanStore;
import io.github.iweidujiang.springinsight.storage.spi.TraceSummary;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StopWatch;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 链路 Span 门面：委托 {@link SpanStore} 读写，并在内存快照上做聚合查询。
 *
 * @since 2026-09-13
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
@Slf4j
@Service
public class TraceSpanPersistenceService {

    private final SpanStore spanStore;
    private final InsightServerStorageProperties storageProperties;
    private ServiceMinuteRollup minuteRollup;

    /**
     * 单测便捷构造（不启用快照预算）。
     *
     * @param spanStore 存储 SPI
     */
    public TraceSpanPersistenceService(SpanStore spanStore) {
        this(spanStore, null);
    }

    /**
     * @param spanStore          存储 SPI
     * @param storageProperties  存储配置（可空；空则不限制快照预算）
     */
    @Autowired
    public TraceSpanPersistenceService(SpanStore spanStore,
                                       InsightServerStorageProperties storageProperties) {
        this.spanStore = spanStore;
        this.storageProperties = storageProperties;
    }

    /**
     * @param minuteRollup 分钟汇总；没有则明细查询保持原样
     */
    @Autowired(required = false)
    public void setMinuteRollup(ServiceMinuteRollup minuteRollup) {
        this.minuteRollup = minuteRollup;
    }

    /**
     * 写入单条 Span。
     *
     * @param span 可为空（忽略）
     */
    public void saveTraceSpan(TraceSpan span) {
        if (span == null) {
            return;
        }
        saveTraceSpans(List.of(span));
    }

    /**
     * 批量写入 Span。
     *
     * @param batch 批次
     */
    public void saveTraceSpans(List<TraceSpan> batch) {
        if (batch == null || batch.isEmpty()) {
            log.debug("[存储] Span 列表为空，跳过");
            return;
        }
        StopWatch sw = new StopWatch();
        sw.start();
        int added = spanStore.saveAll(batch);
        if (minuteRollup != null) {
            minuteRollup.recordAll(batch);
        }
        sw.stop();
        log.info("[存储] 写入 {} 条 Span（mode={}），耗时={}ms，当前持有={}",
                added, spanStore.mode(), sw.getTotalTimeMillis(), spanStore.size());
    }

    /**
     * 配置的全量快照查询上限；{@code 0} 表示不限制。
     *
     * @return 上限条数
     */
    public int snapshotQueryMaxSpans() {
        if (storageProperties == null) {
            return 0;
        }
        return Math.max(0, storageProperties.getSnapshotQueryMaxSpans());
    }

    /**
     * 当前持有量是否超过全量快照预算。
     *
     * @return 超限时 true
     */
    public boolean isOverSnapshotBudget() {
        int max = snapshotQueryMaxSpans();
        return max > 0 && spanStore.size() > max;
    }

    /**
     * 拓扑依赖 / 错误拆解等重查询前校验；超限抛 {@link SnapshotQueryTooLargeException}。
     */
    public void assertHeavyQueryAllowed() {
        if (!isOverSnapshotBudget()) {
            return;
        }
        throw new SnapshotQueryTooLargeException(spanStore.size(), snapshotQueryMaxSpans());
    }

    /**
     * 带预算校验的全量快照。
     *
     * @return Span 快照
     */
    private List<TraceSpan> heavySnapshot() {
        assertHeavyQueryAllowed();
        return spanStore.snapshot();
    }

    /**
     * @param traceId Trace ID
     * @return 该 Trace 的 Span 列表
     */
    public List<TraceSpan> getTraceById(String traceId) {
        return spanStore.findByTraceId(traceId);
    }

    /**
     * @param lastHours 时间窗口
     * @param limit     条数
     * @return 最近 Span
     */
    public List<TraceSpan> getRecentSpans(int lastHours, int limit) {
        return spanStore.findRecent(lastHours, limit);
    }

    /**
     * 按 Trace ID 聚合的最近链路摘要（一行 = 一次请求）。
     *
     * @param lastHours     时间窗口（小时）
     * @param limit         最多返回几条 Trace
     * @param serviceName   可选服务过滤
     * @param status        all|error|ok
     * @param query         可选模糊匹配
     * @param minDurationMs 耗时下限
     * @param pathPrefix    可选根操作路径前缀（如 {@code /api/orders}）
     * @return 摘要行
     */
    public List<Map<String, Object>> getRecentTraceSummaries(
            int lastHours, int limit, String serviceName, String status, String query,
            long minDurationMs, String pathPrefix) {
        return getRecentTraceSummaries(
                QueryWindow.ofHours(lastHours), limit, serviceName, status, query, minDurationMs, pathPrefix);
    }

    /**
     * 按时间窗取最近链路摘要。
     *
     * @param window        观测窗
     * @param limit         上限
     * @param serviceName   可选服务
     * @param status        状态筛选
     * @param query         关键字
     * @param minDurationMs 最小耗时
     * @param pathPrefix    路径前缀
     * @return 摘要行
     */
    public List<Map<String, Object>> getRecentTraceSummaries(
            QueryWindow window, int limit, String serviceName, String status, String query,
            long minDurationMs, String pathPrefix) {
        return getRecentTraceSummaries(window, limit, serviceName, status, query, minDurationMs, pathPrefix, null);
    }

    /**
     * 按时间窗取最近链路摘要，可只看某一环境。
     *
     * @param env 环境名；空白表示不限。链路里至少有一条该环境的 Span 才入选
     * @return 摘要行
     */
    public List<Map<String, Object>> getRecentTraceSummaries(
            QueryWindow window, int limit, String serviceName, String status, String query,
            long minDurationMs, String pathPrefix, String env) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        long sinceTime = w.fromInclusiveMs();
        int max = Math.max(1, Math.min(2000, limit));
        String wanted = SpanEnv.normalize(env);
        // 大数据量走 SPI 分页聚合，避免复制全量快照
        if (isOverSnapshotBudget()) {
            List<TraceSummary> page = spanStore.listTraces(
                    sinceTime, serviceName, status, query, minDurationMs, pathPrefix,
                    0, Math.min(2000, Math.max(max, max * 2)), "time_desc", wanted);
            List<Map<String, Object>> out = new ArrayList<>(page.size());
            for (TraceSummary row : page) {
                if (!w.contains(row.startTime())) {
                    continue;
                }
                out.add(TraceSummaryCalculator.toMap(row));
                if (out.size() >= max) {
                    break;
                }
            }
            return out;
        }
        List<TraceSpan> all = spanStore.snapshot();
        List<TraceSummary> rows = TraceSummaryCalculator.collect(
                all, sinceTime, serviceName, status, query, minDurationMs, pathPrefix);
        if (!wanted.isEmpty()) {
            java.util.Set<String> ids = new java.util.HashSet<>();
            for (TraceSpan span : all) {
                if (span == null || span.getTraceId() == null || !w.contains(n(span.getStartTime()))) {
                    continue;
                }
                if (wanted.equals(SpanEnv.of(span))) {
                    ids.add(span.getTraceId());
                }
            }
            rows.removeIf(row -> row == null || !ids.contains(row.traceId()));
        }
        rows.removeIf(row -> !w.contains(row.startTime()));
        rows.sort((a, b) -> Long.compare(b.startTime(), a.startTime()));
        if (rows.size() > max) {
            rows = rows.subList(0, max);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (TraceSummary row : rows) {
            out.add(TraceSummaryCalculator.toMap(row));
        }
        return out;
    }

    /**
     * 选取 Trace 展示用根 Span：优先无 parent；否则 parent 不在本 Trace 内（跨服务入站）；
     * 再否则取最早开始的 Span（避免列表落成 {@code (unknown)}）。
     * 同级时优先 {@code SERVER}，避免入口与首个出站 CLIENT 同时缺本地 parent 时误选 CLIENT。
     */
    static TraceSpan pickTraceRootSpan(List<TraceSpan> spans) {
        if (spans == null || spans.isEmpty()) {
            return null;
        }
        Set<String> ids = new HashSet<>();
        for (TraceSpan s : spans) {
            if (s.getSpanId() != null && !s.getSpanId().isBlank()) {
                ids.add(s.getSpanId());
            }
        }
        TraceSpan best = null;
        int bestRank = Integer.MAX_VALUE;
        int bestKindRank = Integer.MAX_VALUE;
        long bestStart = Long.MAX_VALUE;
        for (TraceSpan s : spans) {
            String parent = s.getParentSpanId();
            int rank;
            if (parent == null || parent.isBlank()) {
                rank = 0;
            } else if (!ids.contains(parent)) {
                rank = 1;
            } else {
                rank = 2;
            }
            int kindRank = "SERVER".equalsIgnoreCase(s.getSpanKind()) ? 0 : 1;
            long start = n(s.getStartTime());
            if (rank < bestRank
                    || (rank == bestRank && kindRank < bestKindRank)
                    || (rank == bestRank && kindRank == bestKindRank && start < bestStart)) {
                best = s;
                bestRank = rank;
                bestKindRank = kindRank;
                bestStart = start;
            }
        }
        return best;
    }

    /**
     * 规范化路径前缀：去空白；无前导 {@code /} 时补上（纯方法名如 GET 不处理）。
     */
    static String normalizePathPrefix(String pathPrefix) {
        if (pathPrefix == null) {
            return "";
        }
        String p = pathPrefix.trim();
        if (p.isEmpty()) {
            return "";
        }
        // 允许用户粘贴 "GET /api/x"：只取路径部分
        int sp = p.indexOf(' ');
        if (sp > 0 && p.substring(0, sp).matches("(?i)GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS")) {
            p = p.substring(sp + 1).trim();
        }
        if (p.isEmpty()) {
            return "";
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        return p.toLowerCase();
    }

    /**
     * 根操作名是否匹配路径前缀（{@code GET /api/orders/1} 匹配 {@code /api/orders}）。
     */
    static boolean operationPathMatchesPrefix(String operationName, String normalizedPrefix) {
        if (normalizedPrefix == null || normalizedPrefix.isEmpty()) {
            return true;
        }
        if (operationName == null || operationName.isBlank()) {
            return false;
        }
        String op = operationName.trim();
        int sp = op.indexOf(' ');
        String path = sp > 0 ? op.substring(sp + 1).trim() : op;
        if (path.isEmpty()) {
            return false;
        }
        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        return path.toLowerCase().startsWith(normalizedPrefix);
    }

    /**
     * @return 去重后的服务名列表
     */
    public List<String> getAllServiceNames() {
        return getAllServiceNames(null);
    }

    /**
     * 去重后的服务名。指定环境时只保留该环境出现过的服务。
     *
     * @param env 环境名；空白表示不限
     * @return 服务名
     */
    public List<String> getAllServiceNames(String env) {
        String wanted = SpanEnv.normalize(env);
        if (isOverSnapshotBudget()) {
            return spanStore.aggregateSnapshot(0L, 0L, null, wanted).stream()
                    .map(ServiceAggregate::serviceName)
                    .filter(Objects::nonNull)
                    .filter(n -> !n.isBlank())
                    .distinct()
                    .sorted()
                    .collect(Collectors.toList());
        }
        return spanStore.snapshot().stream()
                .filter(span -> SpanEnv.matches(span, wanted))
                .map(TraceSpan::getServiceName)
                .filter(Objects::nonNull)
                .filter(n -> !n.isBlank())
                .distinct()
                .sorted()
                .collect(Collectors.toList());
    }

    /**
     * @return 已上报的环境名，按字典序
     */
    public List<String> listEnvironments() {
        List<String> names = spanStore.listEnvironments();
        return names == null ? List.of() : names;
    }

    /**
     * @return 各服务出现过的环境名；没有环境名的 Span 不计入
     */
    public Map<String, List<String>> environmentsByService() {
        Map<String, List<String>> raw = spanStore.environmentsByService();
        return raw == null ? Map.of() : raw;
    }

    /**
     * 各服务最近一次 Span 开始时间（全库，不受查询时间窗限制）。
     * <p>按服务取最晚开始时间，明细再多也不装入整表。</p>
     *
     * @return serviceName → max(startTime)；无 Span 的服务不会出现
     */
    public Map<String, Long> getLastActivityEpochMsByService() {
        Map<String, Long> last = spanStore.lastActivityEpochMsByService();
        return last == null ? Map.of() : last;
    }

    /**
     * 服务间依赖边汇总（拓扑用）。
     * <p>不含 {@code component=JDBC}/{@code REDIS}/{@code RABBITMQ}。Kafka Topic 以消息节点进入拓扑，不计入热点依赖。</p>
     *
     * @param lastHours 时间窗口；{@code <=0} 不限
     * @return 依赖边汇总
     */
    public List<Map<String, Object>> getServiceDependencies(int lastHours) {
        return getServiceDependenciesBetween(sinceEpochMillis(lastHours), 0L);
    }

    /**
     * 按观测窗取拓扑边。
     *
     * @param window 观测窗
     * @return 依赖边
     */
    public List<Map<String, Object>> getServiceDependencies(QueryWindow window) {
        return getServiceDependencies(window, null);
    }

    /**
     * 按观测窗和环境取拓扑边。
     *
     * @param window 观测窗
     * @param env    环境名；空白表示不限
     * @return 依赖边
     */
    public List<Map<String, Object>> getServiceDependencies(QueryWindow window, String env) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        return getServiceDependenciesBetween(w.fromInclusiveMs(), w.toExclusiveMs(), env);
    }

    /**
     * 半开区间 {@code [fromInclusiveMs, toExclusiveMs)} 内的拓扑边。
     * <p>
     * {@code fromInclusiveMs <= 0} 不设下界；{@code toExclusiveMs <= 0} 不设上界。
     * </p>
     *
     * @param fromInclusiveMs 起始（含）
     * @param toExclusiveMs   结束（不含）
     * @return 依赖边汇总（含 last_seen）
     */
    public List<Map<String, Object>> getServiceDependenciesBetween(long fromInclusiveMs, long toExclusiveMs) {
        return getServiceDependenciesBetween(fromInclusiveMs, toExclusiveMs, null);
    }

    /**
     * 半开区间内的拓扑边，可按环境过滤。
     *
     * @param env 环境名；空白表示不限
     * @return 依赖边汇总（含 last_seen）
     */
    public List<Map<String, Object>> getServiceDependenciesBetween(long fromInclusiveMs, long toExclusiveMs, String env) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (DependencyEdgeAggregate edge : spanStore.aggregateDependencies(fromInclusiveMs, toExclusiveMs, env)) {
            if (edge == null || edge.callCount() <= 0) {
                continue;
            }
            if (isTopologyExcludedComponent(edge.component())) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("source_service", edge.sourceService() != null ? edge.sourceService() : "");
            row.put("target_service", edge.targetService() != null ? edge.targetService() : "");
            row.put("call_count", edge.callCount());
            row.put("avg_duration", edge.durationSumMs() / (double) edge.callCount());
            if (isKafkaComponentName(edge.component())) {
                row.put("edge_kind", "messaging");
                row.put("target_node_kind", "messaging");
                row.put("component", "KAFKA");
                String op = edge.messagingOperation();
                if (op != null && !op.isBlank()) {
                    row.put("messaging_operation", op.trim().toLowerCase(Locale.ROOT));
                }
            }
            if (isMongoComponentName(edge.component())) {
                row.put("edge_kind", "datastore");
                row.put("target_node_kind", "datastore");
                row.put("component", "MONGODB");
            }
            row.put("error_count", edge.errorCount());
            long lastMs = edge.lastStartMs();
            if (lastMs > 0L) {
                row.put("last_seen", Instant.ofEpochMilli(lastMs).truncatedTo(ChronoUnit.SECONDS).toString());
                row.put("last_seen_epoch_ms", lastMs);
            }
            out.add(row);
        }
        return out;
    }

    /**
     * JDBC 追踪汇总（数据库页）：仅 {@code component=JDBC}。
     *
     * @param lastHours   时间窗小时；{@code <=0} 不限
     * @param serviceName 可选业务服务过滤（Span.serviceName）
     * @param recentLimit 最近 JDBC Span 条数
     * @return hours / kpis / byRemote / byFingerprint / recent
     */
    public Map<String, Object> getJdbcSummary(int lastHours, String serviceName, int recentLimit) {
        return getJdbcSummary(QueryWindow.ofHours(lastHours), serviceName, recentLimit);
    }

    /**
     * JDBC 追踪汇总（支持绝对时间窗）。
     *
     * @param window      观测窗
     * @param serviceName 可选服务
     * @param recentLimit 最近 Span 条数
     * @return hours / from / to / kpis / byRemote / byFingerprint / recent
     */
    public Map<String, Object> getJdbcSummary(QueryWindow window, String serviceName, int recentLimit) {
        return getJdbcSummary(window, serviceName, recentLimit, null);
    }

    /**
     * JDBC 追踪汇总，可按环境过滤。
     *
     * @param env 环境名；空白表示不限
     * 明细超过全量查询上限时不装入整表，只扫 JDBC 并在结果里标明 {@code aggregated=true}。
     *
     * @return hours / from / to / kpis / byRemote / byFingerprint / recent
     */
    public Map<String, Object> getJdbcSummary(QueryWindow window, String serviceName, int recentLimit, String env) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        String svc = serviceName != null ? serviceName.trim() : "";
        String wanted = SpanEnv.normalize(env);
        int recentMax = Math.max(1, Math.min(recentLimit, 200));
        JdbcRollup rollup = new JdbcRollup(recentMax);
        boolean aggregated = isOverSnapshotBudget();
        if (aggregated) {
            spanStore.visitJdbcSpans(w.fromInclusiveMs(), w.toExclusiveMs(), svc, wanted, rollup::add);
        } else {
            for (TraceSpan s : heavySnapshot()) {
                if (s == null || !isJdbcComponent(s)) {
                    continue;
                }
                if (!SpanEnv.matches(s, wanted)) {
                    continue;
                }
                if (!w.contains(n(s.getStartTime()))) {
                    continue;
                }
                if (!svc.isEmpty() && (s.getServiceName() == null || !svc.equals(s.getServiceName()))) {
                    continue;
                }
                rollup.add(sliceOf(s));
            }
        }
        Map<String, Object> body = rollup.toBody(w, svc);
        if (aggregated) {
            body.put("aggregated", true);
        }
        return body;
    }

    /**
     * 文档库追踪汇总（数据库页）：按集合和动作聚合，与 SQL 指纹分开。
     * 明细超过全量查询上限时只扫文档库调用，并标明 {@code aggregated=true}。
     *
     * @param window      观测窗
     * @param serviceName 可选服务
     * @param env         环境名；空白表示不限
     * @return hours / from / to / kpis / byCollection
     */
    public Map<String, Object> getMongoSummary(QueryWindow window, String serviceName, String env) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        String svc = serviceName != null ? serviceName.trim() : "";
        String wanted = SpanEnv.normalize(env);
        MongoRollup rollup = new MongoRollup();
        boolean aggregated = isOverSnapshotBudget();
        if (aggregated) {
            spanStore.visitMongoSpans(w.fromInclusiveMs(), w.toExclusiveMs(), svc, wanted, rollup::add);
        } else {
            for (TraceSpan s : heavySnapshot()) {
                if (s == null || !isMongoComponent(s)) {
                    continue;
                }
                if (!SpanEnv.matches(s, wanted)) {
                    continue;
                }
                if (!w.contains(n(s.getStartTime()))) {
                    continue;
                }
                if (!svc.isEmpty() && (s.getServiceName() == null || !svc.equals(s.getServiceName()))) {
                    continue;
                }
                rollup.add(mongoSliceOf(s));
            }
        }
        Map<String, Object> body = rollup.toBody(w, svc);
        if (aggregated) {
            body.put("aggregated", true);
        }
        return body;
    }

    /**
     * 把一条文档库 Span 收成汇总行。
     *
     * @param span 文档库 Span
     * @return 汇总用的一行
     */
    private static MongoSpanSlice mongoSliceOf(TraceSpan span) {
        long dur = n(span.getDurationMs());
        if (dur <= 0 && span.getEndTime() != null) {
            dur = Math.max(0L, n(span.getEndTime()) - n(span.getStartTime()));
        }
        return new MongoSpanSlice(
                span.getTraceId(),
                span.getSpanId(),
                span.getServiceName(),
                span.getOperationName(),
                span.getRemoteService(),
                n(span.getStartTime()),
                Math.max(0L, dur),
                isError(span),
                isMongoSlow(span),
                span.getSuccess(),
                span.getStatusCode(),
                span.getErrorCode(),
                tagValue(span, "db.collection"),
                mongoOperationOf(span));
    }

    /**
     * 文档库动作：优先用上报的 {@code db.operation}，否则从操作名里取。
     *
     * @param span 文档库 Span
     * @return 动作名；认不出时为空串
     */
    private static String mongoOperationOf(TraceSpan span) {
        String tagged = tagValue(span, "db.operation");
        if (tagged != null && !tagged.isBlank()) {
            return tagged.trim();
        }
        String op = span.getOperationName();
        if (op == null) {
            return "";
        }
        String trimmed = op.trim();
        if (trimmed.regionMatches(true, 0, "MONGODB ", 0, 8)) {
            String rest = trimmed.substring(8).trim();
            int space = rest.indexOf(' ');
            return space < 0 ? rest : rest.substring(0, space);
        }
        return trimmed;
    }

    /**
     * 把一条 JDBC Span 收成汇总行。耗时与慢查询标记与原先逐条扫描一致。
     *
     * @param span JDBC Span
     * @return 汇总用的一行
     */
    private static JdbcSpanSlice sliceOf(TraceSpan span) {
        long dur = n(span.getDurationMs());
        if (dur <= 0 && span.getEndTime() != null) {
            dur = Math.max(0L, n(span.getEndTime()) - n(span.getStartTime()));
        }
        return new JdbcSpanSlice(
                span.getTraceId(),
                span.getSpanId(),
                span.getServiceName(),
                span.getOperationName(),
                span.getRemoteService(),
                n(span.getStartTime()),
                Math.max(0L, dur),
                isError(span),
                isJdbcSlow(span),
                span.getSuccess(),
                span.getStatusCode(),
                span.getErrorCode(),
                tagValue(span, "db.sql"),
                tagValue(span, "db.sql_type"));
    }

    /**
     * 数据库页的累加器。样例只留有限条，指纹最多 50 条。
     */
    private static final class JdbcRollup {
        private final int recentMax;
        private final List<Long> durations = new ArrayList<>();
        private long errorCount;
        private long slowCount;
        private final Map<String, long[]> byRemoteAgg = new HashMap<>();
        private final Map<String, Long> byRemoteMax = new HashMap<>();
        private final Map<String, List<Long>> fpDurations = new HashMap<>();
        private final Map<String, long[]> fpErrSlow = new HashMap<>();
        private final Map<String, JdbcSpanSlice> fpSample = new HashMap<>();
        private final Map<String, String> fpText = new HashMap<>();
        private final Map<String, String> fpRemote = new HashMap<>();
        private final Map<String, String> fpType = new HashMap<>();
        private final PriorityQueue<JdbcSpanSlice> recent = new PriorityQueue<>(
                java.util.Comparator.comparingLong(JdbcSpanSlice::startTime));

        private JdbcRollup(int recentMax) {
            this.recentMax = recentMax;
        }

        /**
         * 计入一条 JDBC 调用。
         *
         * @param slice 汇总行；空则忽略
         */
        private void add(JdbcSpanSlice slice) {
            if (slice == null) {
                return;
            }
            long dur = Math.max(0L, slice.durationMs());
            durations.add(dur);
            if (slice.error()) {
                errorCount++;
            }
            if (slice.slow()) {
                slowCount++;
            }
            String remote = slice.remoteService();
            if (remote == null || remote.isBlank()) {
                remote = "(unknown)";
            }
            long[] counts = byRemoteAgg.computeIfAbsent(remote, key -> new long[]{0L, 0L, 0L, 0L});
            counts[0]++;
            if (slice.error()) {
                counts[1]++;
            }
            if (slice.slow()) {
                counts[2]++;
            }
            counts[3] += dur;
            byRemoteMax.merge(remote, dur, Math::max);

            String fingerprint = SqlFingerprintNormalizer.normalize(slice.sql());
            if (!fingerprint.isEmpty()) {
                String key = fingerprint + "\0" + remote;
                fpDurations.computeIfAbsent(key, ignored -> new ArrayList<>()).add(dur);
                long[] errSlow = fpErrSlow.computeIfAbsent(key, ignored -> new long[]{0L, 0L});
                if (slice.error()) {
                    errSlow[0]++;
                }
                if (slice.slow()) {
                    errSlow[1]++;
                }
                fpSample.putIfAbsent(key, slice);
                fpText.putIfAbsent(key, fingerprint);
                fpRemote.putIfAbsent(key, remote);
                String type = slice.sqlType();
                if (type == null || type.isBlank()) {
                    type = SqlFingerprintNormalizer.sqlType(fingerprint);
                }
                fpType.putIfAbsent(key, type == null ? "" : type);
            }
            recent.add(slice);
            while (recent.size() > recentMax) {
                recent.poll();
            }
        }

        /**
         * @param window 观测窗
         * @param serviceName 服务筛选，可为空
         * @return 与数据库页约定的响应
         */
        private Map<String, Object> toBody(QueryWindow window, String serviceName) {
            Map<String, Object> kpis = new LinkedHashMap<>();
            kpis.put("spanCount", durations.size());
            kpis.put("errorCount", errorCount);
            kpis.put("slowCount", slowCount);
            if (durations.isEmpty()) {
                kpis.put("avgMs", 0.0);
                kpis.put("p95Ms", 0L);
                kpis.put("maxMs", 0L);
            } else {
                List<Long> sorted = new ArrayList<>(durations);
                sorted.sort(Long::compareTo);
                long sum = 0L;
                for (Long duration : sorted) {
                    sum += duration;
                }
                kpis.put("avgMs", Math.round((sum / (double) sorted.size()) * 100.0) / 100.0);
                kpis.put("p95Ms", percentile(sorted, 0.95));
                kpis.put("maxMs", sorted.get(sorted.size() - 1));
            }

            List<Map<String, Object>> byRemote = new ArrayList<>();
            for (Map.Entry<String, long[]> entry : byRemoteAgg.entrySet()) {
                long count = entry.getValue()[0];
                if (count <= 0) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("remoteService", entry.getKey());
                row.put("callCount", count);
                row.put("errorCount", entry.getValue()[1]);
                row.put("slowCount", entry.getValue()[2]);
                row.put("avgMs", Math.round((entry.getValue()[3] / (double) count) * 100.0) / 100.0);
                row.put("maxMs", byRemoteMax.getOrDefault(entry.getKey(), 0L));
                byRemote.add(row);
            }
            byRemote.sort((left, right) -> Long.compare(
                    ((Number) right.get("callCount")).longValue(),
                    ((Number) left.get("callCount")).longValue()));

            List<Map<String, Object>> byFingerprint = new ArrayList<>();
            for (Map.Entry<String, List<Long>> entry : fpDurations.entrySet()) {
                String key = entry.getKey();
                List<Long> values = entry.getValue();
                if (values == null || values.isEmpty()) {
                    continue;
                }
                List<Long> sorted = new ArrayList<>(values);
                sorted.sort(Long::compareTo);
                long sum = 0L;
                for (Long duration : sorted) {
                    sum += duration;
                }
                long[] errSlow = fpErrSlow.getOrDefault(key, new long[]{0L, 0L});
                JdbcSpanSlice sample = fpSample.get(key);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("fingerprint", fpText.getOrDefault(key, ""));
                row.put("sqlType", fpType.getOrDefault(key, ""));
                row.put("remoteService", fpRemote.getOrDefault(key, ""));
                row.put("callCount", (long) sorted.size());
                row.put("errorCount", errSlow[0]);
                row.put("slowCount", errSlow[1]);
                row.put("avgMs", Math.round((sum / (double) sorted.size()) * 100.0) / 100.0);
                row.put("p95Ms", percentile(sorted, 0.95));
                row.put("maxMs", sorted.get(sorted.size() - 1));
                if (sample != null) {
                    row.put("sampleSql", sample.sql());
                    row.put("sampleTraceId", sample.traceId());
                    row.put("sampleSpanId", sample.spanId());
                    row.put("sampleServiceName", sample.serviceName());
                }
                byFingerprint.add(row);
            }
            byFingerprint.sort((left, right) -> Long.compare(
                    ((Number) right.get("p95Ms")).longValue(),
                    ((Number) left.get("p95Ms")).longValue()));
            if (byFingerprint.size() > 50) {
                byFingerprint = new ArrayList<>(byFingerprint.subList(0, 50));
            }

            List<JdbcSpanSlice> newest = new ArrayList<>(recent);
            newest.sort((left, right) -> Long.compare(right.startTime(), left.startTime()));
            List<Map<String, Object>> recentRows = new ArrayList<>();
            for (JdbcSpanSlice slice : newest) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("traceId", slice.traceId());
                row.put("spanId", slice.spanId());
                row.put("serviceName", slice.serviceName());
                row.put("operationName", slice.operationName());
                row.put("remoteService", slice.remoteService());
                row.put("startTime", slice.startTime());
                row.put("durationMs", Math.max(0L, slice.durationMs()));
                row.put("statusCode", slice.statusCode());
                row.put("errorCode", slice.errorCode());
                row.put("success", slice.success());
                row.put("slow", slice.slow());
                row.put("sqlType", slice.sqlType());
                row.put("sql", slice.sql());
                recentRows.add(row);
            }

            Map<String, Object> body = new LinkedHashMap<>();
            putWindowEcho(body, window);
            body.put("serviceName", serviceName);
            body.put("kpis", kpis);
            body.put("byRemote", byRemote);
            body.put("byFingerprint", byFingerprint);
            body.put("recent", recentRows);
            return body;
        }
    }

    /**
     * 数据库页文档库累加器。按集合和动作汇总，最多保留 50 行。
     */
    private static final class MongoRollup {
        private final List<Long> durations = new ArrayList<>();
        private long errorCount;
        private long slowCount;
        private final Map<String, List<Long>> groupDurations = new HashMap<>();
        private final Map<String, long[]> groupErrSlow = new HashMap<>();
        private final Map<String, MongoSpanSlice> groupSample = new HashMap<>();
        private final Map<String, String> groupCollection = new HashMap<>();
        private final Map<String, String> groupOperation = new HashMap<>();
        private final Map<String, String> groupRemote = new HashMap<>();

        /**
         * 计入一条文档库调用。
         *
         * @param slice 汇总行；空则忽略
         */
        private void add(MongoSpanSlice slice) {
            if (slice == null) {
                return;
            }
            long dur = Math.max(0L, slice.durationMs());
            durations.add(dur);
            if (slice.error()) {
                errorCount++;
            }
            if (slice.slow()) {
                slowCount++;
            }
            String collection = slice.collection();
            if (collection == null || collection.isBlank()) {
                collection = "(unknown)";
            } else {
                collection = collection.trim();
            }
            String operation = slice.operation();
            if (operation == null || operation.isBlank()) {
                operation = "(unknown)";
            } else {
                operation = operation.trim();
            }
            String remote = slice.remoteService();
            if (remote == null || remote.isBlank()) {
                remote = "(unknown)";
            }
            String key = collection + "\0" + operation + "\0" + remote;
            groupDurations.computeIfAbsent(key, ignored -> new ArrayList<>()).add(dur);
            long[] errSlow = groupErrSlow.computeIfAbsent(key, ignored -> new long[]{0L, 0L});
            if (slice.error()) {
                errSlow[0]++;
            }
            if (slice.slow()) {
                errSlow[1]++;
            }
            groupSample.putIfAbsent(key, slice);
            groupCollection.putIfAbsent(key, collection);
            groupOperation.putIfAbsent(key, operation);
            groupRemote.putIfAbsent(key, remote);
        }

        /**
         * @param window 观测窗
         * @param serviceName 服务筛选，可为空
         * @return 与数据库页文档库区块约定的响应
         */
        private Map<String, Object> toBody(QueryWindow window, String serviceName) {
            Map<String, Object> kpis = new LinkedHashMap<>();
            kpis.put("spanCount", durations.size());
            kpis.put("errorCount", errorCount);
            kpis.put("slowCount", slowCount);
            if (durations.isEmpty()) {
                kpis.put("avgMs", 0.0);
                kpis.put("p95Ms", 0L);
                kpis.put("maxMs", 0L);
            } else {
                List<Long> sorted = new ArrayList<>(durations);
                sorted.sort(Long::compareTo);
                long sum = 0L;
                for (Long duration : sorted) {
                    sum += duration;
                }
                kpis.put("avgMs", Math.round((sum / (double) sorted.size()) * 100.0) / 100.0);
                kpis.put("p95Ms", percentile(sorted, 0.95));
                kpis.put("maxMs", sorted.get(sorted.size() - 1));
            }

            List<Map<String, Object>> byCollection = new ArrayList<>();
            for (Map.Entry<String, List<Long>> entry : groupDurations.entrySet()) {
                String key = entry.getKey();
                List<Long> values = entry.getValue();
                if (values == null || values.isEmpty()) {
                    continue;
                }
                List<Long> sorted = new ArrayList<>(values);
                sorted.sort(Long::compareTo);
                long sum = 0L;
                for (Long duration : sorted) {
                    sum += duration;
                }
                long[] errSlow = groupErrSlow.getOrDefault(key, new long[]{0L, 0L});
                MongoSpanSlice sample = groupSample.get(key);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("collection", groupCollection.getOrDefault(key, ""));
                row.put("operation", groupOperation.getOrDefault(key, ""));
                row.put("remoteService", groupRemote.getOrDefault(key, ""));
                row.put("callCount", (long) sorted.size());
                row.put("errorCount", errSlow[0]);
                row.put("slowCount", errSlow[1]);
                row.put("avgMs", Math.round((sum / (double) sorted.size()) * 100.0) / 100.0);
                row.put("p95Ms", percentile(sorted, 0.95));
                row.put("maxMs", sorted.get(sorted.size() - 1));
                if (sample != null) {
                    row.put("sampleTraceId", sample.traceId());
                    row.put("sampleSpanId", sample.spanId());
                    row.put("sampleServiceName", sample.serviceName());
                }
                byCollection.add(row);
            }
            byCollection.sort((left, right) -> Long.compare(
                    ((Number) right.get("callCount")).longValue(),
                    ((Number) left.get("callCount")).longValue()));
            if (byCollection.size() > 50) {
                byCollection = new ArrayList<>(byCollection.subList(0, 50));
            }

            Map<String, Object> body = new LinkedHashMap<>();
            putWindowEcho(body, window);
            body.put("serviceName", serviceName);
            body.put("kpis", kpis);
            body.put("byCollection", byCollection);
            return body;
        }
    }

    /**
     * Redis 出站汇总（缓存页）：KPI、按 remote 聚合、最近 REDIS Span。
     *
     * @param lastHours   时间窗小时；{@code <=0} 不限
     * @param serviceName 可选业务服务名（执行 Redis 命令的服务）
     * @param recentLimit 最近 REDIS Span 条数
     * @return hours / kpis / byRemote / byCommand / recent
     */
    public Map<String, Object> getRedisSummary(int lastHours, String serviceName, int recentLimit) {
        return getRedisSummary(QueryWindow.ofHours(lastHours), serviceName, recentLimit);
    }

    /**
     * Redis 出站汇总（支持绝对时间窗）。
     *
     * @param window      观测窗
     * @param serviceName 可选服务
     * @param recentLimit 最近条数
     * @return hours / kpis / byRemote / byCommand / recent
     */
    public Map<String, Object> getRedisSummary(QueryWindow window, String serviceName, int recentLimit) {
        return getRedisSummary(window, serviceName, recentLimit, null);
    }

    /**
     * Redis 出站汇总，可按环境过滤。
     * <p>
     * 明细超过全量查询上限时不装入整表，只扫 Redis 并在结果里标明 {@code aggregated=true}。
     * </p>
     *
     * @param env 环境名；空白表示不限
     * @return hours / kpis / byRemote / byCommand / recent
     */
    public Map<String, Object> getRedisSummary(QueryWindow window, String serviceName, int recentLimit, String env) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        String svc = serviceName != null ? serviceName.trim() : "";
        String wanted = SpanEnv.normalize(env);
        int recentMax = Math.max(1, Math.min(recentLimit, 200));
        RedisRollup rollup = new RedisRollup(recentMax);
        boolean aggregated = isOverSnapshotBudget();
        if (aggregated) {
            spanStore.visitRedisSpans(w.fromInclusiveMs(), w.toExclusiveMs(), svc, wanted, rollup::add);
        } else {
            for (TraceSpan s : heavySnapshot()) {
                if (s == null || !isRedisComponent(s)) {
                    continue;
                }
                if (!SpanEnv.matches(s, wanted)) {
                    continue;
                }
                if (!w.contains(n(s.getStartTime()))) {
                    continue;
                }
                if (!svc.isEmpty() && (s.getServiceName() == null || !svc.equals(s.getServiceName()))) {
                    continue;
                }
                rollup.add(sliceOfRedis(s));
            }
        }
        Map<String, Object> body = rollup.toBody(w, svc);
        if (aggregated) {
            body.put("aggregated", true);
        }
        return body;
    }

    /**
     * 把一条 Redis Span 收成汇总行。
     *
     * @param span Redis Span
     * @return 汇总用的一行
     */
    private static RedisSpanSlice sliceOfRedis(TraceSpan span) {
        long dur = n(span.getDurationMs());
        if (dur <= 0 && span.getEndTime() != null) {
            dur = Math.max(0L, n(span.getEndTime()) - n(span.getStartTime()));
        }
        return new RedisSpanSlice(
                span.getTraceId(),
                span.getSpanId(),
                span.getServiceName(),
                span.getOperationName(),
                span.getRemoteService(),
                n(span.getStartTime()),
                Math.max(0L, dur),
                isError(span),
                isRedisSlow(span),
                span.getSuccess(),
                span.getStatusCode(),
                span.getErrorCode(),
                tagValue(span, "redis.command"),
                tagValue(span, "redis.key"));
    }

    /**
     * 缓存页的累加器。样例只留有限条，命令最多 50 条。
     */
    private static final class RedisRollup {
        private final int recentMax;
        private final List<Long> durations = new ArrayList<>();
        private long errorCount;
        private long slowCount;
        private final Map<String, long[]> byRemoteAgg = new HashMap<>();
        private final Map<String, Long> byRemoteMax = new HashMap<>();
        private final Map<String, List<Long>> cmdDurations = new HashMap<>();
        private final Map<String, long[]> cmdErrSlow = new HashMap<>();
        private final Map<String, RedisSpanSlice> cmdSample = new HashMap<>();
        private final PriorityQueue<RedisSpanSlice> recent = new PriorityQueue<>(
                java.util.Comparator.comparingLong(RedisSpanSlice::startTime));

        private RedisRollup(int recentMax) {
            this.recentMax = recentMax;
        }

        /**
         * 计入一条 Redis 调用。
         *
         * @param slice 汇总行；空则忽略
         */
        private void add(RedisSpanSlice slice) {
            if (slice == null) {
                return;
            }
            long dur = Math.max(0L, slice.durationMs());
            durations.add(dur);
            if (slice.error()) {
                errorCount++;
            }
            if (slice.slow()) {
                slowCount++;
            }
            String remote = slice.remoteService();
            if (remote == null || remote.isBlank()) {
                remote = "(unknown)";
            }
            long[] counts = byRemoteAgg.computeIfAbsent(remote, key -> new long[]{0L, 0L, 0L, 0L});
            counts[0]++;
            if (slice.error()) {
                counts[1]++;
            }
            if (slice.slow()) {
                counts[2]++;
            }
            counts[3] += dur;
            byRemoteMax.merge(remote, dur, Math::max);

            String command = resolveRedisCommand(slice.commandTag(), slice.operationName());
            cmdDurations.computeIfAbsent(command, key -> new ArrayList<>()).add(dur);
            long[] errSlow = cmdErrSlow.computeIfAbsent(command, key -> new long[]{0L, 0L});
            if (slice.error()) {
                errSlow[0]++;
            }
            if (slice.slow()) {
                errSlow[1]++;
            }
            cmdSample.putIfAbsent(command, slice);
            recent.add(slice);
            while (recent.size() > recentMax) {
                recent.poll();
            }
        }

        /**
         * @param window      观测窗
         * @param serviceName 服务筛选，可为空
         * @return 与缓存页约定的响应
         */
        private Map<String, Object> toBody(QueryWindow window, String serviceName) {
            Map<String, Object> kpis = new LinkedHashMap<>();
            kpis.put("spanCount", durations.size());
            kpis.put("errorCount", errorCount);
            kpis.put("slowCount", slowCount);
            if (durations.isEmpty()) {
                kpis.put("avgMs", 0.0);
                kpis.put("p95Ms", 0L);
                kpis.put("maxMs", 0L);
            } else {
                List<Long> sorted = new ArrayList<>(durations);
                sorted.sort(Long::compareTo);
                long sum = 0L;
                for (Long duration : sorted) {
                    sum += duration;
                }
                kpis.put("avgMs", Math.round((sum / (double) sorted.size()) * 100.0) / 100.0);
                kpis.put("p95Ms", percentile(sorted, 0.95));
                kpis.put("maxMs", sorted.get(sorted.size() - 1));
            }

            List<Map<String, Object>> byRemote = new ArrayList<>();
            for (Map.Entry<String, long[]> entry : byRemoteAgg.entrySet()) {
                long count = entry.getValue()[0];
                if (count <= 0) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("remoteService", entry.getKey());
                row.put("callCount", count);
                row.put("errorCount", entry.getValue()[1]);
                row.put("slowCount", entry.getValue()[2]);
                row.put("avgMs", Math.round((entry.getValue()[3] / (double) count) * 100.0) / 100.0);
                row.put("maxMs", byRemoteMax.getOrDefault(entry.getKey(), 0L));
                byRemote.add(row);
            }
            byRemote.sort((left, right) -> Long.compare(
                    ((Number) right.get("callCount")).longValue(),
                    ((Number) left.get("callCount")).longValue()));

            List<Map<String, Object>> byCommand = new ArrayList<>();
            for (Map.Entry<String, List<Long>> entry : cmdDurations.entrySet()) {
                String command = entry.getKey();
                List<Long> values = entry.getValue();
                if (values == null || values.isEmpty()) {
                    continue;
                }
                List<Long> sorted = new ArrayList<>(values);
                sorted.sort(Long::compareTo);
                long sum = 0L;
                for (Long duration : sorted) {
                    sum += duration;
                }
                long[] errSlow = cmdErrSlow.getOrDefault(command, new long[]{0L, 0L});
                RedisSpanSlice sample = cmdSample.get(command);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("command", command);
                row.put("callCount", (long) sorted.size());
                row.put("errorCount", errSlow[0]);
                row.put("slowCount", errSlow[1]);
                row.put("avgMs", Math.round((sum / (double) sorted.size()) * 100.0) / 100.0);
                row.put("p95Ms", percentile(sorted, 0.95));
                row.put("maxMs", sorted.get(sorted.size() - 1));
                if (sample != null) {
                    row.put("sampleKey", sample.redisKey());
                    row.put("sampleTraceId", sample.traceId());
                    row.put("sampleSpanId", sample.spanId());
                    row.put("sampleServiceName", sample.serviceName());
                    row.put("sampleRemoteService", sample.remoteService());
                }
                byCommand.add(row);
            }
            byCommand.sort((left, right) -> Long.compare(
                    ((Number) right.get("callCount")).longValue(),
                    ((Number) left.get("callCount")).longValue()));
            if (byCommand.size() > 50) {
                byCommand = new ArrayList<>(byCommand.subList(0, 50));
            }

            List<RedisSpanSlice> newest = new ArrayList<>(recent);
            newest.sort((left, right) -> Long.compare(right.startTime(), left.startTime()));
            List<Map<String, Object>> recentRows = new ArrayList<>();
            for (RedisSpanSlice slice : newest) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("traceId", slice.traceId());
                row.put("spanId", slice.spanId());
                row.put("serviceName", slice.serviceName());
                row.put("operationName", slice.operationName());
                row.put("remoteService", slice.remoteService());
                row.put("startTime", slice.startTime());
                row.put("durationMs", Math.max(0L, slice.durationMs()));
                row.put("statusCode", slice.statusCode());
                row.put("errorCode", slice.errorCode());
                row.put("success", slice.success());
                row.put("slow", slice.slow());
                row.put("command", resolveRedisCommand(slice.commandTag(), slice.operationName()));
                row.put("key", slice.redisKey());
                recentRows.add(row);
            }

            Map<String, Object> body = new LinkedHashMap<>();
            putWindowEcho(body, window);
            body.put("serviceName", serviceName);
            body.put("kpis", kpis);
            body.put("byRemote", byRemote);
            body.put("byCommand", byCommand);
            body.put("recent", recentRows);
            return body;
        }
    }

    /**
     * 消息追踪汇总（消息页）：KPI、按目的地、按操作、最近 Rabbit 与 Kafka Span。
     *
     * @param lastHours   时间窗小时；{@code <=0} 不限
     * @param serviceName 可选业务服务名
     * @param recentLimit 最近消息 Span 条数
     * @return hours / kpis / byDestination / byOperation / recent
     */
    public Map<String, Object> getMessagingSummary(int lastHours, String serviceName, int recentLimit) {
        return getMessagingSummary(QueryWindow.ofHours(lastHours), serviceName, recentLimit);
    }

    /**
     * 消息追踪汇总（支持绝对时间窗）。
     *
     * @param window      观测窗
     * @param serviceName 可选服务
     * @param recentLimit 最近条数
     * @return hours / kpis / byDestination / byOperation / recent
     */
    public Map<String, Object> getMessagingSummary(QueryWindow window, String serviceName, int recentLimit) {
        return getMessagingSummary(window, serviceName, recentLimit, null);
    }

    /**
     * 消息追踪汇总，可按环境过滤。
     * <p>
     * 明细超过全量查询上限时不装入整表，只扫 Rabbit 与 Kafka，并在结果里标明 {@code aggregated=true}。
     * </p>
     *
     * @param env 环境名；空白表示不限
     * @return hours / kpis / byDestination / byOperation / recent
     */
    public Map<String, Object> getMessagingSummary(QueryWindow window, String serviceName, int recentLimit, String env) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        String svc = serviceName != null ? serviceName.trim() : "";
        String wanted = SpanEnv.normalize(env);
        int recentMax = Math.max(1, Math.min(recentLimit, 200));
        MessagingRollup rollup = new MessagingRollup(recentMax);
        boolean aggregated = isOverSnapshotBudget();
        if (aggregated) {
            spanStore.visitMessagingSpans(w.fromInclusiveMs(), w.toExclusiveMs(), svc, wanted, rollup::add);
        } else {
            for (TraceSpan s : heavySnapshot()) {
                if (messagingSystem(s).isEmpty()) {
                    continue;
                }
                if (!SpanEnv.matches(s, wanted)) {
                    continue;
                }
                if (!w.contains(n(s.getStartTime()))) {
                    continue;
                }
                if (!svc.isEmpty() && (s.getServiceName() == null || !svc.equals(s.getServiceName()))) {
                    continue;
                }
                rollup.add(sliceOfMessaging(s));
            }
        }
        Map<String, Object> body = rollup.toBody(w, svc);
        if (aggregated) {
            body.put("aggregated", true);
        }
        return body;
    }

    /**
     * 把一条消息 Span 收成汇总行。
     *
     * @param span 消息 Span
     * @return 汇总用的一行
     */
    private static MessagingSpanSlice sliceOfMessaging(TraceSpan span) {
        long dur = n(span.getDurationMs());
        if (dur <= 0 && span.getEndTime() != null) {
            dur = Math.max(0L, n(span.getEndTime()) - n(span.getStartTime()));
        }
        return new MessagingSpanSlice(
                span.getTraceId(),
                span.getSpanId(),
                span.getServiceName(),
                span.getOperationName(),
                span.getRemoteService(),
                span.getComponent(),
                n(span.getStartTime()),
                Math.max(0L, dur),
                isError(span),
                isMessagingSlow(span),
                span.getSuccess(),
                span.getStatusCode(),
                span.getErrorCode(),
                tagValue(span, "messaging.operation"),
                tagValue(span, "messaging.destination"),
                tagValue(span, "messaging.rabbitmq.routing_key"));
    }

    /**
     * 消息页的累加器。样例只留有限条。Rabbit 与 Kafka 仍按来源分开。
     */
    private static final class MessagingRollup {
        private final int recentMax;
        private final List<Long> durations = new ArrayList<>();
        private long errorCount;
        private long slowCount;
        private final Map<String, long[]> byDestAgg = new HashMap<>();
        private final Map<String, Long> byDestMax = new HashMap<>();
        private final Map<String, List<Long>> opDurations = new HashMap<>();
        private final Map<String, long[]> opErrSlow = new HashMap<>();
        private final Map<String, MessagingSpanSlice> opSample = new HashMap<>();
        private final PriorityQueue<MessagingSpanSlice> recent = new PriorityQueue<>(
                java.util.Comparator.comparingLong(MessagingSpanSlice::startTime));

        private MessagingRollup(int recentMax) {
            this.recentMax = recentMax;
        }

        /**
         * 计入一条消息调用。不是 Rabbit 或 Kafka 时忽略。
         *
         * @param slice 汇总行；空则忽略
         */
        private void add(MessagingSpanSlice slice) {
            if (slice == null) {
                return;
            }
            String system = messagingSystemOf(slice.component());
            if (system.isEmpty()) {
                return;
            }
            long dur = Math.max(0L, slice.durationMs());
            durations.add(dur);
            if (slice.error()) {
                errorCount++;
            }
            if (slice.slow()) {
                slowCount++;
            }
            String destination = resolveMessagingDestination(slice.destinationTag(), slice.remoteService());
            String destKey = system + "\0" + destination;
            long[] counts = byDestAgg.computeIfAbsent(destKey, key -> new long[]{0L, 0L, 0L, 0L});
            counts[0]++;
            if (slice.error()) {
                counts[1]++;
            }
            if (slice.slow()) {
                counts[2]++;
            }
            counts[3] += dur;
            byDestMax.merge(destKey, dur, Math::max);

            String operation = resolveMessagingOperation(slice.operationTag(), slice.operationName());
            String opKey = system + "\0" + operation;
            opDurations.computeIfAbsent(opKey, key -> new ArrayList<>()).add(dur);
            long[] errSlow = opErrSlow.computeIfAbsent(opKey, key -> new long[]{0L, 0L});
            if (slice.error()) {
                errSlow[0]++;
            }
            if (slice.slow()) {
                errSlow[1]++;
            }
            opSample.putIfAbsent(opKey, slice);
            recent.add(slice);
            while (recent.size() > recentMax) {
                recent.poll();
            }
        }

        /**
         * @param window      观测窗
         * @param serviceName 服务筛选，可为空
         * @return 与消息页约定的响应
         */
        private Map<String, Object> toBody(QueryWindow window, String serviceName) {
            Map<String, Object> kpis = new LinkedHashMap<>();
            kpis.put("spanCount", durations.size());
            kpis.put("errorCount", errorCount);
            kpis.put("slowCount", slowCount);
            if (durations.isEmpty()) {
                kpis.put("avgMs", 0.0);
                kpis.put("p95Ms", 0L);
                kpis.put("maxMs", 0L);
            } else {
                List<Long> sorted = new ArrayList<>(durations);
                sorted.sort(Long::compareTo);
                long sum = 0L;
                for (Long duration : sorted) {
                    sum += duration;
                }
                kpis.put("avgMs", Math.round((sum / (double) sorted.size()) * 100.0) / 100.0);
                kpis.put("p95Ms", percentile(sorted, 0.95));
                kpis.put("maxMs", sorted.get(sorted.size() - 1));
            }

            List<Map<String, Object>> byDestination = new ArrayList<>();
            for (Map.Entry<String, long[]> entry : byDestAgg.entrySet()) {
                long count = entry.getValue()[0];
                if (count <= 0) {
                    continue;
                }
                String[] destParts = splitMessagingKey(entry.getKey());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("system", destParts[0]);
                row.put("destination", destParts[1]);
                row.put("callCount", count);
                row.put("errorCount", entry.getValue()[1]);
                row.put("slowCount", entry.getValue()[2]);
                row.put("avgMs", Math.round((entry.getValue()[3] / (double) count) * 100.0) / 100.0);
                row.put("maxMs", byDestMax.getOrDefault(entry.getKey(), 0L));
                byDestination.add(row);
            }
            byDestination.sort((left, right) -> Long.compare(
                    ((Number) right.get("callCount")).longValue(),
                    ((Number) left.get("callCount")).longValue()));

            List<Map<String, Object>> byOperation = new ArrayList<>();
            for (Map.Entry<String, List<Long>> entry : opDurations.entrySet()) {
                String[] opParts = splitMessagingKey(entry.getKey());
                List<Long> values = entry.getValue();
                if (values == null || values.isEmpty()) {
                    continue;
                }
                List<Long> sorted = new ArrayList<>(values);
                sorted.sort(Long::compareTo);
                long sum = 0L;
                for (Long duration : sorted) {
                    sum += duration;
                }
                long[] errSlow = opErrSlow.getOrDefault(entry.getKey(), new long[]{0L, 0L});
                MessagingSpanSlice sample = opSample.get(entry.getKey());
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("system", opParts[0]);
                row.put("operation", opParts[1]);
                row.put("callCount", (long) sorted.size());
                row.put("errorCount", errSlow[0]);
                row.put("slowCount", errSlow[1]);
                row.put("avgMs", Math.round((sum / (double) sorted.size()) * 100.0) / 100.0);
                row.put("p95Ms", percentile(sorted, 0.95));
                row.put("maxMs", sorted.get(sorted.size() - 1));
                if (sample != null) {
                    row.put("sampleDestination", resolveMessagingDestination(
                            sample.destinationTag(), sample.remoteService()));
                    row.put("sampleTraceId", sample.traceId());
                    row.put("sampleSpanId", sample.spanId());
                    row.put("sampleServiceName", sample.serviceName());
                }
                byOperation.add(row);
            }
            byOperation.sort((left, right) -> Long.compare(
                    ((Number) right.get("callCount")).longValue(),
                    ((Number) left.get("callCount")).longValue()));

            List<MessagingSpanSlice> newest = new ArrayList<>(recent);
            newest.sort((left, right) -> Long.compare(right.startTime(), left.startTime()));
            List<Map<String, Object>> recentRows = new ArrayList<>();
            for (MessagingSpanSlice slice : newest) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("traceId", slice.traceId());
                row.put("spanId", slice.spanId());
                row.put("serviceName", slice.serviceName());
                row.put("operationName", slice.operationName());
                row.put("remoteService", slice.remoteService());
                row.put("startTime", slice.startTime());
                row.put("durationMs", Math.max(0L, slice.durationMs()));
                row.put("statusCode", slice.statusCode());
                row.put("errorCode", slice.errorCode());
                row.put("success", slice.success());
                row.put("slow", slice.slow());
                row.put("system", messagingSystemOf(slice.component()));
                row.put("operation", resolveMessagingOperation(slice.operationTag(), slice.operationName()));
                row.put("destination", resolveMessagingDestination(slice.destinationTag(), slice.remoteService()));
                row.put("routingKey", slice.routingKey());
                recentRows.add(row);
            }

            Map<String, Object> body = new LinkedHashMap<>();
            putWindowEcho(body, window);
            body.put("serviceName", serviceName);
            body.put("kpis", kpis);
            body.put("byDestination", byDestination);
            body.put("byOperation", byOperation);
            body.put("recent", recentRows);
            return body;
        }
    }

    /**
     * @return 全量按服务计数
     */
    public List<Map<String, Object>> getSpanCountByService() {
        return getSpanCountByService(0);
    }

    /**
     * @param lastHours 时间窗口；{@code <=0} 不限
     * @return 按服务 Span 数
     */
    public List<Map<String, Object>> getSpanCountByService(int lastHours) {
        return getSpanCountByService(QueryWindow.ofHours(lastHours));
    }

    /**
     * 按观测窗统计各服务 Span 数。
     *
     * @param window 观测窗
     * @return 按服务 Span 数
     */
    public List<Map<String, Object>> getSpanCountByService(QueryWindow window) {
        return getSpanCountByService(window, null);
    }

    /**
     * 按观测窗和环境统计各服务 Span 数。
     *
     * @param env 环境名；空白表示不限
     * @return 按服务 Span 数
     */
    public List<Map<String, Object>> getSpanCountByService(QueryWindow window, String env) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(0);
        long sinceTime = w.fromInclusiveMs();
        String wanted = SpanEnv.normalize(env);
        if (isOverSnapshotBudget()) {
            return spanStore.aggregateSnapshot(sinceTime, 0L, null, wanted).stream()
                    .sorted((a, b) -> Long.compare(b.spanCount(), a.spanCount()))
                    .map(a -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("service_name", a.serviceName());
                        row.put("span_count", a.spanCount());
                        return row;
                    })
                    .collect(Collectors.toList());
        }
        Map<String, Long> counts = new HashMap<>();
        for (TraceSpan s : spanStore.snapshot()) {
            if (!SpanEnv.matches(s, wanted)) {
                continue;
            }
            if (!w.contains(n(s.getStartTime()))) {
                continue;
            }
            String name = s.getServiceName();
            if (name == null || name.isBlank()) {
                continue;
            }
            counts.merge(name, 1L, Long::sum);
        }
        return counts.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                .map(e -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("service_name", e.getKey());
                    row.put("span_count", e.getValue());
                    return row;
                })
                .collect(Collectors.toList());
    }

    /**
     * @param lastHours 时间窗口（小时）；{@code <=0} 不限
     * @return 有错误的服务分析
     */
    public List<Map<String, Object>> findHighErrorServices(int lastHours) {
        return findHighErrorServices(QueryWindow.ofHours(lastHours));
    }

    /**
     * 按观测窗找高错误服务。
     *
     * @param window 观测窗
     * @return 有错误的服务分析
     */
    public List<Map<String, Object>> findHighErrorServices(QueryWindow window) {
        return findHighErrorServices(window, null);
    }

    /**
     * 按观测窗和环境找高错误服务。
     *
     * @param env 环境名；空白表示不限
     * @return 有错误的服务分析
     */
    public List<Map<String, Object>> findHighErrorServices(QueryWindow window, String env) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        return findHighErrorServicesBetween(w.fromInclusiveMs(), w.toExclusiveMs(), env);
    }

    /**
     * 与 {@link #findHighErrorServices(int)} 同一趟快照聚合，供告警按分钟窗口复用。
     *
     * @param sinceEpochMs 含该时刻及之后的 Span；{@code <=0} 不限
     * @return 窗口内 {@code error_calls > 0} 的服务（含 total_calls / error_rate）
     */
    public List<Map<String, Object>> findHighErrorServicesSince(long sinceEpochMs) {
        return findHighErrorServicesBetween(sinceEpochMs, 0L);
    }

    /**
     * 半开区间内高错误服务。
     *
     * @param fromInclusiveMs 起始（含）
     * @param toExclusiveMs   结束（不含）
     * @return 有错误的服务行
     */
    public List<Map<String, Object>> findHighErrorServicesBetween(long fromInclusiveMs, long toExclusiveMs) {
        return findHighErrorServicesBetween(fromInclusiveMs, toExclusiveMs, null);
    }

    /**
     * 半开区间内高错误服务，可按环境过滤。
     *
     * @param env 环境名；空白表示不限
     * @return 有错误的服务行
     */
    public List<Map<String, Object>> findHighErrorServicesBetween(long fromInclusiveMs, long toExclusiveMs, String env) {
        String wanted = SpanEnv.normalize(env);
        if (isOverSnapshotBudget()) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (ServiceAggregate a : spanStore.aggregateSnapshot(fromInclusiveMs, toExclusiveMs, null, wanted)) {
                if (a.errorCount() <= 0L || a.spanCount() <= 0L) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("service_name", a.serviceName());
                row.put("total_calls", a.spanCount());
                row.put("error_calls", a.errorCount());
                row.put("error_rate", Math.round((a.errorCount() * 10000.0 / a.spanCount())) / 100.0);
                out.add(row);
            }
            out.sort((x, y) -> Double.compare(
                    ((Number) y.get("error_rate")).doubleValue(),
                    ((Number) x.get("error_rate")).doubleValue()));
            return preferErrorRollup(out, fromInclusiveMs, toExclusiveMs, wanted);
        }
        Map<String, long[]> agg = new HashMap<>();
        for (TraceSpan s : spanStore.snapshot()) {
            if (!SpanEnv.matches(s, wanted)) {
                continue;
            }
            long t = n(s.getStartTime());
            if (fromInclusiveMs > 0L && t < fromInclusiveMs) {
                continue;
            }
            if (toExclusiveMs > 0L && t >= toExclusiveMs) {
                continue;
            }
            String name = s.getServiceName();
            if (name == null || name.isBlank()) {
                continue;
            }
            long[] a = agg.computeIfAbsent(name, x -> new long[]{0L, 0L});
            a[0]++;
            if (isError(s)) {
                a[1]++;
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : agg.entrySet()) {
            long total = e.getValue()[0];
            long err = e.getValue()[1];
            if (err <= 0) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("service_name", e.getKey());
            row.put("total_calls", total);
            row.put("error_calls", err);
            row.put("error_rate", Math.round((err * 10000.0 / total)) / 100.0);
            out.add(row);
        }
        out.sort((a, b) -> Double.compare(
                ((Number) b.get("error_rate")).doubleValue(),
                ((Number) a.get("error_rate")).doubleValue()));
        return preferErrorRollup(out, fromInclusiveMs, toExclusiveMs, wanted);
    }

    /**
     * 明细超过查询上限，或这段时间已经没有明细时，改用分钟汇总。
     * 汇总还是空的则仍返回明细结果，避免仪表盘突然空白。
     */
    private List<Map<String, Object>> preferLatencyRollup(List<Map<String, Object>> spanRows,
                                                           long fromInclusiveMs,
                                                           long toExclusiveMs,
                                                           int limit,
                                                           String env) {
        if (minuteRollup == null || !minuteRollup.isEnabled()) {
            return spanRows;
        }
        List<Map<String, Object>> rolled = minuteRollup.latencyRows(fromInclusiveMs, toExclusiveMs, env);
        boolean prefer = isOverSnapshotBudget() || !windowHasDetail(fromInclusiveMs, toExclusiveMs, env);
        if (!prefer || rolled.isEmpty()) {
            return spanRows;
        }
        int max = Math.max(1, limit);
        if (rolled.size() > max) {
            return new ArrayList<>(rolled.subList(0, max));
        }
        return rolled;
    }

    /**
     * 与延迟摘要同一条件：明细不够看时，错误率也改用分钟汇总。
     */
    private List<Map<String, Object>> preferErrorRollup(List<Map<String, Object>> spanRows,
                                                         long fromInclusiveMs,
                                                         long toExclusiveMs,
                                                         String env) {
        if (minuteRollup == null || !minuteRollup.isEnabled()) {
            return spanRows;
        }
        List<Map<String, Object>> rolled = minuteRollup.latencyRows(fromInclusiveMs, toExclusiveMs, env);
        boolean prefer = isOverSnapshotBudget() || !windowHasDetail(fromInclusiveMs, toExclusiveMs, env);
        if (!prefer || rolled.isEmpty()) {
            return spanRows;
        }
        List<Map<String, Object>> errors = new ArrayList<>();
        for (Map<String, Object> row : rolled) {
            long errorCount = row.get("error_count") instanceof Number number ? number.longValue() : 0L;
            if (errorCount <= 0L) {
                continue;
            }
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("service_name", row.get("service_name"));
            error.put("total_calls", row.get("span_count"));
            error.put("error_calls", errorCount);
            error.put("error_rate", row.get("error_rate"));
            error.put("rollup", true);
            errors.add(error);
        }
        errors.sort((a, b) -> Double.compare(
                ((Number) b.get("error_rate")).doubleValue(),
                ((Number) a.get("error_rate")).doubleValue()));
        return errors;
    }

    /**
     * 这个时间窗里是否还有明细。没有时才用分钟汇总补上。
     */
    private boolean windowHasDetail(long fromInclusiveMs, long toExclusiveMs, String env) {
        String wanted = SpanEnv.normalize(env);
        for (ServiceAggregate aggregate : spanStore.aggregateSnapshot(fromInclusiveMs, toExclusiveMs, null, wanted)) {
            if (aggregate != null && aggregate.spanCount() > 0L) {
                return true;
            }
        }
        return false;
    }

    /**
     * 错误分析导出行：服务级错误率，并附带该服务主要 HTTP 状态与主要异常类。
     *
     * @param lastHours 时间窗口小时；{@code <=0} 不限
     * @return 仅含有错误的服务行（按错误率降序）
     */
    public List<Map<String, Object>> findErrorAnalysisExportRows(int lastHours) {
        long sinceTime = sinceEpochMillis(lastHours);
        Map<String, long[]> agg = new HashMap<>();
        Map<String, Map<String, Long>> statusByService = new HashMap<>();
        Map<String, Map<String, Long>> exceptionByService = new HashMap<>();

        // 总量走服务聚合；分类仅扫错误 Span
        for (ServiceAggregate a : spanStore.aggregateSnapshot(sinceTime, 0L, null)) {
            if (a == null || a.serviceName() == null || a.serviceName().isBlank()) {
                continue;
            }
            agg.put(a.serviceName(), new long[]{a.spanCount(), a.errorCount()});
        }
        for (TraceSpan s : spanStore.snapshotErrors(sinceTime, 0L)) {
            if (s == null || n(s.getStartTime()) < sinceTime) {
                continue;
            }
            String name = s.getServiceName();
            if (name == null || name.isBlank() || !isError(s)) {
                continue;
            }
            ErrorSpanClassifier.Classification c = ErrorSpanClassifier.classify(s);
            if ("status".equals(c.kind())) {
                statusByService
                        .computeIfAbsent(name, x -> new HashMap<>())
                        .merge(c.label(), 1L, Long::sum);
            } else if ("exception".equals(c.kind())) {
                exceptionByService
                        .computeIfAbsent(name, x -> new HashMap<>())
                        .merge(c.label(), 1L, Long::sum);
            }
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, long[]> e : agg.entrySet()) {
            long total = e.getValue()[0];
            long err = e.getValue()[1];
            if (err <= 0) {
                continue;
            }
            String service = e.getKey();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("service_name", service);
            row.put("total_calls", total);
            row.put("error_calls", err);
            row.put("error_rate", Math.round((err * 10000.0 / total)) / 100.0);
            row.put("primary_error_type", topLabel(statusByService.get(service)));
            row.put("primary_exception", topLabel(exceptionByService.get(service)));
            out.add(row);
        }
        out.sort((a, b) -> Double.compare(
                ((Number) b.get("error_rate")).doubleValue(),
                ((Number) a.get("error_rate")).doubleValue()));
        return out;
    }

    /**
     * @param counts 标签计数；可为 null
     * @return 出现次数最多的标签；并列时取字典序较小者；无数据时为空串
     */
    private static String topLabel(Map<String, Long> counts) {
        if (counts == null || counts.isEmpty()) {
            return "";
        }
        String best = "";
        long bestCount = -1L;
        for (Map.Entry<String, Long> e : counts.entrySet()) {
            long c = e.getValue() == null ? 0L : e.getValue();
            String label = e.getKey() == null ? "" : e.getKey();
            if (c > bestCount || (c == bestCount && label.compareTo(best) < 0)) {
                bestCount = c;
                best = label;
            }
        }
        return best;
    }

    /**
     * 错误分析增强：在服务级之外，按 HTTP 状态码与异常类聚合。
     *
     * @param lastHours 时间窗口小时；{@code <=0} 不限
     * @return 含 by_service / by_status_code / by_exception 的结构
     */
    public Map<String, Object> findErrorBreakdown(int lastHours) {
        return findErrorBreakdown(QueryWindow.ofHours(lastHours));
    }

    /**
     * 错误分析增强（支持绝对时间窗）。
     *
     * @param window 观测窗
     * @return 含 by_service / by_status_code / by_exception 的结构
     */
    public Map<String, Object> findErrorBreakdown(QueryWindow window) {
        return findErrorBreakdown(window, null);
    }

    /**
     * 错误分析增强，可按环境过滤。
     *
     * @param env 环境名；空白表示不限
     * @return 含 by_service / by_status_code / by_exception 的结构
     */
    public Map<String, Object> findErrorBreakdown(QueryWindow window, String env) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        String wanted = SpanEnv.normalize(env);
        List<Map<String, Object>> byService = findHighErrorServices(w, wanted);

        Map<String, Map<String, Object>> statusBuckets = new HashMap<>();
        Map<String, Map<String, Object>> exceptionBuckets = new HashMap<>();
        Map<String, Map<String, Object>> otherBuckets = new HashMap<>();
        long totalErrorSpans = 0L;

        // 仅加载错误 Span，避免超预算时全表 payload 扫描
        for (TraceSpan s : spanStore.snapshotErrors(w.fromInclusiveMs(), w.toExclusiveMs(), wanted)) {
            if (s == null || !w.contains(n(s.getStartTime())) || !isError(s)) {
                continue;
            }
            totalErrorSpans++;
            ErrorSpanClassifier.Classification c = ErrorSpanClassifier.classify(s);
            Map<String, Map<String, Object>> target = switch (c.kind()) {
                case "status" -> statusBuckets;
                case "exception" -> exceptionBuckets;
                default -> otherBuckets;
            };
            accumulateErrorBucket(target, c, s);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        putWindowEcho(body, w);
        body.put("total_error_spans", totalErrorSpans);
        body.put("by_service", byService);
        body.put("by_status_code", sortBreakdownRows(statusBuckets));
        body.put("by_exception", sortBreakdownRows(exceptionBuckets));
        body.put("by_other", sortBreakdownRows(otherBuckets));
        return body;
    }

    /**
     * 累加一条错误 Span 到分类桶。
     *
     * @param buckets 桶表
     * @param c       分类
     * @param span    错误 Span
     */
    private static void accumulateErrorBucket(Map<String, Map<String, Object>> buckets,
                                              ErrorSpanClassifier.Classification c,
                                              TraceSpan span) {
        String mapKey = c.kind() + "|" + c.key();
        Map<String, Object> row = buckets.computeIfAbsent(mapKey, k -> {
            Map<String, Object> init = new LinkedHashMap<>();
            init.put("category", c.kind());
            init.put("key", c.key());
            init.put("label", c.label());
            init.put("count", 0L);
            init.put("services", new HashSet<String>());
            init.put("sample_message", "");
            init.put("sample_trace_id", "");
            init.put("sample_service", "");
            return init;
        });
        row.put("count", ((Number) row.get("count")).longValue() + 1L);
        @SuppressWarnings("unchecked")
        Set<String> services = (Set<String>) row.get("services");
        String service = span.getServiceName() != null ? span.getServiceName() : "";
        if (!service.isBlank()) {
            services.add(service);
        }
        if (((String) row.get("sample_trace_id")).isEmpty() && span.getTraceId() != null) {
            row.put("sample_trace_id", span.getTraceId());
            row.put("sample_service", service);
            String msg = span.getErrorMessage() != null ? span.getErrorMessage() : "";
            row.put("sample_message", msg.length() > 200 ? msg.substring(0, 200) + "..." : msg);
        }
    }

    /**
     * @param buckets 分类桶
     * @return 按 count 降序，并把 services 转为列表与数量
     */
    private static List<Map<String, Object>> sortBreakdownRows(Map<String, Map<String, Object>> buckets) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> raw : buckets.values()) {
            @SuppressWarnings("unchecked")
            Set<String> services = (Set<String>) raw.get("services");
            List<String> serviceList = services.stream().sorted().collect(Collectors.toList());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("category", raw.get("category"));
            row.put("key", raw.get("key"));
            row.put("label", raw.get("label"));
            row.put("count", raw.get("count"));
            row.put("service_count", serviceList.size());
            row.put("services", serviceList);
            row.put("sample_message", raw.get("sample_message"));
            row.put("sample_trace_id", raw.get("sample_trace_id"));
            row.put("sample_service", raw.get("sample_service"));
            rows.add(row);
        }
        rows.sort(Comparator.comparingLong((Map<String, Object> r) -> ((Number) r.get("count")).longValue()).reversed());
        return rows;
    }

    /**
     * @param lastHours 时间窗口
     * @param limit     返回上限
     * @return 延迟摘要
     */
    public List<Map<String, Object>> getServiceLatencySummaries(int lastHours, int limit) {
        return getServiceLatencySummaries(QueryWindow.ofHours(lastHours), limit);
    }

    /**
     * 按观测窗取服务延迟摘要。
     *
     * @param window 观测窗
     * @param limit  上限
     * @return 延迟摘要
     */
    public List<Map<String, Object>> getServiceLatencySummaries(QueryWindow window, int limit) {
        return getServiceLatencySummaries(window, limit, null);
    }

    /**
     * 按观测窗和环境取服务延迟摘要。
     *
     * @param env 环境名；空白表示不限
     * @return 延迟摘要
     */
    public List<Map<String, Object>> getServiceLatencySummaries(QueryWindow window, int limit, String env) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        return getServiceLatencySummariesBetween(w.fromInclusiveMs(), w.toExclusiveMs(), limit, env);
    }

    /**
     * 半开区间内服务延迟摘要。
     *
     * @param fromInclusiveMs 起始（含）
     * @param toExclusiveMs   结束（不含）
     * @param limit           上限
     * @return 延迟摘要
     */
    public List<Map<String, Object>> getServiceLatencySummariesBetween(
            long fromInclusiveMs, long toExclusiveMs, int limit) {
        return getServiceLatencySummariesBetween(fromInclusiveMs, toExclusiveMs, limit, null);
    }

    /**
     * 半开区间内服务延迟摘要，可按环境过滤。
     *
     * @param env 环境名；空白表示不限
     * @return 延迟摘要
     */
    public List<Map<String, Object>> getServiceLatencySummariesBetween(
            long fromInclusiveMs, long toExclusiveMs, int limit, String env) {
        String wanted = SpanEnv.normalize(env);
        if (isOverSnapshotBudget() || toExclusiveMs > 0L) {
            int max = Math.max(1, limit);
            List<Map<String, Object>> fromAgg = new ArrayList<>();
            for (ServiceAggregate a : spanStore.aggregateSnapshot(fromInclusiveMs, toExclusiveMs, null, wanted)) {
                if (a.spanCount() <= 0L) {
                    continue;
                }
                double errRate = Math.round((a.errorCount() * 10000.0 / a.spanCount())) / 100.0;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("service_name", a.serviceName());
                row.put("span_count", a.spanCount());
                row.put("error_count", a.errorCount());
                row.put("error_rate", errRate);
                row.put("avg_ms", a.avgDuration());
                row.put("p50_ms", a.p50Duration());
                row.put("p95_ms", a.p95Duration());
                row.put("max_ms", a.maxDuration());
                fromAgg.add(row);
            }
            fromAgg.sort((a, b) -> Long.compare(
                    ((Number) b.get("p95_ms")).longValue(),
                    ((Number) a.get("p95_ms")).longValue()));
            if (fromAgg.size() > max) {
                fromAgg = new ArrayList<>(fromAgg.subList(0, max));
            }
            return preferLatencyRollup(fromAgg, fromInclusiveMs, toExclusiveMs, max, wanted);
        }
        return preferLatencyRollup(
                getServiceLatencySummariesSince(fromInclusiveMs, limit, wanted),
                fromInclusiveMs, toExclusiveMs, Math.max(1, limit), wanted);
    }

    /**
     * 与 {@link #getServiceLatencySummaries(int, int)} 同一趟快照聚合，供告警按分钟窗口复用。
     *
     * @param sinceEpochMs 含该时刻及之后的 Span；{@code <=0} 不限
     * @param limit        最多返回服务数（按 p95 降序截断）
     * @return 含 {@code service_name} / {@code p95_ms} / {@code span_count} 等
     */
    public List<Map<String, Object>> getServiceLatencySummariesSince(long sinceEpochMs, int limit) {
        return getServiceLatencySummariesSince(sinceEpochMs, limit, null);
    }

    /**
     * 自某时刻起的服务延迟摘要，可按环境过滤。
     *
     * @param env 环境名；空白表示不限
     * @return 含 {@code service_name} / {@code p95_ms} / {@code span_count} 等
     */
    public List<Map<String, Object>> getServiceLatencySummariesSince(long sinceEpochMs, int limit, String env) {
        long sinceTime = sinceEpochMs;
        int max = Math.max(1, limit);
        String wanted = SpanEnv.normalize(env);

        if (isOverSnapshotBudget()) {
            List<Map<String, Object>> fromAgg = new ArrayList<>();
            for (ServiceAggregate a : spanStore.aggregateSnapshot(sinceTime, 0L, null, wanted)) {
                if (a.spanCount() <= 0L) {
                    continue;
                }
                double errRate = Math.round((a.errorCount() * 10000.0 / a.spanCount())) / 100.0;
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("service_name", a.serviceName());
                row.put("span_count", a.spanCount());
                row.put("error_count", a.errorCount());
                row.put("error_rate", errRate);
                row.put("avg_ms", a.avgDuration());
                row.put("p50_ms", a.p50Duration());
                row.put("p95_ms", a.p95Duration());
                row.put("max_ms", a.maxDuration());
                fromAgg.add(row);
            }
            fromAgg.sort((a, b) -> Long.compare(
                    ((Number) b.get("p95_ms")).longValue(),
                    ((Number) a.get("p95_ms")).longValue()));
            if (fromAgg.size() > max) {
                return new ArrayList<>(fromAgg.subList(0, max));
            }
            return fromAgg;
        }

        record Acc(List<Long> durations, long errorCount) {}
        Map<String, Acc> byService = new HashMap<>();

        for (TraceSpan s : spanStore.snapshot()) {
            if (s == null || n(s.getStartTime()) < sinceTime || !SpanEnv.matches(s, wanted)) {
                continue;
            }
            String name = s.getServiceName();
            if (name == null || name.isBlank()) {
                continue;
            }
            Acc acc = byService.computeIfAbsent(name, x -> new Acc(new ArrayList<>(), 0L));
            long dur = n(s.getDurationMs());
            if (dur <= 0 && s.getEndTime() != null) {
                dur = Math.max(0L, n(s.getEndTime()) - n(s.getStartTime()));
            }
            acc.durations().add(Math.max(0L, dur));
            if (isError(s)) {
                byService.put(name, new Acc(acc.durations(), acc.errorCount() + 1));
            }
        }

        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Acc> e : byService.entrySet()) {
            Acc acc = e.getValue();
            List<Long> durs = acc.durations();
            if (durs.isEmpty()) {
                continue;
            }
            durs.sort(Long::compareTo);
            int n = durs.size();
            long sum = 0L;
            for (Long d : durs) {
                sum += d;
            }
            long p50 = percentile(durs, 0.50);
            long p95 = percentile(durs, 0.95);
            long maxMs = durs.get(n - 1);
            double avg = sum / (double) n;
            double errRate = Math.round((acc.errorCount() * 10000.0 / n)) / 100.0;

            Map<String, Object> row = new LinkedHashMap<>();
            row.put("service_name", e.getKey());
            row.put("span_count", n);
            row.put("error_count", acc.errorCount());
            row.put("error_rate", errRate);
            row.put("avg_ms", Math.round(avg * 100.0) / 100.0);
            row.put("p50_ms", p50);
            row.put("p95_ms", p95);
            row.put("max_ms", maxMs);
            out.add(row);
        }
        out.sort((a, b) -> Long.compare(
                ((Number) b.get("p95_ms")).longValue(),
                ((Number) a.get("p95_ms")).longValue()));
        if (out.size() > max) {
            return new ArrayList<>(out.subList(0, max));
        }
        return out;
    }

    /**
     * 半开区间 {@code [fromInclusiveMs, toExclusiveMs)} 内的时段聚合（一趟快照）。
     * <p>
     * {@code fromInclusiveMs <= 0} 表示不设下界；{@code toExclusiveMs <= 0} 表示不设上界。
     * </p>
     *
     * @param fromInclusiveMs 起始（含）
     * @param toExclusiveMs   结束（不含）
     * @param topN            Top 列表长度
     * @return spanCount / errorSpanCount / errorServices / slowServices / hotEdges / sampleErrorTraceIds / sampleSlowTraceIds
     */
    public Map<String, Object> summarizeWindow(long fromInclusiveMs, long toExclusiveMs, int topN) {
        int max = Math.max(1, Math.min(topN, 20));
        if (isOverSnapshotBudget()) {
            return summarizeWindowAggregated(fromInclusiveMs, toExclusiveMs, max);
        }
        long spanCount = 0L;
        long errorSpanCount = 0L;

        Map<String, long[]> errorByService = new HashMap<>();
        Map<String, List<Long>> durationsByService = new HashMap<>();
        Map<String, long[]> edgeAgg = new HashMap<>();
        List<String> sampleErrorTraceIds = new ArrayList<>();
        // traceId -> max duration among spans in window（取慢样本）
        Map<String, Long> slowTraceMax = new HashMap<>();

        for (TraceSpan s : spanStore.snapshot()) {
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
            spanCount++;
            boolean err = isError(s);
            if (err) {
                errorSpanCount++;
            }
            String name = s.getServiceName();
            if (name != null && !name.isBlank()) {
                long[] ea = errorByService.computeIfAbsent(name, x -> new long[]{0L, 0L});
                ea[0]++;
                if (err) {
                    ea[1]++;
                }
                long dur = n(s.getDurationMs());
                if (dur <= 0 && s.getEndTime() != null) {
                    dur = Math.max(0L, n(s.getEndTime()) - t);
                }
                durationsByService.computeIfAbsent(name, x -> new ArrayList<>()).add(Math.max(0L, dur));
            }
            // 仪表盘热边：不含库、缓存、消息目的地和文档库实例
            if (!isHotEdgeExcludedRemote(s)) {
                String remote = s.getRemoteService();
                if (remote != null && !remote.isBlank()) {
                    String src = name != null ? name : "";
                    String key = src + "\0" + remote;
                    long[] a = edgeAgg.computeIfAbsent(key, x -> new long[]{0L, 0L});
                    a[0]++;
                    a[1] += n(s.getDurationMs());
                }
            }
            String tid = s.getTraceId();
            if (tid != null && !tid.isBlank()) {
                long dur = n(s.getDurationMs());
                slowTraceMax.merge(tid, dur, Math::max);
                if (err && sampleErrorTraceIds.size() < max && !sampleErrorTraceIds.contains(tid)) {
                    sampleErrorTraceIds.add(tid);
                }
            }
        }

        List<Map<String, Object>> errorServices = new ArrayList<>();
        for (Map.Entry<String, long[]> e : errorByService.entrySet()) {
            long total = e.getValue()[0];
            long err = e.getValue()[1];
            if (err <= 0) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("serviceName", e.getKey());
            row.put("totalSpans", total);
            row.put("errorSpans", err);
            row.put("errorRate", Math.round((err * 10000.0 / total)) / 100.0);
            errorServices.add(row);
        }
        errorServices.sort((a, b) -> Long.compare(
                ((Number) b.get("errorSpans")).longValue(),
                ((Number) a.get("errorSpans")).longValue()));
        if (errorServices.size() > max) {
            errorServices = new ArrayList<>(errorServices.subList(0, max));
        }

        List<Map<String, Object>> slowServices = new ArrayList<>();
        for (Map.Entry<String, List<Long>> e : durationsByService.entrySet()) {
            List<Long> durs = e.getValue();
            if (durs.isEmpty()) {
                continue;
            }
            durs.sort(Long::compareTo);
            long p95 = percentile(durs, 0.95);
            long sum = 0L;
            for (Long d : durs) {
                sum += d;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("serviceName", e.getKey());
            row.put("spanCount", durs.size());
            row.put("avgMs", Math.round((sum / (double) durs.size()) * 100.0) / 100.0);
            row.put("p95Ms", p95);
            slowServices.add(row);
        }
        slowServices.sort((a, b) -> Long.compare(
                ((Number) b.get("p95Ms")).longValue(),
                ((Number) a.get("p95Ms")).longValue()));
        if (slowServices.size() > max) {
            slowServices = new ArrayList<>(slowServices.subList(0, max));
        }

        List<Map<String, Object>> hotEdges = new ArrayList<>();
        for (Map.Entry<String, long[]> e : edgeAgg.entrySet()) {
            long cnt = e.getValue()[0];
            if (cnt <= 0) {
                continue;
            }
            String[] parts = e.getKey().split("\0", 2);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sourceService", parts[0]);
            row.put("targetService", parts.length > 1 ? parts[1] : "");
            row.put("callCount", cnt);
            row.put("avgDurationMs", Math.round((e.getValue()[1] / (double) cnt) * 100.0) / 100.0);
            hotEdges.add(row);
        }
        hotEdges.sort((a, b) -> Long.compare(
                ((Number) b.get("callCount")).longValue(),
                ((Number) a.get("callCount")).longValue()));
        if (hotEdges.size() > max) {
            hotEdges = new ArrayList<>(hotEdges.subList(0, max));
        }

        List<Map.Entry<String, Long>> slowSorted = new ArrayList<>(slowTraceMax.entrySet());
        slowSorted.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        List<String> sampleSlowTraceIds = new ArrayList<>();
        for (Map.Entry<String, Long> e : slowSorted) {
            if (sampleSlowTraceIds.size() >= max) {
                break;
            }
            sampleSlowTraceIds.add(e.getKey());
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("spanCount", spanCount);
        body.put("errorSpanCount", errorSpanCount);
        body.put("errorServices", errorServices);
        body.put("slowServices", slowServices);
        body.put("hotEdges", hotEdges);
        body.put("sampleErrorTraceIds", sampleErrorTraceIds);
        body.put("sampleSlowTraceIds", sampleSlowTraceIds);
        return body;
    }

    /**
     * 超预算时的时段汇总：服务 KPI / 热边走存储聚合，样例 Trace 置空。
     *
     * @param fromInclusiveMs 起始（含）
     * @param toExclusiveMs   结束（不含）
     * @param max             Top N
     * @return 与 {@link #summarizeWindow} 同结构
     */
    private Map<String, Object> summarizeWindowAggregated(long fromInclusiveMs, long toExclusiveMs, int max) {
        long spanCount = 0L;
        long errorSpanCount = 0L;
        List<Map<String, Object>> errorServices = new ArrayList<>();
        List<Map<String, Object>> slowServices = new ArrayList<>();
        for (ServiceAggregate a : spanStore.aggregateSnapshot(fromInclusiveMs, toExclusiveMs, null)) {
            if (a == null) {
                continue;
            }
            spanCount += a.spanCount();
            errorSpanCount += a.errorCount();
            if (a.errorCount() > 0 && a.serviceName() != null && !a.serviceName().isBlank()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("serviceName", a.serviceName());
                row.put("totalSpans", a.spanCount());
                row.put("errorSpans", a.errorCount());
                row.put("errorRate", a.spanCount() <= 0
                        ? 0.0
                        : Math.round((a.errorCount() * 10000.0 / a.spanCount())) / 100.0);
                errorServices.add(row);
            }
            if (a.serviceName() != null && !a.serviceName().isBlank() && a.spanCount() > 0) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("serviceName", a.serviceName());
                row.put("spanCount", a.spanCount());
                row.put("avgMs", a.avgDuration());
                row.put("p95Ms", a.p95Duration());
                slowServices.add(row);
            }
        }
        errorServices.sort((a, b) -> Long.compare(
                ((Number) b.get("errorSpans")).longValue(),
                ((Number) a.get("errorSpans")).longValue()));
        if (errorServices.size() > max) {
            errorServices = new ArrayList<>(errorServices.subList(0, max));
        }
        slowServices.sort((a, b) -> Long.compare(
                ((Number) b.get("p95Ms")).longValue(),
                ((Number) a.get("p95Ms")).longValue()));
        if (slowServices.size() > max) {
            slowServices = new ArrayList<>(slowServices.subList(0, max));
        }

        List<Map<String, Object>> hotEdges = new ArrayList<>();
        for (DependencyEdgeAggregate edge : spanStore.aggregateDependencies(fromInclusiveMs, toExclusiveMs)) {
            if (edge == null || edge.callCount() <= 0) {
                continue;
            }
            if (isHotEdgeExcludedComponent(edge.component())) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sourceService", edge.sourceService() != null ? edge.sourceService() : "");
            row.put("targetService", edge.targetService() != null ? edge.targetService() : "");
            row.put("callCount", edge.callCount());
            row.put("avgDurationMs", Math.round((edge.durationSumMs() / (double) edge.callCount()) * 100.0) / 100.0);
            hotEdges.add(row);
        }
        hotEdges.sort((a, b) -> Long.compare(
                ((Number) b.get("callCount")).longValue(),
                ((Number) a.get("callCount")).longValue()));
        if (hotEdges.size() > max) {
            hotEdges = new ArrayList<>(hotEdges.subList(0, max));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("spanCount", spanCount);
        body.put("errorSpanCount", errorSpanCount);
        body.put("errorServices", errorServices);
        body.put("slowServices", slowServices);
        body.put("hotEdges", hotEdges);
        body.put("sampleErrorTraceIds", List.of());
        body.put("sampleSlowTraceIds", List.of());
        body.put("aggregated", true);
        return body;
    }

    /**
     * 变更归因用半开区间聚合：按服务请求量 / 错误率 / p95、错误类型、依赖边。
     * <p>
     * 明细超过全量查询上限时不装入整表，改按服务汇总错误率、耗时和依赖，并标明这是汇总。
     * {@code fromInclusiveMs <= 0} 不设下界；{@code toExclusiveMs <= 0} 不设上界。
     * </p>
     *
     * @param fromInclusiveMs 起始（含）
     * @param toExclusiveMs   结束（不含）
     * @return services / errorTypes / edges / spanCount / errorSpanCount
     */
    public Map<String, Object> summarizeChangeWindow(long fromInclusiveMs, long toExclusiveMs) {
        if (isOverSnapshotBudget()) {
            return summarizeChangeWindowAggregated(fromInclusiveMs, toExclusiveMs);
        }
        long spanCount = 0L;
        long errorSpanCount = 0L;
        Map<String, long[]> byService = new HashMap<>();
        Map<String, List<Long>> durationsByService = new HashMap<>();
        Map<String, Map<String, Object>> errorTypeBuckets = new HashMap<>();
        Map<String, long[]> edgeAgg = new HashMap<>();

        for (TraceSpan s : heavySnapshot()) {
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
            spanCount++;
            boolean err = isError(s);
            if (err) {
                errorSpanCount++;
            }
            String name = s.getServiceName();
            if (name != null && !name.isBlank()) {
                long[] ea = byService.computeIfAbsent(name, x -> new long[]{0L, 0L});
                ea[0]++;
                if (err) {
                    ea[1]++;
                }
                long dur = n(s.getDurationMs());
                if (dur <= 0 && s.getEndTime() != null) {
                    dur = Math.max(0L, n(s.getEndTime()) - t);
                }
                durationsByService.computeIfAbsent(name, x -> new ArrayList<>()).add(Math.max(0L, dur));
            }
            if (err) {
                ErrorSpanClassifier.Classification c = ErrorSpanClassifier.classify(s);
                String mapKey = c.kind() + "|" + c.key();
                Map<String, Object> row = errorTypeBuckets.computeIfAbsent(mapKey, k -> {
                    Map<String, Object> init = new LinkedHashMap<>();
                    init.put("category", c.kind());
                    init.put("key", c.key());
                    init.put("label", c.label());
                    init.put("count", 0L);
                    return init;
                });
                row.put("count", ((Number) row.get("count")).longValue() + 1L);
            }
            if (!isHotEdgeExcludedRemote(s)) {
                String remote = s.getRemoteService();
                if (remote != null && !remote.isBlank()) {
                    String src = name != null ? name : "";
                    String key = src + "\0" + remote;
                    long[] a = edgeAgg.computeIfAbsent(key, x -> new long[]{0L});
                    a[0]++;
                }
            }
        }

        List<Map<String, Object>> services = new ArrayList<>();
        for (Map.Entry<String, long[]> e : byService.entrySet()) {
            long total = e.getValue()[0];
            long err = e.getValue()[1];
            List<Long> durs = durationsByService.getOrDefault(e.getKey(), List.of());
            List<Long> sorted = new ArrayList<>(durs);
            sorted.sort(Long::compareTo);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("serviceName", e.getKey());
            row.put("requestCount", total);
            row.put("errorCount", err);
            row.put("errorRate", total > 0 ? Math.round((err * 10000.0 / total)) / 100.0 : 0.0);
            row.put("p95Ms", sorted.isEmpty() ? 0L : percentile(sorted, 0.95));
            services.add(row);
        }
        services.sort((a, b) -> Long.compare(
                ((Number) b.get("requestCount")).longValue(),
                ((Number) a.get("requestCount")).longValue()));

        List<Map<String, Object>> errorTypes = new ArrayList<>(errorTypeBuckets.values());
        errorTypes.sort((a, b) -> Long.compare(
                ((Number) b.get("count")).longValue(),
                ((Number) a.get("count")).longValue()));

        List<Map<String, Object>> edges = new ArrayList<>();
        for (Map.Entry<String, long[]> e : edgeAgg.entrySet()) {
            long cnt = e.getValue()[0];
            if (cnt <= 0) {
                continue;
            }
            String[] parts = e.getKey().split("\0", 2);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sourceService", parts[0]);
            row.put("targetService", parts.length > 1 ? parts[1] : "");
            row.put("callCount", cnt);
            edges.add(row);
        }
        edges.sort((a, b) -> Long.compare(
                ((Number) b.get("callCount")).longValue(),
                ((Number) a.get("callCount")).longValue()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("spanCount", spanCount);
        body.put("errorSpanCount", errorSpanCount);
        body.put("services", services);
        body.put("errorTypes", errorTypes);
        body.put("edges", edges);
        return body;
    }

    /**
     * 调用太多时的上线前后窗口：服务错误率和 p95、依赖边走存储汇总，错误类型只读错误调用。
     */
    private Map<String, Object> summarizeChangeWindowAggregated(long fromInclusiveMs, long toExclusiveMs) {
        long spanCount = 0L;
        long errorSpanCount = 0L;
        List<Map<String, Object>> services = new ArrayList<>();
        for (ServiceAggregate aggregate : spanStore.aggregateSnapshot(fromInclusiveMs, toExclusiveMs, null)) {
            if (aggregate == null) {
                continue;
            }
            spanCount += aggregate.spanCount();
            errorSpanCount += aggregate.errorCount();
            if (aggregate.serviceName() == null || aggregate.serviceName().isBlank() || aggregate.spanCount() <= 0L) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("serviceName", aggregate.serviceName());
            row.put("requestCount", aggregate.spanCount());
            row.put("errorCount", aggregate.errorCount());
            row.put("errorRate", Math.round((aggregate.errorCount() * 10000.0 / aggregate.spanCount())) / 100.0);
            row.put("p95Ms", aggregate.p95Duration());
            services.add(row);
        }
        services.sort((a, b) -> Long.compare(
                ((Number) b.get("requestCount")).longValue(),
                ((Number) a.get("requestCount")).longValue()));

        Map<String, Map<String, Object>> errorTypeBuckets = new HashMap<>();
        for (TraceSpan span : spanStore.snapshotErrors(fromInclusiveMs, toExclusiveMs)) {
            if (span == null || !isError(span)) {
                continue;
            }
            ErrorSpanClassifier.Classification classification = ErrorSpanClassifier.classify(span);
            String mapKey = classification.kind() + "|" + classification.key();
            Map<String, Object> row = errorTypeBuckets.computeIfAbsent(mapKey, key -> {
                Map<String, Object> init = new LinkedHashMap<>();
                init.put("category", classification.kind());
                init.put("key", classification.key());
                init.put("label", classification.label());
                init.put("count", 0L);
                return init;
            });
            row.put("count", ((Number) row.get("count")).longValue() + 1L);
        }
        List<Map<String, Object>> errorTypes = new ArrayList<>(errorTypeBuckets.values());
        errorTypes.sort((a, b) -> Long.compare(
                ((Number) b.get("count")).longValue(),
                ((Number) a.get("count")).longValue()));

        List<Map<String, Object>> edges = new ArrayList<>();
        for (DependencyEdgeAggregate edge : spanStore.aggregateDependencies(fromInclusiveMs, toExclusiveMs)) {
            if (edge == null || edge.callCount() <= 0 || isHotEdgeExcludedComponent(edge.component())) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sourceService", edge.sourceService() != null ? edge.sourceService() : "");
            row.put("targetService", edge.targetService() != null ? edge.targetService() : "");
            row.put("callCount", edge.callCount());
            edges.add(row);
        }
        edges.sort((a, b) -> Long.compare(
                ((Number) b.get("callCount")).longValue(),
                ((Number) a.get("callCount")).longValue()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("spanCount", spanCount);
        body.put("errorSpanCount", errorSpanCount);
        body.put("services", services);
        body.put("errorTypes", errorTypes);
        body.put("edges", edges);
        body.put("aggregated", true);
        return body;
    }

    /**
     * @param serviceName 服务名
     * @param limit       条数
     * @return 该服务最近 Span
     */
    public List<TraceSpan> getRecentSpansByService(String serviceName, int limit) {
        return spanStore.findByService(serviceName, limit);
    }

    /**
     * @return 当前持有条数
     */
    public int getStoredSpanCount() {
        return spanStore.size();
    }

    /**
     * @return 累计因上限/保留策略裁剪的条数
     */
    public long getEvictedSpanCount() {
        return spanStore.evictedCount();
    }

    /**
     * @return 当前存储模式
     */
    public String getStorageMode() {
        return spanStore.mode();
    }

    /**
     * 清空全部 Span。
     *
     * @return 删除条数
     */
    public int clearAllSpans() {
        int deleted = spanStore.clearAll();
        if (minuteRollup != null) {
            minuteRollup.clear();
        }
        log.info("[存储] clearAll 删除 {} 条，mode={}，剩余={}", deleted, spanStore.mode(), spanStore.size());
        return deleted;
    }

    /**
     * 删除开始时间早于 cutoff 的 Span。
     *
     * @param cutoffEpochMs 截止毫秒
     * @return 删除条数
     */
    public int purgeSpansOlderThan(long cutoffEpochMs) {
        int deleted = spanStore.purgeOlderThan(cutoffEpochMs);
        log.info("[存储] purgeOlderThan cutoff={} 删除 {} 条，mode={}，剩余={}",
                cutoffEpochMs, deleted, spanStore.mode(), spanStore.size());
        return deleted;
    }

    /**
     * 单服务详情摘要（近窗 KPI + 慢操作 Top + 依赖边 + 最近 Trace）。
     * <p>
     * 若窗口内无该 {@code serviceName} 的本地 Span，但存在以它为 {@code remoteService} 的
     * CLIENT Span（如 JDBC / 外部依赖），则按外部依赖汇总（{@code external=true}）。
     * 明细超过全量查询上限时不装入整表，只扫这个服务（或指向它的调用），并标明 {@code aggregated=true}。
     * </p>
     *
     * @param serviceName 服务名或外部依赖名
     * @param lastHours   时间窗小时；{@code <=0} 不限
     * @param recentLimit 最近 Trace 条数
     * @param slowOpLimit 慢操作 Top 条数
     * @return 含 {@code found}；窗口内无匹配 Span 时 KPI/慢操作为空，{@code found=false}
     */
    public Map<String, Object> getServiceDetailSummary(String serviceName, int lastHours,
                                                       int recentLimit, int slowOpLimit) {
        return getServiceDetailSummary(serviceName, QueryWindow.ofHours(lastHours), recentLimit, slowOpLimit);
    }

    /**
     * 单服务详情摘要（支持绝对时间窗）。
     *
     * @param serviceName 服务名
     * @param window      观测窗
     * @param recentLimit 最近 Trace 条数
     * @param slowOpLimit 慢操作 Top 条数
     * @return 摘要
     */
    public Map<String, Object> getServiceDetailSummary(String serviceName, QueryWindow window,
                                                       int recentLimit, int slowOpLimit) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        String svc = serviceName == null ? "" : serviceName.trim();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serviceName", svc);
        putWindowEcho(body, w);
        body.put("external", false);
        if (svc.isEmpty()) {
            body.put("found", false);
            body.put("kpis", emptyServiceKpis());
            body.put("slowOperations", List.of());
            body.put("outbound", List.of());
            body.put("inbound", List.of());
            body.put("recentTraces", List.of());
            return body;
        }

        List<Long> durations = new ArrayList<>();
        long errorCount = 0L;
        Map<String, List<Long>> opDurations = new HashMap<>();
        Map<String, long[]> opErrors = new HashMap<>();
        boolean aggregated = isOverSnapshotBudget();
        boolean localFound;
        if (aggregated) {
            spanStore.visitServiceOps(w.fromInclusiveMs(), w.toExclusiveMs(), svc, false,
                    slice -> accumulateServiceOpStats(slice, durations, opDurations, opErrors));
            localFound = !durations.isEmpty();
            if (!localFound) {
                spanStore.visitServiceOps(w.fromInclusiveMs(), w.toExclusiveMs(), svc, true,
                        slice -> accumulateServiceOpStats(slice, durations, opDurations, opErrors));
            }
            errorCount = countErrors(opErrors);
        } else {
            List<TraceSpan> snap = heavySnapshot();
            for (TraceSpan s : snap) {
                if (s == null || !w.contains(n(s.getStartTime()))) {
                    continue;
                }
                if (!svc.equals(s.getServiceName())) {
                    continue;
                }
                accumulateServiceOpStats(sliceOfService(s), durations, opDurations, opErrors);
            }
            localFound = !durations.isEmpty();
            if (!localFound) {
                for (TraceSpan s : snap) {
                    if (s == null || !w.contains(n(s.getStartTime()))) {
                        continue;
                    }
                    if (!svc.equals(s.getRemoteService())) {
                        continue;
                    }
                    accumulateServiceOpStats(sliceOfService(s), durations, opDurations, opErrors);
                }
            }
            errorCount = countErrors(opErrors);
        }

        boolean found = !durations.isEmpty();
        boolean external = found && !localFound;
        body.put("found", found);
        body.put("external", external);
        body.put("kpis", found ? buildServiceKpis(svc, durations, errorCount) : emptyServiceKpis());
        body.put("slowOperations", buildSlowOperations(opDurations, opErrors, slowOpLimit));

        List<Map<String, Object>> outbound = new ArrayList<>();
        List<Map<String, Object>> inbound = new ArrayList<>();
        for (Map<String, Object> edge : getServiceDependencies(w)) {
            String src = String.valueOf(edge.getOrDefault("source_service", ""));
            String tgt = String.valueOf(edge.getOrDefault("target_service", ""));
            if (svc.equals(src)) {
                outbound.add(edge);
            }
            if (svc.equals(tgt)) {
                inbound.add(edge);
            }
        }
        outbound.sort((a, b) -> Long.compare(
                ((Number) b.get("call_count")).longValue(),
                ((Number) a.get("call_count")).longValue()));
        inbound.sort((a, b) -> Long.compare(
                ((Number) b.get("call_count")).longValue(),
                ((Number) a.get("call_count")).longValue()));
        body.put("outbound", outbound);
        body.put("inbound", inbound);
        body.put("recentTraces", getRecentTraceSummaries(
                w, Math.max(1, recentLimit), svc, "all", null, 0L, null));
        if (aggregated) {
            body.put("aggregated", true);
        }
        return body;
    }

    /**
     * 把一条服务调用收成汇总行。
     *
     * @param span 调用
     * @return 汇总用的一行
     */
    private static ServiceOpSlice sliceOfService(TraceSpan span) {
        long dur = n(span.getDurationMs());
        if (dur <= 0 && span.getEndTime() != null) {
            dur = Math.max(0L, n(span.getEndTime()) - n(span.getStartTime()));
        }
        return new ServiceOpSlice(span.getOperationName(), Math.max(0L, dur), isError(span));
    }

    private static void accumulateServiceOpStats(
            ServiceOpSlice slice,
            List<Long> durations,
            Map<String, List<Long>> opDurations,
            Map<String, long[]> opErrors) {
        if (slice == null) {
            return;
        }
        long dur = Math.max(0L, slice.durationMs());
        durations.add(dur);
        String op = slice.operationName() != null && !slice.operationName().isBlank()
                ? slice.operationName().trim() : "(unknown)";
        opDurations.computeIfAbsent(op, key -> new ArrayList<>()).add(dur);
        long[] counts = opErrors.computeIfAbsent(op, key -> new long[]{0L});
        if (slice.error()) {
            counts[0]++;
        }
    }

    /**
     * @param opErrors 各操作的错误次数
     * @return 错误次数合计
     */
    private static long countErrors(Map<String, long[]> opErrors) {
        long total = 0L;
        for (long[] counts : opErrors.values()) {
            if (counts != null && counts.length > 0) {
                total += counts[0];
            }
        }
        return total;
    }

    private static Map<String, Object> emptyServiceKpis() {
        Map<String, Object> kpis = new LinkedHashMap<>();
        kpis.put("span_count", 0);
        kpis.put("error_count", 0);
        kpis.put("error_rate", 0.0);
        kpis.put("avg_ms", 0.0);
        kpis.put("p50_ms", 0L);
        kpis.put("p95_ms", 0L);
        kpis.put("max_ms", 0L);
        return kpis;
    }

    private static Map<String, Object> buildServiceKpis(String serviceName, List<Long> durations, long errorCount) {
        List<Long> durs = new ArrayList<>(durations);
        durs.sort(Long::compareTo);
        int n = durs.size();
        long sum = 0L;
        for (Long d : durs) {
            sum += d;
        }
        Map<String, Object> kpis = new LinkedHashMap<>();
        kpis.put("service_name", serviceName);
        kpis.put("span_count", n);
        kpis.put("error_count", errorCount);
        kpis.put("error_rate", n == 0 ? 0.0 : Math.round((errorCount * 10000.0 / n)) / 100.0);
        kpis.put("avg_ms", n == 0 ? 0.0 : Math.round((sum / (double) n) * 100.0) / 100.0);
        kpis.put("p50_ms", percentile(durs, 0.50));
        kpis.put("p95_ms", percentile(durs, 0.95));
        kpis.put("max_ms", n == 0 ? 0L : durs.get(n - 1));
        return kpis;
    }

    private static List<Map<String, Object>> buildSlowOperations(
            Map<String, List<Long>> opDurations, Map<String, long[]> opErrors, int limit) {
        int max = Math.max(1, Math.min(limit, 50));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, List<Long>> e : opDurations.entrySet()) {
            List<Long> durs = new ArrayList<>(e.getValue());
            if (durs.isEmpty()) {
                continue;
            }
            durs.sort(Long::compareTo);
            int n = durs.size();
            long sum = 0L;
            for (Long d : durs) {
                sum += d;
            }
            long err = opErrors.containsKey(e.getKey()) ? opErrors.get(e.getKey())[0] : 0L;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("operationName", e.getKey());
            row.put("span_count", n);
            row.put("error_count", err);
            row.put("avg_ms", Math.round((sum / (double) n) * 100.0) / 100.0);
            row.put("p95_ms", percentile(durs, 0.95));
            row.put("max_ms", durs.get(n - 1));
            rows.add(row);
        }
        rows.sort((a, b) -> Long.compare(
                ((Number) b.get("p95_ms")).longValue(),
                ((Number) a.get("p95_ms")).longValue()));
        if (rows.size() > max) {
            return new ArrayList<>(rows.subList(0, max));
        }
        return rows;
    }

    /**
     * 按服务名精确删除 Span。
     *
     * @param serviceName 服务名
     * @return 删除条数
     */
    public int purgeSpansByService(String serviceName) {
        int deleted = spanStore.purgeByService(serviceName);
        if (minuteRollup != null) {
            minuteRollup.forgetService(serviceName);
        }
        log.info("[存储] purgeByService service={} 删除 {} 条，mode={}，剩余={}",
                serviceName, deleted, spanStore.mode(), spanStore.size());
        return deleted;
    }

    private static long percentile(List<Long> sortedAsc, double p) {
        if (sortedAsc.isEmpty()) {
            return 0L;
        }
        if (sortedAsc.size() == 1) {
            return sortedAsc.get(0);
        }
        double idx = p * (sortedAsc.size() - 1);
        int lo = (int) Math.floor(idx);
        int hi = (int) Math.ceil(idx);
        if (lo == hi) {
            return sortedAsc.get(lo);
        }
        double w = idx - lo;
        return Math.round(sortedAsc.get(lo) * (1 - w) + sortedAsc.get(hi) * w);
    }

    private static boolean isError(TraceSpan s) {
        String sc = s.getStatusCode();
        if ("ERROR".equalsIgnoreCase(sc)) {
            return true;
        }
        return Boolean.FALSE.equals(s.getSuccess());
    }

    /**
     * JDBC CLIENT Span（数据库页 / 汇总用）。
     *
     * @param s Span
     * @return {@code component} 是否为 JDBC（忽略大小写）
     */
    static boolean isJdbcComponent(TraceSpan s) {
        if (s == null) {
            return false;
        }
        String c = s.getComponent();
        return c != null && "JDBC".equalsIgnoreCase(c.trim());
    }

    /**
     * 文档库 CLIENT Span（数据库页 / 汇总用）。
     *
     * @param s Span
     * @return {@code component} 是否为 MONGODB（忽略大小写）
     */
    static boolean isMongoComponent(TraceSpan s) {
        return s != null && isMongoComponentName(s.getComponent());
    }

    /**
     * Redis CLIENT Span（缓存页 / 汇总用）。
     *
     * @param s Span
     * @return {@code component} 是否为 REDIS（忽略大小写）
     */
    static boolean isRedisComponent(TraceSpan s) {
        if (s == null) {
            return false;
        }
        String c = s.getComponent();
        return c != null && "REDIS".equalsIgnoreCase(c.trim());
    }

    /**
     * 不进入服务拓扑 / 热边的依赖（库、缓存、消息中间件目的地等基础设施）。
     * <p>
     * Rabbit 的交换机 / 队列名会写在 {@code remoteService}，但不是业务服务节点，
     * 与 JDBC / Redis 一样先从服务拓扑排除。Kafka Topic 另作消息节点，不走这里。
     * </p>
     *
     * @param s Span
     * @return 是否排除
     */
    static boolean isTopologyExcludedRemote(TraceSpan s) {
        return s != null && isTopologyExcludedComponent(s.getComponent());
    }

    /**
     * 拓扑是否应排除该组件对应的远端边（库 / 缓存 / 消息进专用页）。
     *
     * @param component 组件名
     * @return true 表示排除
     */
    static boolean isTopologyExcludedComponent(String component) {
        if (component == null || component.isBlank()) {
            return false;
        }
        String n = component.trim();
        return "JDBC".equalsIgnoreCase(n)
                || "REDIS".equalsIgnoreCase(n)
                || "RABBITMQ".equalsIgnoreCase(n);
    }

    /**
     * 是否为 Rabbit Span（消息页仍只汇总 Rabbit）。
     *
     * @param s Span
     * @return true 表示 Rabbit 生产 / 消费
     */
    static boolean isMessagingComponent(TraceSpan s) {
        return s != null && isMessagingComponentName(s.getComponent());
    }

    /**
     * @param component 组件名
     * @return true 表示 Rabbit
     */
    static boolean isMessagingComponentName(String component) {
        return component != null && "RABBITMQ".equalsIgnoreCase(component.trim());
    }

    /**
     * @param component 组件名
     * @return true 表示 Kafka
     */
    static boolean isKafkaComponentName(String component) {
        return component != null && "KAFKA".equalsIgnoreCase(component.trim());
    }

    /**
     * @param component 组件名
     * @return true 表示文档库
     */
    static boolean isMongoComponentName(String component) {
        return component != null && "MONGODB".equalsIgnoreCase(component.trim());
    }

    /**
     * 热点依赖与变更归因不统计库、缓存、Rabbit 目的地、Kafka Topic 和文档库实例。
     *
     * @param component 组件名
     * @return true 表示排除
     */
    static boolean isHotEdgeExcludedComponent(String component) {
        return isTopologyExcludedComponent(component)
                || isKafkaComponentName(component)
                || isMongoComponentName(component);
    }

    /**
     * @param s Span
     * @return 该 Span 的远端是否不计入热点依赖
     */
    static boolean isHotEdgeExcludedRemote(TraceSpan s) {
        return s != null && isHotEdgeExcludedComponent(s.getComponent());
    }

    private static boolean isJdbcSlow(TraceSpan s) {
        return "true".equalsIgnoreCase(tagValue(s, "db.slow"));
    }

    private static boolean isMongoSlow(TraceSpan s) {
        return "true".equalsIgnoreCase(tagValue(s, "db.slow"));
    }

    private static boolean isRedisSlow(TraceSpan s) {
        return "true".equalsIgnoreCase(tagValue(s, "redis.slow"));
    }

    private static boolean isMessagingSlow(TraceSpan s) {
        return "true".equalsIgnoreCase(tagValue(s, "messaging.rabbitmq.slow"))
                || "true".equalsIgnoreCase(tagValue(s, "messaging.kafka.slow"));
    }

    /**
     * 消息页上的来源：{@code rabbitmq} 或 {@code kafka}。其它组件返回空串。
     *
     * @param s Span
     * @return 来源；不是消息 Span 时为空串
     */
    static String messagingSystem(TraceSpan s) {
        return s == null ? "" : messagingSystemOf(s.getComponent());
    }

    /**
     * 从组件名判断消息来源。
     *
     * @param component 组件名
     * @return {@code rabbitmq}、{@code kafka}，或空串
     */
    static String messagingSystemOf(String component) {
        if (isKafkaComponentName(component)) {
            return "kafka";
        }
        if (isMessagingComponentName(component)) {
            return "rabbitmq";
        }
        return "";
    }

    /**
     * 拆开「来源 + 目的地/操作」聚合键。
     *
     * @param key {@code system\0name}
     * @return 长度为 2 的数组；没有分隔符时来源为空
     */
    private static String[] splitMessagingKey(String key) {
        int sep = key == null ? -1 : key.indexOf('\0');
        if (sep < 0) {
            return new String[]{"", key == null ? "" : key};
        }
        return new String[]{key.substring(0, sep), key.substring(sep + 1)};
    }

    /**
     * 解析消息操作：优先 {@code messaging.operation}，否则从操作名推断 publish / process。
     *
     * @param s Span
     * @return 操作名；无法识别时为 {@code (unknown)}
     */
    static String resolveMessagingOperation(TraceSpan s) {
        return resolveMessagingOperation(
                tagValue(s, "messaging.operation"),
                s != null ? s.getOperationName() : null);
    }

    /**
     * 从操作标签或操作名得到 publish / process。
     *
     * @param tagged        {@code messaging.operation}；可空
     * @param operationName 操作名；可空
     * @return 操作名；无法识别时为 {@code (unknown)}
     */
    static String resolveMessagingOperation(String tagged, String operationName) {
        if (tagged != null && !tagged.isBlank()) {
            return tagged.trim().toLowerCase(Locale.ROOT);
        }
        if (operationName != null && !operationName.isBlank()) {
            String upper = operationName.trim().toUpperCase(Locale.ROOT);
            if (upper.startsWith("RABBIT PRODUCE") || upper.startsWith("KAFKA PRODUCE")) {
                return "publish";
            }
            if (upper.startsWith("RABBIT CONSUME") || upper.startsWith("KAFKA CONSUME")) {
                return "process";
            }
        }
        return "(unknown)";
    }

    /**
     * 解析消息目的地：优先 {@code messaging.destination}，否则 {@code remoteService}。
     *
     * @param s Span
     * @return 目的地；缺省 {@code (unknown)}
     */
    static String resolveMessagingDestination(TraceSpan s) {
        return resolveMessagingDestination(
                tagValue(s, "messaging.destination"),
                s != null ? s.getRemoteService() : null);
    }

    /**
     * 从目的地标签或远端得到目的地。
     *
     * @param tagged        {@code messaging.destination}；可空
     * @param remoteService 远端；可空
     * @return 目的地；缺省 {@code (unknown)}
     */
    static String resolveMessagingDestination(String tagged, String remoteService) {
        if (tagged != null && !tagged.isBlank()) {
            return tagged.trim();
        }
        if (remoteService != null && !remoteService.isBlank()) {
            return remoteService.trim();
        }
        return "(unknown)";
    }

    /**
     * 解析 Redis 命令名：优先 {@code redis.command} 标签，其次从 {@code operationName} 去掉 {@code REDIS } 前缀。
     *
     * @param s Span
     * @return 大写命令；无法识别时为 {@code (unknown)}
     */
    static String resolveRedisCommand(TraceSpan s) {
        return resolveRedisCommand(tagValue(s, "redis.command"), s != null ? s.getOperationName() : null);
    }

    /**
     * 从命令标签或操作名得到大写命令。
     *
     * @param tagged        {@code redis.command}；可空
     * @param operationName 操作名；可空
     * @return 大写命令；无法识别时为 {@code (unknown)}
     */
    static String resolveRedisCommand(String tagged, String operationName) {
        if (tagged != null && !tagged.isBlank()) {
            return tagged.trim().toUpperCase(Locale.ROOT);
        }
        if (operationName != null && !operationName.isBlank()) {
            String trimmed = operationName.trim();
            if (trimmed.length() > 6 && trimmed.regionMatches(true, 0, "REDIS ", 0, 6)) {
                String cmd = trimmed.substring(6).trim();
                if (!cmd.isEmpty()) {
                    int sp = cmd.indexOf(' ');
                    if (sp > 0) {
                        cmd = cmd.substring(0, sp);
                    }
                    return cmd.toUpperCase(Locale.ROOT);
                }
            }
        }
        return "(unknown)";
    }

    private static String tagValue(TraceSpan s, String key) {
        if (s == null || s.getTags() == null || key == null) {
            return null;
        }
        return s.getTags().get(key);
    }

    private static long sinceEpochMillis(int lastHours) {
        if (lastHours <= 0) {
            return 0L;
        }
        return Instant.now().minus(lastHours, ChronoUnit.HOURS).toEpochMilli();
    }

    /**
     * 响应体回显时间窗：滚动写 hours；绝对写 from/to，hours=-1。
     */
    private static void putWindowEcho(Map<String, Object> body, QueryWindow window) {
        QueryWindow w = window != null ? window : QueryWindow.ofHours(24);
        body.put("hours", w.hoursEcho());
        if (w.isAbsolute()) {
            body.put("from", w.fromInclusiveMs());
            body.put("to", w.toExclusiveMs() > 0L ? w.toExclusiveMs() : null);
        }
    }

    private static long n(Long v) {
        return v != null ? v : 0L;
    }
}
