package io.github.iweidujiang.springinsight.agent.instrumentation;

import io.github.iweidujiang.springinsight.agent.autoconfigure.InsightProperties;
import io.github.iweidujiang.springinsight.agent.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.context.W3cTracePropagator;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.Message;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Kafka 生产端追踪：CLIENT Span 不压栈，发送完成（含异步失败）后再决定是否上报。
 *
 * @author 苏渡苇
 * @since 2026-12-06
 */
public final class InsightKafkaSupport {

    private static final ThreadLocal<TraceSpan> CURRENT_PUBLISH = new ThreadLocal<>();
    private static final ThreadLocal<InsightProperties> CURRENT_PROPS = new ThreadLocal<>();
    private static final int TOPIC_MAX = 120;

    private InsightKafkaSupport() {
    }

    /**
     * @return 当前发送中的 CLIENT Span；供生产者拦截器写消息头
     */
    public static TraceSpan currentPublishSpan() {
        return CURRENT_PUBLISH.get();
    }

    /**
     * @return 当前发送使用的配置
     */
    public static InsightProperties currentProperties() {
        return CURRENT_PROPS.get();
    }

    /**
     * 清掉当前线程上的发送上下文。拦截器写完消息头后调用。
     */
    public static void clearCurrent() {
        CURRENT_PUBLISH.remove();
        CURRENT_PROPS.remove();
    }

    /**
     * 从 {@code KafkaTemplate} 发送方法参数解析 Topic。
     *
     * @param args 方法参数
     * @return Topic；无法识别时为空串
     */
    public static String resolveTopic(Object[] args) {
        if (args == null || args.length == 0 || args[0] == null) {
            return "";
        }
        Object first = args[0];
        if (first instanceof String topic) {
            return topic;
        }
        if (first instanceof ProducerRecord<?, ?> record) {
            return record.topic() == null ? "" : record.topic();
        }
        if (first instanceof Message<?> message && message.getHeaders() != null) {
            Object topic = message.getHeaders().get(KafkaHeaders.TOPIC);
            return topic == null ? "" : String.valueOf(topic);
        }
        return "";
    }

    /**
     * @param properties 配置
     * @param durationMs 耗时
     * @param error      是否异常结束
     * @return 是否应上报
     */
    public static boolean shouldReport(InsightProperties properties, long durationMs, boolean error) {
        if (error) {
            return true;
        }
        if (properties == null) {
            return true;
        }
        long threshold = properties.getKafkaSlowThresholdMs();
        if (threshold <= 0L) {
            return true;
        }
        return durationMs >= threshold;
    }

    /**
     * 开始一次生产端 Span。无父 Span 或未开启追踪时返回 empty。
     *
     * @param topic Topic
     * @param props 配置
     * @return CLIENT Span
     */
    public static Optional<TraceSpan> beginPublish(String topic, InsightProperties props) {
        if (props == null || !props.isEnabled() || !props.isKafkaTracingEnabled()) {
            return Optional.empty();
        }
        Optional<TraceSpan> parentOpt = TraceContext.currentSpan();
        if (parentOpt.isEmpty()) {
            return Optional.empty();
        }
        TraceSpan parent = parentOpt.get();
        TraceSpan span = new TraceSpan(parent.getTraceId(), parent.getSpanId());
        span.setSampled(parent.isSampled());
        span.setSpanKind("CLIENT");
        span.setComponent("KAFKA");
        String name = topic == null ? "" : topic.trim();
        span.setOperationName(StringUtils.hasText(name) ? "KAFKA PRODUCE " + truncate(name) : "KAFKA PRODUCE");
        span.setRemoteService(StringUtils.hasText(name) ? truncate(name) : "kafka");
        span.addTag("messaging.system", "kafka");
        span.addTag("messaging.operation", "publish");
        if (StringUtils.hasText(name)) {
            span.addTag("messaging.destination", truncate(name));
        }
        CURRENT_PUBLISH.set(span);
        CURRENT_PROPS.set(props);
        return Optional.of(span);
    }

    /**
     * 向 Kafka 记录头写入 {@code traceparent}（需开启透传，且头里还没有同名键）。
     *
     * @param record 即将发送的记录
     * @param span   CLIENT Span
     * @param props  配置
     */
    public static void injectTraceparent(ProducerRecord<?, ?> record, TraceSpan span, InsightProperties props) {
        if (record == null || record.headers() == null || span == null || props == null
                || !props.isHttpTracePropagationEnabled()) {
            return;
        }
        for (Header header : record.headers()) {
            if (header != null && W3cTracePropagator.TRACEPARENT_HEADER.equals(header.key())) {
                return;
            }
        }
        boolean injected = W3cTracePropagator.inject(
                span.getTraceId(),
                span.getSpanId(),
                span.isSampled(),
                (key, value) -> record.headers().add(key, value.getBytes(StandardCharsets.UTF_8)));
        if (injected) {
            span.addTag("insight.propagation", "w3c");
        }
    }

    /**
     * 结束发送 Span 并按需上报。
     *
     * @param span     begin 返回的 Span；可为 empty
     * @param error    异常；成功为 null
     * @param props    配置
     * @param listener 上报
     * @param startMs  开始毫秒
     */
    public static void endPublish(Optional<TraceSpan> span,
                                  Throwable error,
                                  InsightProperties props,
                                  SpanReportingListener listener,
                                  long startMs) {
        if (span == null || span.isEmpty()) {
            return;
        }
        TraceSpan client = span.get();
        long duration = Math.max(0L, System.currentTimeMillis() - startMs);
        if (error != null) {
            client.finish("KAFKA_ERROR", error.getMessage() != null
                    ? error.getMessage()
                    : error.getClass().getSimpleName());
            report(listener, client);
            return;
        }
        if (!shouldReport(props, duration, false)) {
            return;
        }
        if (props != null
                && props.getKafkaSlowThresholdMs() > 0L
                && duration >= props.getKafkaSlowThresholdMs()) {
            client.addTag("messaging.kafka.slow", "true");
        }
        client.finish();
        report(listener, client);
    }

    /**
     * 发送方法返回后：同步异常已在外层结束；若结果是异步发送，等它完成再结束 Span。
     *
     * @param span     begin 返回的 Span
     * @param result   发送方法返回值
     * @param props    配置
     * @param listener 上报
     * @param startMs  开始毫秒
     */
    public static void finishAfterSend(Optional<TraceSpan> span,
                                       Object result,
                                       InsightProperties props,
                                       SpanReportingListener listener,
                                       long startMs) {
        if (result instanceof CompletionStage<?> stage) {
            stage.whenComplete((value, error) -> endPublish(span, error, props, listener, startMs));
            return;
        }
        endPublish(span, null, props, listener, startMs);
    }

    private static void report(SpanReportingListener listener, TraceSpan span) {
        if (listener != null && span != null) {
            listener.reportSpan(TraceSpan.snapshot(span));
        }
    }

    private static String truncate(String value) {
        if (value.length() <= TOPIC_MAX) {
            return value;
        }
        return value.substring(0, TOPIC_MAX) + "…";
    }
}
