package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.context.W3cTracePropagator;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.util.StringUtils;

import java.util.Optional;

/**
 * RabbitMQ 追踪辅助：生产端 CLIENT Span（不压栈）与消费端 CONSUMER Span（压栈 + 可选 traceparent 延续）。
 *
 * @author 苏渡苇
 * @since 2026-11-30
 */
public final class InsightRabbitSupport {

    private static final ThreadLocal<TraceSpan> CURRENT_PUBLISH = new ThreadLocal<TraceSpan>();
    private static final int ROUTING_KEY_MAX = 120;
    private static final int DEST_MAX = 120;

    private InsightRabbitSupport() {
    }

    /**
     * @return 当前发布中的 CLIENT Span（供 beforePublishPostProcessor 注入头）
     */
    public static TraceSpan currentPublishSpan() {
        return CURRENT_PUBLISH.get();
    }

    /**
     * 从 RabbitTemplate 发布方法参数解析 exchange / routingKey。
     *
     * @param args 方法参数
     * @return [exchange, routingKey]；缺省为空串
     */
    public static String[] resolveExchangeAndRoutingKey(Object[] args) {
        String exchange = "";
        String routingKey = "";
        if (args == null || args.length == 0) {
            return new String[]{exchange, routingKey};
        }
        if (args[0] instanceof String) {
            String first = (String) args[0];
            if (args.length > 1 && args[1] instanceof String) {
                String second = (String) args[1];
                exchange = first;
                routingKey = second;
            } else {
                routingKey = first;
            }
        }
        return new String[]{exchange, routingKey};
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
        long threshold = properties.getRabbitSlowThresholdMs();
        if (threshold <= 0L) {
            return true;
        }
        return durationMs >= threshold;
    }

    /**
     * 开始一次生产端 Span（无父 Span 或未开启追踪时返回 empty）。
     *
     * @param exchange   交换机
     * @param routingKey 路由键
     * @param props      配置
     * @return CLIENT Span
     */
    public static Optional<TraceSpan> beginPublish(String exchange, String routingKey, InsightBoot2Properties props) {
        if (props == null || !props.isEnabled() || !props.isRabbitTracingEnabled()) {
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
        span.setComponent("RABBITMQ");
        String ex = exchange == null ? "" : exchange.trim();
        String rk = routingKey == null ? "" : routingKey.trim();
        span.setOperationName(StringUtils.hasText(ex) ? "RABBIT PRODUCE " + ex : "RABBIT PRODUCE");
        span.setRemoteService(StringUtils.hasText(ex) ? ex : "rabbitmq");
        if (StringUtils.hasText(rk)) {
            span.setRemoteEndpoint(rk.length() > ROUTING_KEY_MAX ? rk.substring(0, ROUTING_KEY_MAX) + "…" : rk);
        }
        span.addTag("messaging.system", "rabbitmq");
        span.addTag("messaging.operation", "publish");
        if (StringUtils.hasText(ex)) {
            span.addTag("messaging.destination", ex);
        }
        if (StringUtils.hasText(rk)) {
            span.addTag("messaging.rabbitmq.routing_key", rk);
        }
        CURRENT_PUBLISH.set(span);
        return Optional.of(span);
    }

    /**
     * 向消息头写入 {@code traceparent}（需开启 http 透传）。
     *
     * @param message 消息
     * @param span    CLIENT Span
     * @param props   配置
     */
    public static void injectTraceparent(final Message message, final TraceSpan span, InsightBoot2Properties props) {
        if (message == null || span == null || props == null || !props.isHttpTracePropagationEnabled()) {
            return;
        }
        final MessageProperties mp = message.getMessageProperties();
        if (mp == null) {
            return;
        }
        boolean injected = W3cTracePropagator.inject(
                span.getTraceId(),
                span.getSpanId(),
                span.isSampled(),
                new W3cTracePropagator.HeaderSetter() {
                    @Override
                    public void set(String name, String value) {
                        mp.setHeader(name, value);
                    }
                });
        if (injected) {
            span.addTag("insight.propagation", "w3c");
        }
    }

    /**
     * 结束发布 Span 并按需上报。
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
        try {
            if (span == null || !span.isPresent()) {
                return;
            }
            TraceSpan client = span.get();
            long duration = Math.max(0L, System.currentTimeMillis() - startMs);
            if (error != null) {
                client.finish("RABBIT_ERROR", error.getMessage() != null
                        ? error.getMessage()
                        : error.getClass().getSimpleName());
                report(listener, client);
                return;
            }
            if (!shouldReport(props, duration, false)) {
                return;
            }
            if (props != null
                    && props.getRabbitSlowThresholdMs() > 0L
                    && duration >= props.getRabbitSlowThresholdMs()) {
                client.addTag("messaging.rabbitmq.slow", "true");
            }
            client.finish();
            report(listener, client);
        } finally {
            CURRENT_PUBLISH.remove();
        }
    }

    /**
     * 执行发布并按需上报 CLIENT Span。
     *
     * @param exchange   交换机
     * @param routingKey 路由键
     * @param props      配置
     * @param listener   上报
     * @param action     实际发布
     * @param <T>        返回类型
     * @return 调用结果
     * @throws Exception 透传
     */
    public static <T> T tracePublish(String exchange,
                                     String routingKey,
                                     InsightBoot2Properties props,
                                     SpanReportingListener listener,
                                     RabbitCallable<T> action) throws Exception {
        Optional<TraceSpan> span = beginPublish(exchange, routingKey, props);
        long start = System.currentTimeMillis();
        try {
            T result = action.call();
            endPublish(span, null, props, listener, start);
            return result;
        } catch (Exception e) {
            endPublish(span, e, props, listener, start);
            throw e;
        } catch (Throwable t) {
            endPublish(span, t, props, listener, start);
            if (t instanceof Error) {
                throw (Error) t;
            }
            throw new Exception(t);
        }
    }

    /**
     * 从入站消息解析消费目的地：优先队列名，其次 receivedExchange。
     *
     * @param message 入站消息
     * @return [destination, routingKey]；缺省为空串
     */
    public static String[] resolveConsumeDestination(Message message) {
        String destination = "";
        String routingKey = "";
        if (message == null) {
            return new String[]{destination, routingKey};
        }
        MessageProperties mp = message.getMessageProperties();
        if (mp == null) {
            return new String[]{destination, routingKey};
        }
        if (StringUtils.hasText(mp.getConsumerQueue())) {
            destination = mp.getConsumerQueue().trim();
        } else if (StringUtils.hasText(mp.getReceivedExchange())) {
            destination = mp.getReceivedExchange().trim();
        }
        if (StringUtils.hasText(mp.getReceivedRoutingKey())) {
            routingKey = mp.getReceivedRoutingKey().trim();
        }
        return new String[]{destination, routingKey};
    }

    /**
     * 从消息头读取字符串（兼容非 String 头值）。
     *
     * @param message 消息
     * @param name    头名
     * @return 头值；无则 null
     */
    public static String headerAsString(Message message, String name) {
        if (message == null || !StringUtils.hasText(name)) {
            return null;
        }
        MessageProperties mp = message.getMessageProperties();
        if (mp == null) {
            return null;
        }
        Object raw = mp.getHeader(name);
        if (raw == null) {
            return null;
        }
        String value = String.valueOf(raw).trim();
        return value.isEmpty() ? null : value;
    }

    /**
     * 开始消费端 Span：压入 Trace 栈；开启透传时从消息头延续上游 Trace。
     *
     * @param message 入站消息；可为 null
     * @param props   配置
     * @return CONSUMER Span；未开启时 empty
     */
    public static Optional<TraceSpan> beginConsume(final Message message, InsightBoot2Properties props) {
        if (props == null || !props.isEnabled() || !props.isRabbitTracingEnabled()) {
            return Optional.empty();
        }
        if (TraceContext.getStackDepth() > 0) {
            TraceContext.clear();
        }

        String remoteTraceId = null;
        String remoteParentSpanId = null;
        Boolean remoteSampled = null;
        if (props.isHttpTracePropagationEnabled() && message != null) {
            Optional<W3cTracePropagator.RemoteContext> remote = W3cTracePropagator.extract(
                    new W3cTracePropagator.HeaderGetter() {
                        @Override
                        public String get(String headerName) {
                            return headerAsString(message, headerName);
                        }
                    });
            if (remote.isPresent()) {
                W3cTracePropagator.RemoteContext ctx = remote.get();
                remoteTraceId = ctx.getTraceId();
                remoteParentSpanId = ctx.getParentSpanId();
                remoteSampled = Boolean.valueOf(ctx.isSampled());
            }
        }

        String[] dest = resolveConsumeDestination(message);
        String destination = dest[0];
        String routingKey = dest[1];
        String operation = StringUtils.hasText(destination)
                ? "RABBIT CONSUME " + truncate(destination, DEST_MAX)
                : "RABBIT CONSUME";

        TraceSpan span = TraceContext.startSpan(
                operation, remoteTraceId, remoteParentSpanId, remoteSampled, props.getSampleRate());
        span.setSpanKind("CONSUMER");
        span.setComponent("RABBITMQ");
        span.setRemoteService(StringUtils.hasText(destination) ? truncate(destination, DEST_MAX) : "rabbitmq");
        if (StringUtils.hasText(routingKey)) {
            span.setRemoteEndpoint(truncate(routingKey, ROUTING_KEY_MAX));
        }
        span.addTag("messaging.system", "rabbitmq");
        span.addTag("messaging.operation", "process");
        if (StringUtils.hasText(destination)) {
            span.addTag("messaging.destination", destination);
        }
        if (StringUtils.hasText(routingKey)) {
            span.addTag("messaging.rabbitmq.routing_key", routingKey);
        }
        if (remoteTraceId != null) {
            span.addTag("insight.propagation", "w3c");
        }
        return Optional.of(span);
    }

    /**
     * 结束消费端 Span：结束并上报，清理 Trace 栈。
     *
     * @param span     begin 返回的 Span；可为 empty
     * @param error    异常；成功为 null
     * @param listener 上报
     */
    public static void endConsume(Optional<TraceSpan> span,
                                  Throwable error,
                                  SpanReportingListener listener) {
        try {
            if (span == null || !span.isPresent()) {
                return;
            }
            TraceSpan consumer = span.get();
            if (error != null) {
                if (!consumer.isFinished()) {
                    consumer.finish("RABBIT_ERROR", error.getMessage() != null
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

    /**
     * 执行消费回调并按需上报 CONSUMER Span。
     *
     * @param message  入站消息
     * @param props    配置
     * @param listener 上报
     * @param action   实际消费
     * @param <T>      返回类型
     * @return 调用结果
     * @throws Exception 透传
     */
    public static <T> T traceConsume(Message message,
                                     InsightBoot2Properties props,
                                     SpanReportingListener listener,
                                     RabbitCallable<T> action) throws Exception {
        Optional<TraceSpan> span = beginConsume(message, props);
        try {
            T result = action.call();
            endConsume(span, null, listener);
            return result;
        } catch (Exception e) {
            endConsume(span, e, listener);
            throw e;
        } catch (Throwable t) {
            endConsume(span, t, listener);
            if (t instanceof Error) {
                throw (Error) t;
            }
            throw new Exception(t);
        }
    }

    private static void report(SpanReportingListener listener, TraceSpan span) {
        if (listener != null && span != null) {
            listener.reportSpan(TraceSpan.snapshot(span));
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        if (value.length() <= max) {
            return value;
        }
        return value.substring(0, max) + "…";
    }

    /**
     * 可抛受检异常的 Rabbit 发布 / 消费调用。
     *
     * @param <T> 返回类型
     */
    @FunctionalInterface
    public interface RabbitCallable<T> {
        /**
         * @return 调用结果
         * @throws Exception 发布或业务异常
         */
        T call() throws Exception;
    }
}