package io.github.iweidujiang.springinsight.agent.listener;

import io.github.iweidujiang.springinsight.agent.autoconfigure.InsightProperties;
import io.github.iweidujiang.springinsight.agent.collector.AsyncSpanReporter;
import io.github.iweidujiang.springinsight.agent.context.AdaptiveSampler;
import io.github.iweidujiang.springinsight.agent.context.TraceSampler;
import io.github.iweidujiang.springinsight.agent.micrometer.InsightMicrometerBridge;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;

import java.util.concurrent.atomic.AtomicLong;

/**
 * ┌───────────────────────────────────────────────
 * │ 📦 Span 报告监听器
 * |    负责监听Span完成事件并触发上报，同时管理上报器的生命周期
 * │
 * │ 👤 作者：苏渡苇
 * │ 🔗 公众号：苏渡苇
 * │ 💻 GitHub：https://github.com/iweidujiang
 * │
 * | 📅 @since：2026/1/9
 * └───────────────────────────────────────────────
 */
@Slf4j
public class SpanReportingListener {
    private final AsyncSpanReporter asyncSpanReporter;
    private final ObjectProvider<InsightMicrometerBridge> micrometerBridge;
    private final InsightProperties insightProperties;

    // 上报统计
    private final AtomicLong totalReportedSpans = new AtomicLong(0);
    private final AtomicLong lastReportTime = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong totalDroppedUnsampled = new AtomicLong(0);

    public SpanReportingListener(AsyncSpanReporter asyncSpanReporter,
                                 ObjectProvider<InsightMicrometerBridge> micrometerBridge,
                                 InsightProperties insightProperties) {
        this.asyncSpanReporter = asyncSpanReporter;
        this.micrometerBridge = micrometerBridge;
        this.insightProperties = insightProperties;
    }

    /**
     * 初始化监听器
     */
    @PostConstruct
    public void init() {
        boolean adaptive = insightProperties != null && insightProperties.isAdaptiveSamplingEnabled();
        double target = insightProperties != null ? insightProperties.getAdaptiveSamplingTargetPerSecond() : 50d;
        AdaptiveSampler.configure(adaptive, target);
        log.info("[Span监听器] 初始化完成，已连接上报器，sample-rate={}，always-sample-errors={}，adaptive={}，adaptive-target={}/s，drop={}，force={}",
                insightProperties != null ? insightProperties.getSampleRate() : 1.0,
                alwaysSampleErrors(),
                adaptive,
                target,
                patternCount(dropPatterns()),
                patternCount(forcePatterns()));
    }

    /**
     * 报告一个已完成的 Span
     * 这是供外部调用的主要接口
     */
    public void reportSpan(TraceSpan span) {
        if (span == null) {
            log.warn("[Span监听器] 尝试上报空的Span，已忽略");
            return;
        }
        if (!span.isFinished()) {
            log.warn("[Span监听器] 尝试上报未完成的Span: spanId={}，将强制结束", span.getSpanId());
            if ("ERROR".equalsIgnoreCase(span.getStatusCode()) || Boolean.FALSE.equals(span.getSuccess())) {
                span.finish(
                        span.getErrorCode() != null ? span.getErrorCode() : "UNFINISHED",
                        span.getErrorMessage());
            } else {
                span.finish();
            }
        }
        if (!TraceSampler.shouldExport(span, alwaysSampleErrors(), dropPatterns(), forcePatterns())) {
            totalDroppedUnsampled.incrementAndGet();
            log.debug("[Span监听器] 未采样 Span 已丢弃: spanId={}, operation={}",
                    span.getSpanId(), span.getOperationName());
            return;
        }
        if (!span.isSampled()) {
            log.debug("[Span监听器] 未采样错误 Span 仍上报: spanId={}, operation={}",
                    span.getSpanId(), span.getOperationName());
        }
        log.debug("[Span监听器] Span准备上报: spanId={}, operation={}", span.getSpanId(), span.getOperationName());

        // 异步上报Span
        boolean success = asyncSpanReporter.report(span);
        InsightMicrometerBridge bridge = micrometerBridge.getIfAvailable();
        if (bridge != null) {
            bridge.recordSpan(span, success);
        }

        if (success) {
            long count = totalReportedSpans.incrementAndGet();
            long now = System.currentTimeMillis();
            long lastTime = lastReportTime.getAndSet(now);

            // 每分钟打印一次统计信息
            if (now - lastTime > 60000) {
                log.info("[Span监听器] 上报统计: 总上报数={}, 队列大小={}",
                        count, asyncSpanReporter.getQueueSize());
            }

            log.debug("[Span监听器] Span已接受上报: spanId={}, operation={}, duration={}ms",
                    span.getSpanId(), span.getOperationName(), span.getDurationMs());
        } else {
            log.warn("[Span监听器] Span上报失败（可能队列已满）: spanId={}, operation={}",
                    span.getSpanId(), span.getOperationName());
        }
    }

    /**
     * 未采样的错误是否仍上报。未注入配置时与属性默认值一致（开启）。
     *
     * @return 是否强制上报错误
     */
    private boolean alwaysSampleErrors() {
        return insightProperties == null || insightProperties.isAlwaysSampleErrors();
    }

    private String[] dropPatterns() {
        if (insightProperties == null || insightProperties.getSampleDropPatterns() == null) {
            return new String[0];
        }
        return insightProperties.getSampleDropPatterns();
    }

    private String[] forcePatterns() {
        if (insightProperties == null || insightProperties.getSampleForcePatterns() == null) {
            return new String[0];
        }
        return insightProperties.getSampleForcePatterns();
    }

    private static int patternCount(String[] patterns) {
        return patterns == null ? 0 : patterns.length;
    }

    /**
     * 批量报告 Span
     */
    public void reportSpans(Iterable<TraceSpan> spans) {
        if (spans == null) {
            return;
        }

        int count = 0;
        for (TraceSpan span : spans) {
            reportSpan(span);
            count++;
        }

        if (count > 0) {
            log.debug("[Span监听器] 批量上报完成: 数量={}", count);
        }
    }

    /**
     * 获取上报统计信息
     */
    public ReportingStats getStats() {
        ReportingStats stats = new ReportingStats();
        stats.setTotalReportedSpans(totalReportedSpans.get());
        stats.setTotalDroppedUnsampled(totalDroppedUnsampled.get());
        stats.setQueueSize(asyncSpanReporter.getQueueSize());
        stats.setReporterMetrics(asyncSpanReporter.getMetrics());
        return stats;
    }

    /**
     * 销毁监听器
     */
    @PreDestroy
    public void destroy() {
        log.info("[Span监听器] 正在关闭...");

        // 获取最终统计
        ReportingStats finalStats = getStats();
        log.info("[Span监听器] 最终上报统计: {}", finalStats);

        log.info("[Span监听器] 已关闭");
    }

    /**
     * 上报统计信息
     */
    @Data
    public static class ReportingStats {
        private long totalReportedSpans;
        private long totalDroppedUnsampled;
        private int queueSize;
        private AsyncSpanReporter.ReporterMetrics reporterMetrics;

        @Override
        public String toString() {
            return String.format("总上报Span数=%d, 未采样丢弃=%d, 当前队列大小=%d, 上报器状态=[%s]",
                    totalReportedSpans, totalDroppedUnsampled, queueSize, reporterMetrics);
        }
    }
}
