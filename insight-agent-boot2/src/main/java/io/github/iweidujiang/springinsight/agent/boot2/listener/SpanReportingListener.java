package io.github.iweidujiang.springinsight.agent.boot2.listener;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.collector.AsyncSpanReporter;
import io.github.iweidujiang.springinsight.agent.boot2.context.AdaptiveSampler;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceSampler;
import io.github.iweidujiang.springinsight.agent.boot2.micrometer.InsightMicrometerBridge;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.concurrent.atomic.AtomicLong;

/**
 * SpanReportingListener：将已结束 Span 交予异步上报器；按采样规则与名单决定是否上报。
 *
 * @since 2026-09-07
 * @author 苏渡苇 公众号：苏渡苇
 *
 * GitHub：https://github.com/iweidujiang
 */
public class SpanReportingListener {

    private static final Logger log = LoggerFactory.getLogger(SpanReportingListener.class);

    private final AsyncSpanReporter asyncSpanReporter;

    /** Micrometer 桥；无 MeterRegistry 时为空 */
    private final ObjectProvider<InsightMicrometerBridge> micrometerBridge;

    private final InsightBoot2Properties insightProperties;

    private final AtomicLong totalReportedSpans = new AtomicLong(0);
    private final AtomicLong lastReportTime = new AtomicLong(System.currentTimeMillis());
    private final AtomicLong totalDroppedUnsampled = new AtomicLong(0);

    /**
     * @param asyncSpanReporter 异步上报器
     * @param micrometerBridge  Micrometer 桥（可缺席）
     * @param insightProperties 配置（采样率等）
     */
    public SpanReportingListener(AsyncSpanReporter asyncSpanReporter,
                                 ObjectProvider<InsightMicrometerBridge> micrometerBridge,
                                 InsightBoot2Properties insightProperties) {
        this.asyncSpanReporter = asyncSpanReporter;
        this.micrometerBridge = micrometerBridge;
        this.insightProperties = insightProperties;
        if (insightProperties != null) {
            AdaptiveSampler.configure(
                    insightProperties.isAdaptiveSamplingEnabled(),
                    insightProperties.getAdaptiveSamplingTargetPerSecond());
        }
    }

    /**
     * 初始化监听器。
     */
    @PostConstruct
    public void init() {
        log.info("[Boot2监听] 初始化完成，sample-rate={}，always-sample-errors={}，drop={}，force={}",
                insightProperties != null ? Double.valueOf(insightProperties.getSampleRate()) : Double.valueOf(1.0d),
                Boolean.valueOf(alwaysSampleErrors()),
                Integer.valueOf(patternCount(dropPatterns())),
                Integer.valueOf(patternCount(forcePatterns())));
    }

    /**
     * 上报已结束的 Span，并记录 Micrometer。
     *
     * @param span 若为 null 则忽略
     */
    public void reportSpan(TraceSpan span) {
        if (span == null) {
            log.warn("[Boot2监听] 尝试上报空的 Span，已忽略");
            return;
        }
        if (!span.isFinished()) {
            log.warn("[Boot2监听] 尝试上报未完成的 Span: spanId={}，将强制结束", span.getSpanId());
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
            log.debug("[Boot2监听] 未采样 Span 已丢弃: spanId={}, operation={}",
                    span.getSpanId(), span.getOperationName());
            return;
        }
        if (!span.isSampled()) {
            log.debug("[Boot2监听] 未采样错误 Span 仍上报: spanId={}, operation={}",
                    span.getSpanId(), span.getOperationName());
        }
        boolean ok = asyncSpanReporter.report(span);
        InsightMicrometerBridge bridge = micrometerBridge.getIfAvailable();
        if (bridge != null) {
            bridge.recordSpan(span, ok);
        }
        if (ok) {
            long count = totalReportedSpans.incrementAndGet();
            long now = System.currentTimeMillis();
            long lastTime = lastReportTime.getAndSet(now);
            if (now - lastTime > 60000L) {
                log.info("[Boot2监听] 上报统计: 总上报数={}, 队列大小={}",
                        Long.valueOf(count), Integer.valueOf(asyncSpanReporter.getQueueSize()));
            }
        } else {
            log.warn("[Boot2监听] 上报被拒绝: spanId={}", span.getSpanId());
        }
    }

    /**
     * 批量上报 Span。
     *
     * @param spans Span 集合
     */
    public void reportSpans(Iterable<TraceSpan> spans) {
        if (spans == null) {
            return;
        }
        for (TraceSpan span : spans) {
            reportSpan(span);
        }
    }

    /**
     * @return 未采样丢弃计数（诊断用）
     */
    public long getTotalDroppedUnsampled() {
        return totalDroppedUnsampled.get();
    }

    /**
     * 获取上报统计摘要。
     *
     * @return 统计快照
     */
    public ReportingStats getStats() {
        ReportingStats stats = new ReportingStats();
        stats.setTotalReportedSpans(totalReportedSpans.get());
        stats.setTotalDroppedUnsampled(totalDroppedUnsampled.get());
        stats.setQueueSize(asyncSpanReporter.getQueueSize());
        return stats;
    }

    /**
     * 容器销毁时停止上报线程。
     */
    @PreDestroy
    public void destroy() {
        log.info("[Boot2监听] 关闭；sample-rate={}, 未采样丢弃={}, 总上报={}",
                insightProperties != null ? Double.valueOf(insightProperties.getSampleRate()) : null,
                Long.valueOf(totalDroppedUnsampled.get()),
                Long.valueOf(totalReportedSpans.get()));
        asyncSpanReporter.stop();
    }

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
     * 上报统计摘要。
     */
    public static final class ReportingStats {
        private long totalReportedSpans;
        private long totalDroppedUnsampled;
        private int queueSize;

        public long getTotalReportedSpans() {
            return totalReportedSpans;
        }

        public void setTotalReportedSpans(long totalReportedSpans) {
            this.totalReportedSpans = totalReportedSpans;
        }

        public long getTotalDroppedUnsampled() {
            return totalDroppedUnsampled;
        }

        public void setTotalDroppedUnsampled(long totalDroppedUnsampled) {
            this.totalDroppedUnsampled = totalDroppedUnsampled;
        }

        public int getQueueSize() {
            return queueSize;
        }

        public void setQueueSize(int queueSize) {
            this.queueSize = queueSize;
        }
    }
}