package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.context.W3cTracePropagator;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.Message;
import org.springframework.util.StringUtils;
import org.springframework.util.concurrent.ListenableFuture;
import org.springframework.util.concurrent.ListenableFutureCallback;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Kafka 追踪：生产端 CLIENT Span 不压栈；消费端 CONSUMER Span 压栈，作为监听方法里后续调用的父 Span。
 * <p>
 * 批量消费整批只打一个入口。只有本批每条记录都带 {@code traceparent} 且 Trace 相同才延续；
 * 有的没有头、或 Trace 不一致时新开一条，避免把无关消息挂到其中一条生产链路上。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026-12-06
 */
public final class InsightKafkaSupport {

    private static final ThreadLocal<TraceSpan> CURRENT_PUBLISH = new ThreadLocal<>();
    private static final ThreadLocal<InsightBoot2Properties> CURRENT_PROPS = new ThreadLocal<>();
    private static final ThreadLocal<ConsumeState> CURRENT_CONSUME = new ThreadLocal<>();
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
    public static InsightBoot2Properties currentProperties() {
        return CURRENT_PROPS.get();
    }

    /**
     * 清掉当前线程上的发送与消费上下文。
     */
    public static void clearCurrent() {
        CURRENT_PUBLISH.remove();
        CURRENT_PROPS.remove();
        CURRENT_CONSUME.remove();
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
        if (first instanceof String) {
            return (String) first;
        }
        if (first instanceof ProducerRecord) {
            String topic = ((ProducerRecord<?, ?>) first).topic();
            return topic == null ? "" : topic;
        }
        if (first instanceof Message && ((Message<?>) first).getHeaders() != null) {
            Object topic = ((Message<?>) first).getHeaders().get(KafkaHeaders.TOPIC);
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
    public static boolean shouldReport(InsightBoot2Properties properties, long durationMs, boolean error) {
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
    public static Optional<TraceSpan> beginPublish(String topic, InsightBoot2Properties props) {
        if (props == null || !props.isEnabled() || !props.isKafkaTracingEnabled()) {
            return Optional.empty();
        }
        Optional<TraceSpan> parentOpt = TraceContext.currentSpan();
        if (!parentOpt.isPresent()) {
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
    public static void injectTraceparent(ProducerRecord<?, ?> record, TraceSpan span, InsightBoot2Properties props) {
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
                                  InsightBoot2Properties props,
                                  SpanReportingListener listener,
                                  long startMs) {
        if (span == null || !span.isPresent()) {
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
                                       InsightBoot2Properties props,
                                       SpanReportingListener listener,
                                       long startMs) {
        if (result instanceof ListenableFuture) {
            final Optional<TraceSpan> publishing = span;
            @SuppressWarnings({"rawtypes", "unchecked"})
            ListenableFuture future = (ListenableFuture) result;
            future.addCallback(new ListenableFutureCallback() {
                @Override
                public void onFailure(Throwable error) {
                    endPublish(publishing, error, props, listener, startMs);
                }

                @Override
                public void onSuccess(Object value) {
                    endPublish(publishing, null, props, listener, startMs);
                }
            });
            return;
        }
        if (result instanceof CompletionStage) {
            ((CompletionStage<?>) result).whenComplete((value, error) ->
                    endPublish(span, error, props, listener, startMs));
            return;
        }
        endPublish(span, null, props, listener, startMs);
    }

    /**
     * 开始单条消费。无追踪或开关关闭时返回 empty，不改动已有 Trace 栈。
     *
     * @param record 入站记录
     * @param props  配置
     * @return CONSUMER Span
     */
    public static Optional<TraceSpan> beginConsume(ConsumerRecord<?, ?> record, InsightBoot2Properties props) {
        if (!consumeEnabled(props)) {
            return Optional.empty();
        }
        String topic = record == null || record.topic() == null ? "" : record.topic();
        RemotePick pick = RemotePick.none();
        if (props.isHttpTracePropagationEnabled() && record != null) {
            pick = pickFromHeader(header(record, W3cTracePropagator.TRACEPARENT_HEADER));
        }
        return openConsume(topic, 1, pick, props);
    }

    /**
     * 开始一批消费。整批一个入口 Span。
     *
     * @param records 入站批次
     * @param props   配置
     * @return CONSUMER Span
     */
    public static Optional<TraceSpan> beginConsumeBatch(ConsumerRecords<?, ?> records, InsightBoot2Properties props) {
        if (!consumeEnabled(props)) {
            return Optional.empty();
        }
        int size = records == null ? 0 : records.count();
        RemotePick pick = pickBatch(records, props);
        return openConsume(singleTopic(records), size, pick, props);
    }

    /**
     * 记下消费失败。真正上报留到 {@link #finishConsume(SpanReportingListener)}。
     *
     * @param error 监听方法抛出的异常
     */
    public static void noteConsumeFailure(Throwable error) {
        ConsumeState state = CURRENT_CONSUME.get();
        if (state != null && error != null && state.error == null) {
            state.error = error;
        }
    }

    /**
     * 结束当前消费 Span 并上报。没有进行中的消费时不做任何事。
     *
     * @param listener 上报
     */
    public static void finishConsume(SpanReportingListener listener) {
        ConsumeState state = CURRENT_CONSUME.get();
        if (state == null) {
            return;
        }
        CURRENT_CONSUME.remove();
        endConsume(state.span, state.error, listener);
    }

    /**
     * 结束消费 Span：成功和失败都上报，并清掉 Trace 栈。
     *
     * @param span     begin 返回的 Span
     * @param error    异常；成功为 null
     * @param listener 上报
     */
    public static void endConsume(Optional<TraceSpan> span, Throwable error, SpanReportingListener listener) {
        try {
            if (span == null || !span.isPresent()) {
                return;
            }
            TraceSpan consumer = span.get();
            if (error != null) {
                if (!consumer.isFinished()) {
                    consumer.finish("KAFKA_ERROR", error.getMessage() != null
                            ? error.getMessage()
                            : error.getClass().getSimpleName());
                }
            } else if (!consumer.isFinished()) {
                consumer.finish();
            }
            report(listener, consumer);
        } finally {
            TraceContext.clear();
        }
    }

    private static boolean consumeEnabled(InsightBoot2Properties props) {
        return props != null && props.isEnabled() && props.isKafkaTracingEnabled();
    }

    private static Optional<TraceSpan> openConsume(String topic, int batchSize, RemotePick pick, InsightBoot2Properties props) {
        if (TraceContext.getStackDepth() > 0) {
            TraceContext.clear();
        }
        String name = topic == null ? "" : topic.trim();
        String operation = StringUtils.hasText(name) ? "KAFKA CONSUME " + truncate(name) : "KAFKA CONSUME";
        TraceSpan span = TraceContext.startSpan(
                operation,
                pick.traceId,
                pick.parentSpanId,
                pick.sampled,
                props.getSampleRate());
        span.setSpanKind("CONSUMER");
        span.setComponent("KAFKA");
        span.setRemoteService(StringUtils.hasText(name) ? truncate(name) : "kafka");
        span.addTag("messaging.system", "kafka");
        span.addTag("messaging.operation", "process");
        if (StringUtils.hasText(name)) {
            span.addTag("messaging.destination", truncate(name));
        }
        if (batchSize > 1) {
            span.addTag("messaging.kafka.batch_size", Integer.toString(batchSize));
        }
        if (pick.batchTrace != null) {
            span.addTag("messaging.kafka.batch_trace", pick.batchTrace);
        }
        if (pick.traceId != null) {
            span.addTag("insight.propagation", "w3c");
        }
        Optional<TraceSpan> opened = Optional.of(span);
        CURRENT_CONSUME.set(new ConsumeState(opened));
        return opened;
    }

    private static RemotePick pickBatch(ConsumerRecords<?, ?> records, InsightBoot2Properties props) {
        if (records == null || records.isEmpty() || props == null || !props.isHttpTracePropagationEnabled()) {
            return RemotePick.batch("none");
        }
        String traceId = null;
        String parentSpanId = null;
        Boolean sampled = null;
        int withHeader = 0;
        for (ConsumerRecord<?, ?> record : records) {
            RemotePick one = pickFromHeader(header(record, W3cTracePropagator.TRACEPARENT_HEADER));
            if (one.traceId == null) {
                continue;
            }
            withHeader++;
            if (traceId == null) {
                traceId = one.traceId;
                parentSpanId = one.parentSpanId;
                sampled = one.sampled;
            } else if (!traceId.equals(one.traceId)) {
                return RemotePick.batch("mixed");
            }
        }
        if (withHeader == 0) {
            return RemotePick.batch("none");
        }
        if (withHeader != records.count()) {
            return RemotePick.batch("partial");
        }
        return RemotePick.continued(traceId, parentSpanId, sampled, "continued");
    }

    private static RemotePick pickFromHeader(String traceparent) {
        Optional<W3cTracePropagator.RemoteContext> remote = W3cTracePropagator.parseTraceparent(traceparent);
        if (!remote.isPresent()) {
            return RemotePick.none();
        }
        W3cTracePropagator.RemoteContext context = remote.get();
        return RemotePick.continued(
                context.getTraceId(), context.getParentSpanId(), Boolean.valueOf(context.isSampled()), null);
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        if (record == null || record.headers() == null || !StringUtils.hasText(name)) {
            return null;
        }
        Header header = record.headers().lastHeader(name);
        if (header == null || header.value() == null) {
            return null;
        }
        String value = new String(header.value(), StandardCharsets.UTF_8).trim();
        return value.isEmpty() ? null : value;
    }

    private static String singleTopic(ConsumerRecords<?, ?> records) {
        if (records == null || records.isEmpty()) {
            return "";
        }
        String topic = null;
        for (ConsumerRecord<?, ?> record : records) {
            if (record == null || !StringUtils.hasText(record.topic())) {
                continue;
            }
            if (topic == null) {
                topic = record.topic();
            } else if (!topic.equals(record.topic())) {
                return "";
            }
        }
        return topic == null ? "" : topic;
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

    private static final class ConsumeState {
        private final Optional<TraceSpan> span;
        private Throwable error;

        private ConsumeState(Optional<TraceSpan> span) {
            this.span = span;
        }
    }

    /**
     * 批量消费要不要延续上游 Trace。
     */
    private static final class RemotePick {
        private final String traceId;
        private final String parentSpanId;
        private final Boolean sampled;
        private final String batchTrace;

        private RemotePick(String traceId, String parentSpanId, Boolean sampled, String batchTrace) {
            this.traceId = traceId;
            this.parentSpanId = parentSpanId;
            this.sampled = sampled;
            this.batchTrace = batchTrace;
        }

        private static RemotePick none() {
            return new RemotePick(null, null, null, null);
        }

        private static RemotePick batch(String batchTrace) {
            return new RemotePick(null, null, null, batchTrace);
        }

        private static RemotePick continued(String traceId, String parentSpanId, Boolean sampled, String batchTrace) {
            return new RemotePick(traceId, parentSpanId, sampled, batchTrace);
        }
    }
}
