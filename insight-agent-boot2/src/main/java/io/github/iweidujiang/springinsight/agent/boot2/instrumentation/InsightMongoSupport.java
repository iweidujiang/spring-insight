package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.springframework.util.StringUtils;

import java.util.Locale;
import java.util.Optional;

/**
 * Mongo 同步 CLIENT Span：集合、动作、慢阈值。不把文档或查询条件写进 Span。
 *
 * @author 苏渡苇
 * @since 2026-12-17
 */
public final class InsightMongoSupport {

    private InsightMongoSupport() {
    }

    /**
     * 成功调用是否达到慢阈值；出错始终上报。
     *
     * @param properties 配置
     * @param durationMs 耗时
     * @param error      是否异常结束
     * @return 是否应上报
     */
    public static boolean shouldReport(InsightBoot2Properties properties, long durationMs, boolean error) {
        if (error) {
            return true;
        }
        long threshold = properties.getMongoSlowThresholdMs();
        if (threshold <= 0L) {
            return true;
        }
        return durationMs >= threshold;
    }

    /**
     * 执行一次同步调用并按需上报。无父 Span 时直通、不上报，也不压入 Trace 栈。
     *
     * @param operation  动作，如 {@code find}、{@code insertOne}
     * @param database   库名，可空
     * @param collection 集合名，可空
     * @param remote     远端
     * @param props      配置
     * @param listener   上报
     * @param action     实际调用
     * @param <T>        返回类型
     * @return 调用结果
     * @throws Exception 透传
     */
    public static <T> T traceExecute(String operation,
                                     String database,
                                     String collection,
                                     String remote,
                                     InsightBoot2Properties props,
                                     SpanReportingListener listener,
                                     MongoCallable<T> action) throws Exception {
        if (props == null || !props.isEnabled() || !props.isMongoTracingEnabled()) {
            return action.call();
        }
        Optional<TraceSpan> parentOpt = TraceContext.currentSpan();
        if (!parentOpt.isPresent()) {
            return action.call();
        }

        TraceSpan parent = parentOpt.get();
        TraceSpan span = openClientSpan(parent, operation, database, collection, remote);
        long start = System.currentTimeMillis();
        try {
            T result = action.call();
            finishClientSpan(span, props, listener, start, null);
            return result;
        } catch (Exception e) {
            finishClientSpan(span, props, listener, start, e);
            throw e;
        }
    }

    /**
     * 在已有父 Span 上打开一条 Mongo 子 Span，不压入调用栈。响应式在订阅时调用。
     *
     * @param parent     父 Span
     * @param operation  动作
     * @param database   库名，可空
     * @param collection 集合名，可空
     * @param remote     远端
     * @return 尚未结束的子 Span
     */
    public static TraceSpan openClientSpan(TraceSpan parent,
                                           String operation,
                                           String database,
                                           String collection,
                                           String remote) {
        String actionName = StringUtils.hasText(operation) ? operation : "unknown";
        TraceSpan span = new TraceSpan(parent.getTraceId(), parent.getSpanId());
        span.setSampled(parent.isSampled());
        span.setSpanKind("CLIENT");
        span.setComponent("MONGODB");
        String collectionName = StringUtils.hasText(collection) ? collection.trim() : "";
        span.setOperationName(collectionName.isEmpty()
                ? "MONGODB " + actionName
                : "MONGODB " + actionName + " " + collectionName);
        span.setRemoteService(StringUtils.hasText(remote) ? remote : "mongodb");
        span.addTag("db.system", "mongodb");
        span.addTag("db.operation", actionName);
        if (StringUtils.hasText(database)) {
            span.addTag("db.name", database.trim());
        }
        if (!collectionName.isEmpty()) {
            span.addTag("db.collection", collectionName);
        }
        return span;
    }

    /**
     * 结束并按慢阈值上报。出错始终上报。
     *
     * @param span     子 Span
     * @param props    配置
     * @param listener 上报
     * @param startMs  开始时间
     * @param error    失败原因；成功为 null
     */
    public static void finishClientSpan(TraceSpan span,
                                        InsightBoot2Properties props,
                                        SpanReportingListener listener,
                                        long startMs,
                                        Throwable error) {
        if (span == null || span.isFinished()) {
            return;
        }
        long duration = Math.max(0L, System.currentTimeMillis() - startMs);
        if (error != null) {
            span.finish("MONGODB_ERROR", error.getMessage());
            report(listener, span);
            return;
        }
        if (!shouldReport(props, duration, false)) {
            return;
        }
        if (duration >= props.getMongoSlowThresholdMs() && props.getMongoSlowThresholdMs() > 0L) {
            span.addTag("db.slow", "true");
        }
        span.finish();
        report(listener, span);
    }

    /**
     * 主机是否本机。本机地址在链路上记成 mongodb，避免把 127.0.0.1 当成依赖名。
     *
     * @param host 主机名
     * @return 本机时为 true
     */
    public static boolean isLoopback(String host) {
        if (!StringUtils.hasText(host)) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h);
    }

    private static void report(SpanReportingListener listener, TraceSpan span) {
        if (listener != null && span != null) {
            listener.reportSpan(TraceSpan.snapshot(span));
        }
    }

    /**
     * 可抛受检异常的 Mongo 调用。
     *
     * @param <T> 返回类型
     */
    @FunctionalInterface
    public interface MongoCallable<T> {
        /**
         * @return 调用结果
         * @throws Exception 驱动或业务异常
         */
        T call() throws Exception;
    }
}
