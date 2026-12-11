package io.github.iweidujiang.springinsight.storage.service;

import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettings;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettingsService;
import io.github.iweidujiang.springinsight.storage.MinuteLatencyHistogram;
import io.github.iweidujiang.springinsight.storage.MinuteRollupPoint;
import io.github.iweidujiang.springinsight.storage.SpanEnv;
import io.github.iweidujiang.springinsight.storage.spi.SpanStore;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按分钟累计每个服务的次数、错误和耗时。明细被裁掉之后，这些分钟还在。
 * <p>
 * 默认关闭。关闭时不记新数据，查询也不拿汇总顶替明细。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026-12-11
 */
@Service
public class ServiceMinuteRollup {

    private static final long MINUTE_MS = 60_000L;

    private final SpanStore spanStore;
    private final InsightServerStorageProperties properties;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    private InsightRuntimeSettingsService settingsService;

    /**
     * @param spanStore   明细存储；sqlite 时汇总写进同一个库
     * @param properties  开关与保留小时
     */
    public ServiceMinuteRollup(SpanStore spanStore, InsightServerStorageProperties properties) {
        this.spanStore = spanStore;
        this.properties = properties;
    }

    /**
     * @param settingsService 控制台改过的开关；没有则只用启动配置
     */
    @Autowired(required = false)
    public void setSettingsService(InsightRuntimeSettingsService settingsService) {
        this.settingsService = settingsService;
    }

    /**
     * 恢复上次在控制台保存的开关，并读回已落盘的分钟。
     */
    @PostConstruct
    void start() {
        if (settingsService != null) {
            Boolean saved = settingsService.snapshot().getMinuteRollupEnabled();
            if (saved != null) {
                ensureConfig().setEnabled(saved);
            }
        }
        for (MinuteRollupPoint point : spanStore.loadMinuteRollups()) {
            if (point == null || point.serviceName() == null || point.serviceName().isBlank()) {
                continue;
            }
            buckets.put(key(point.minuteEpochMs(), point.serviceName(), point.env()), Bucket.from(point));
        }
    }

    /**
     * @return 是否正在记录并允许用汇总顶替明细
     */
    public boolean isEnabled() {
        InsightServerStorageProperties.MinuteRollup config = properties.getMinuteRollup();
        return config != null && config.isEnabled();
    }

    /**
     * @return 汇总另留的小时数；未配置时 7 天
     */
    public int retainHours() {
        InsightServerStorageProperties.MinuteRollup config = properties.getMinuteRollup();
        int hours = config == null ? 168 : config.getRetainHours();
        if (hours <= 0) {
            return 168;
        }
        return Math.min(hours, 24 * 90);
    }

    /**
     * 给设置页的说明：打开之后旧明细怎么处理、汇总留多久、什么时候拿来画仪表盘。
     *
     * @return 一段可直接展示的话
     */
    public String policyText() {
        String durable = "sqlite".equals(properties.normalizedMode())
                ? "sqlite 模式写进同一个库，重启还在。"
                : "memory 和 file 模式只留在当前进程，重启会清空。";
        return "默认关闭。打开之后，只有新上报的链路按分钟记下每个服务的次数、错误和耗时，更早的明细不会补算。"
                + "明细仍按条数上限和保留时间删除；汇总另留 " + retainHours() + " 小时。"
                + durable
                + "明细超过全量查询上限，或这段时间的明细已经不在了，仪表盘上的错误率和 p95 改用分钟汇总。"
                + "清空全部时，分钟汇总一并删除。按条数或按时间裁掉的明细不会连带删掉汇总。"
                + "汇总不能打开单条链路，p95 按直方图估算。";
    }

    /**
     * 控制台开关。会改当前进程里的配置；若有运行时设置，重启后仍生效。
     *
     * @param enabled 是否打开
     */
    public void updateEnabled(boolean enabled) {
        ensureConfig().setEnabled(enabled);
        if (settingsService == null) {
            return;
        }
        InsightRuntimeSettings settings = settingsService.snapshot();
        settings.setMinuteRollupEnabled(enabled);
        settingsService.replaceSettings(settings);
    }

    /**
     * 把一批 Span 计入对应分钟。关闭、空批次或没有服务名时直接返回。
     *
     * @param spans 刚写入的明细
     */
    public void recordAll(List<TraceSpan> spans) {
        if (!isEnabled() || spans == null || spans.isEmpty()) {
            return;
        }
        for (TraceSpan span : spans) {
            record(span);
        }
    }

    /**
     * 计入一条。没有服务名、或开关关闭时忽略，不抛异常。
     *
     * @param span 可空
     */
    public void record(TraceSpan span) {
        if (!isEnabled() || span == null) {
            return;
        }
        String service = span.getServiceName() == null ? "" : span.getServiceName().trim();
        if (service.isEmpty()) {
            return;
        }
        long start = span.getStartTime() > 0L ? span.getStartTime() : System.currentTimeMillis();
        long minute = start - Math.floorMod(start, MINUTE_MS);
        String env = SpanEnv.of(span);
        Bucket bucket = buckets.computeIfAbsent(key(minute, service, env), ignored -> new Bucket(minute, service, env));
        MinuteRollupPoint point;
        synchronized (bucket) {
            bucket.spanCount++;
            if (isError(span)) {
                bucket.errorCount++;
            }
            long duration = Math.max(0L, span.getDurationMs());
            bucket.durationSum += duration;
            if (duration > bucket.maxDuration) {
                bucket.maxDuration = duration;
            }
            bucket.histogram[MinuteLatencyHistogram.binOf(duration)]++;
            point = bucket.toPoint();
        }
        spanStore.saveMinuteRollup(point);
    }

    /**
     * 时间窗内各服务的延迟行。关闭或没有数据时返回空列表。
     *
     * @param fromInclusiveMs 起始（含）；{@code <=0} 不限
     * @param toExclusiveMs   结束（不含）；{@code <=0} 不限
     * @param env             环境名；空白表示不限
     * @return 含 {@code rollup=true} 的行，按 p95 从高到低
     */
    public List<Map<String, Object>> latencyRows(long fromInclusiveMs, long toExclusiveMs, String env) {
        if (!isEnabled()) {
            return List.of();
        }
        String wanted = SpanEnv.normalize(env);
        Map<String, long[]> totals = new LinkedHashMap<>();
        Map<String, long[]> histograms = new LinkedHashMap<>();
        for (Bucket bucket : buckets.values()) {
            if (bucket == null || !inWindow(bucket.minuteEpochMs, fromInclusiveMs, toExclusiveMs)) {
                continue;
            }
            if (!wanted.isEmpty() && !wanted.equals(bucket.env)) {
                continue;
            }
            long[] total = totals.computeIfAbsent(bucket.serviceName, key -> new long[4]);
            long[] hist = histograms.computeIfAbsent(bucket.serviceName, key -> new long[MinuteLatencyHistogram.binCount()]);
            synchronized (bucket) {
                total[0] += bucket.spanCount;
                total[1] += bucket.errorCount;
                total[2] += bucket.durationSum;
                if (bucket.maxDuration > total[3]) {
                    total[3] = bucket.maxDuration;
                }
                for (int i = 0; i < hist.length && i < bucket.histogram.length; i++) {
                    hist[i] += bucket.histogram[i];
                }
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, long[]> entry : totals.entrySet()) {
            long spanCount = entry.getValue()[0];
            if (spanCount <= 0L) {
                continue;
            }
            long errorCount = entry.getValue()[1];
            long durationSum = entry.getValue()[2];
            long maxDuration = entry.getValue()[3];
            long[] hist = histograms.getOrDefault(entry.getKey(), new long[0]);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("service_name", entry.getKey());
            row.put("span_count", spanCount);
            row.put("error_count", errorCount);
            row.put("error_rate", Math.round((errorCount * 10000.0 / spanCount)) / 100.0);
            row.put("avg_ms", Math.round(durationSum / (double) spanCount));
            row.put("p50_ms", MinuteLatencyHistogram.percentile(hist, 0.50, maxDuration));
            row.put("p95_ms", MinuteLatencyHistogram.percentile(hist, 0.95, maxDuration));
            row.put("max_ms", maxDuration);
            row.put("rollup", true);
            rows.add(row);
        }
        rows.sort((a, b) -> Long.compare(
                ((Number) b.get("p95_ms")).longValue(),
                ((Number) a.get("p95_ms")).longValue()));
        return rows;
    }

    /**
     * 删掉超过保留时间的分钟。
     *
     * @return 删掉的分钟格数
     */
    public int purgeExpired() {
        long cutoff = Instant.now().minus(retainHours(), ChronoUnit.HOURS).toEpochMilli();
        int removed = 0;
        for (Map.Entry<String, Bucket> entry : buckets.entrySet()) {
            Bucket bucket = entry.getValue();
            if (bucket != null && bucket.minuteEpochMs < cutoff) {
                if (buckets.remove(entry.getKey(), bucket)) {
                    removed++;
                }
            }
        }
        spanStore.purgeMinuteRollupsOlderThan(cutoff);
        return removed;
    }

    /**
     * 清空全部分钟汇总（与「清空全部明细」一起走）。
     */
    public void clear() {
        buckets.clear();
        spanStore.clearMinuteRollups();
    }

    /**
     * 丢掉某个服务的分钟汇总。服务名为空时忽略。
     *
     * @param serviceName 服务名
     */
    public void forgetService(String serviceName) {
        String name = serviceName == null ? "" : serviceName.trim();
        if (name.isEmpty()) {
            return;
        }
        buckets.entrySet().removeIf(entry -> entry.getValue() != null && name.equals(entry.getValue().serviceName));
        spanStore.purgeMinuteRollupsByService(name);
    }

    private InsightServerStorageProperties.MinuteRollup ensureConfig() {
        if (properties.getMinuteRollup() == null) {
            properties.setMinuteRollup(new InsightServerStorageProperties.MinuteRollup());
        }
        return properties.getMinuteRollup();
    }

    private static boolean inWindow(long minute, long fromInclusiveMs, long toExclusiveMs) {
        if (fromInclusiveMs > 0L && minute < fromInclusiveMs) {
            return false;
        }
        return toExclusiveMs <= 0L || minute < toExclusiveMs;
    }

    private static boolean isError(TraceSpan span) {
        String status = span.getStatusCode();
        if ("ERROR".equalsIgnoreCase(status)) {
            return true;
        }
        return Boolean.FALSE.equals(span.getSuccess());
    }

    private static String key(long minute, String service, String env) {
        return minute + "\0" + service + "\0" + (env == null ? "" : env);
    }

    private static final class Bucket {
        private final long minuteEpochMs;
        private final String serviceName;
        private final String env;
        private long spanCount;
        private long errorCount;
        private long durationSum;
        private long maxDuration;
        private final long[] histogram = new long[MinuteLatencyHistogram.binCount()];

        private Bucket(long minuteEpochMs, String serviceName, String env) {
            this.minuteEpochMs = minuteEpochMs;
            this.serviceName = serviceName;
            this.env = env == null ? "" : env;
        }

        private MinuteRollupPoint toPoint() {
            return new MinuteRollupPoint(
                    minuteEpochMs,
                    serviceName,
                    env,
                    spanCount,
                    errorCount,
                    durationSum,
                    maxDuration,
                    histogram.clone());
        }

        private static Bucket from(MinuteRollupPoint point) {
            Bucket bucket = new Bucket(point.minuteEpochMs(), point.serviceName().trim(), SpanEnv.normalize(point.env()));
            bucket.spanCount = Math.max(0L, point.spanCount());
            bucket.errorCount = Math.max(0L, point.errorCount());
            bucket.durationSum = Math.max(0L, point.durationSum());
            bucket.maxDuration = Math.max(0L, point.maxDuration());
            long[] decoded = point.histogram() == null
                    ? new long[MinuteLatencyHistogram.binCount()]
                    : point.histogram();
            for (int i = 0; i < bucket.histogram.length && i < decoded.length; i++) {
                bucket.histogram[i] = Math.max(0L, decoded[i]);
            }
            return bucket;
        }
    }
}
