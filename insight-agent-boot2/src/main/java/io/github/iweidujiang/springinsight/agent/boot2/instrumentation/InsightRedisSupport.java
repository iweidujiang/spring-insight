package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.ReactiveTraceHolder;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.context.ContextView;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Redis CLIENT Span 辅助：命令名、key 截断、慢阈值、上报（不压入 Trace 栈）。
 * <p>同步调用在本线程结束 Span；返回 {@link CompletionStage}（如 Lettuce 6 异步）时延后到完成回调，
 * 并在回调线程短暂恢复调用方 {@link TraceContext} 快照。响应式命令从订阅记到结束，字段与同步命令相同。</p>
 *
 * @since 2026-10-12
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
public final class InsightRedisSupport {

    private static final int KEY_MAX_LEN = 128;

    private InsightRedisSupport() {
    }

    /**
     * @param methodName RedisConnection 方法名（如 {@code hGet}）
     * @return 大写命令名（如 {@code HGET}）
     */
    public static String commandName(String methodName) {
        if (!StringUtils.hasText(methodName)) {
            return "UNKNOWN";
        }
        StringBuilder sb = new StringBuilder(methodName.length());
        for (int i = 0; i < methodName.length(); i++) {
            char c = methodName.charAt(i);
            sb.append(Character.toUpperCase(c));
        }
        return sb.toString();
    }

    /**
     * 从命令参数提取首个 key（String / byte[] / ByteBuffer / Collection 首元素）。
     * <p>读取 {@link ByteBuffer} 时不移动原缓冲区的读位置，避免把真正的命令参数读空。</p>
     *
     * @param args 方法参数
     * @return 截断后的 key；无法识别时为空串
     */
    public static String extractKey(Object[] args) {
        if (args == null || args.length == 0) {
            return "";
        }
        for (Object arg : args) {
            if (arg == null) {
                continue;
            }
            if (arg instanceof byte[]) {
                return truncateKey(new String((byte[]) arg, StandardCharsets.UTF_8));
            }
            if (arg instanceof ByteBuffer) {
                return truncateKey(readBuffer((ByteBuffer) arg));
            }
            if (arg instanceof String) {
                return truncateKey((String) arg);
            }
            if (arg instanceof Collection) {
                Collection<?> col = (Collection<?>) arg;
                if (!col.isEmpty()) {
                    Object first = col.iterator().next();
                    if (first instanceof byte[]) {
                        return truncateKey(new String((byte[]) first, StandardCharsets.UTF_8));
                    }
                    if (first instanceof ByteBuffer) {
                        return truncateKey(readBuffer((ByteBuffer) first));
                    }
                    if (first != null) {
                        return truncateKey(String.valueOf(first));
                    }
                }
            }
            if (arg instanceof byte[][]) {
                byte[][] keys = (byte[][]) arg;
                if (keys.length > 0 && keys[0] != null) {
                    return truncateKey(new String(keys[0], StandardCharsets.UTF_8));
                }
            }
        }
        return "";
    }

    /**
     * @param key 原始 key
     * @return 截断后的展示用 key
     */
    public static String truncateKey(String key) {
        if (key == null) {
            return "";
        }
        String compact = key.replaceAll("\\s+", " ").trim();
        if (compact.length() <= KEY_MAX_LEN) {
            return compact;
        }
        return compact.substring(0, KEY_MAX_LEN) + "…";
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
        long threshold = properties.getRedisSlowThresholdMs();
        if (threshold <= 0L) {
            return true;
        }
        return durationMs >= threshold;
    }

    /**
     * 从 RedisConnectionFactory（或 Lettuce/Jedis 实现）解析短 {@code remoteService}。
     * <p>优先反射 {@code getHostName}/{@code getPort}；失败则 {@code redis}。</p>
     *
     * @param factory 连接工厂，可为 null
     * @return remoteService
     */
    public static String resolveRemote(Object factory) {
        if (factory == null) {
            return "redis";
        }
        try {
            Method hostMethod = findNoArg(factory.getClass(), "getHostName", "getHost");
            Method portMethod = findNoArg(factory.getClass(), "getPort");
            if (hostMethod != null) {
                Object host = hostMethod.invoke(factory);
                if (host != null && StringUtils.hasText(String.valueOf(host))) {
                    String h = String.valueOf(host).trim();
                    if (isLoopback(h)) {
                        return "redis";
                    }
                    if (portMethod != null) {
                        Object port = portMethod.invoke(factory);
                        if (port instanceof Number && ((Number) port).intValue() > 0) {
                            return h + ":" + ((Number) port).intValue();
                        }
                    }
                    return h;
                }
            }
        } catch (Exception ignored) {
            // fall through
        }
        return "redis";
    }

    private static boolean isLoopback(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return "127.0.0.1".equals(h) || "localhost".equals(h) || "::1".equals(h) || "0:0:0:0:0:0:0:1".equals(h);
    }

    private static Method findNoArg(Class<?> type, String... names) {
        for (String name : names) {
            try {
                return type.getMethod(name);
            } catch (NoSuchMethodException ignored) {
                // try next
            }
        }
        Class<?> c = type.getSuperclass();
        while (c != null && c != Object.class) {
            for (String name : names) {
                try {
                    return c.getMethod(name);
                } catch (NoSuchMethodException ignored) {
                    // try next
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    /**
     * 执行 Redis 命令并按需上报 CLIENT Span（无父 Span 时直通、不上报）。
     * <p>若返回值为 {@link CompletionStage}，在完成时结束 Span，并在回调中恢复调用方 Trace 快照。</p>
     *
     * @param command  命令名
     * @param key      可选 key
     * @param remote   remoteService
     * @param props    配置
     * @param listener 上报
     * @param action   实际调用
     * @param <T>      返回类型
     * @return 调用结果
     * @throws Exception 透传
     */
    public static <T> T traceExecute(String command,
                                     String key,
                                     String remote,
                                     InsightBoot2Properties props,
                                     SpanReportingListener listener,
                                     RedisCallable<T> action) throws Exception {
        if (props == null || !props.isEnabled() || !props.isRedisTracingEnabled()) {
            return action.call();
        }
        Optional<TraceSpan> parentOpt = TraceContext.currentSpan();
        if (!parentOpt.isPresent()) {
            return action.call();
        }

        TraceSpan parent = parentOpt.get();
        String cmd = StringUtils.hasText(command) ? command : "UNKNOWN";
        TraceSpan span = new TraceSpan(parent.getTraceId(), parent.getSpanId());
        span.setSampled(parent.isSampled());
        span.setSpanKind("CLIENT");
        span.setComponent("REDIS");
        span.setOperationName("REDIS " + cmd);
        String remoteName = StringUtils.hasText(remote) ? remote : "redis";
        span.setRemoteService(remoteName);
        span.addTag("db.system", "redis");
        span.addTag("redis.command", cmd);
        if (StringUtils.hasText(key)) {
            span.addTag("redis.key", key);
            span.setRemoteEndpoint(key.length() > 120 ? key.substring(0, 120) + "…" : key);
        }

        final TraceContext.Snapshot callerSnapshot = TraceContext.capture();
        final long start = System.currentTimeMillis();
        try {
            T result = action.call();
            if (result instanceof CompletionStage) {
                @SuppressWarnings("unchecked")
                CompletionStage<Object> stage = (CompletionStage<Object>) result;
                @SuppressWarnings("unchecked")
                T deferred = (T) stage.whenComplete((ignored, error) ->
                        TraceContext.runWith(callerSnapshot, () ->
                                finishAsync(span, props, listener, start, error)));
                return deferred;
            }
            finishSync(span, props, listener, start, null);
            return result;
        } catch (Exception e) {
            finishSync(span, props, listener, start, e);
            throw e;
        }
    }

    /**
     * 同步结束并按需上报。
     *
     * @param span     CLIENT Span
     * @param props    配置
     * @param listener 上报
     * @param startMs  开始时间
     * @param error    异常；成功时为 null
     * @author 苏渡苇
     * @since 2026-10-21
     */
    private static void finishSync(TraceSpan span,
                                   InsightBoot2Properties props,
                                   SpanReportingListener listener,
                                   long startMs,
                                   Throwable error) {
        long duration = Math.max(0L, System.currentTimeMillis() - startMs);
        if (error != null) {
            span.finish("REDIS_ERROR", error.getMessage());
            report(listener, span);
            return;
        }
        if (!shouldReport(props, duration, false)) {
            return;
        }
        if (duration >= props.getRedisSlowThresholdMs() && props.getRedisSlowThresholdMs() > 0L) {
            span.addTag("redis.slow", "true");
        }
        span.finish();
        report(listener, span);
    }

    /**
     * 异步 CompletionStage 完成时结束 Span（在已恢复的 Trace 快照下执行）。
     *
     * @param span     CLIENT Span
     * @param props    配置
     * @param listener 上报
     * @param startMs  开始时间
     * @param error    异步失败原因
     * @author 苏渡苇
     * @since 2026-10-21
     */
    private static void finishAsync(TraceSpan span,
                                    InsightBoot2Properties props,
                                    SpanReportingListener listener,
                                    long startMs,
                                    Throwable error) {
        if (span.isFinished()) {
            return;
        }
        finishSync(span, props, listener, startMs, error);
    }

    private static void report(SpanReportingListener listener, TraceSpan span) {
        if (listener != null && span != null) {
            listener.reportSpan(TraceSpan.snapshot(span));
        }
    }

    /**
     * 响应式命令的返回值若是 {@link Mono} 或 {@link Flux}，改成从订阅记到结束。
     * 其它返回值原样交回。不把返回值写进 Span。
     *
     * @param command  命令名
     * @param key      已截断的 key
     * @param remote   对端
     * @param props    配置
     * @param listener 上报
     * @param result   命令方法的返回值
     * @return 可订阅的包装结果，或原返回值
     */
    public static Object traceReactiveResult(String command,
                                             String key,
                                             String remote,
                                             InsightBoot2Properties props,
                                             SpanReportingListener listener,
                                             Object result) {
        if (result instanceof Mono) {
            return decorateMono((Mono<?>) result, command, key, remote, props, listener);
        }
        if (result instanceof Flux) {
            return decorateFlux((Flux<?>) result, command, key, remote, props, listener);
        }
        return result;
    }

    /**
     * 读取缓冲区当前内容，不移动调用方的读位置。
     *
     * @param buffer 命令参数
     * @return 文本；空缓冲区为空串
     */
    private static String readBuffer(ByteBuffer buffer) {
        ByteBuffer view = buffer.asReadOnlyBuffer();
        byte[] bytes = new byte[view.remaining()];
        view.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * 订阅时再找当前链路：Reactor 上下文优先，没有则用线程上的链路。
     *
     * @param ctx 订阅时的上下文
     * @return 父 Span
     */
    private static Optional<TraceSpan> parentOf(ContextView ctx) {
        Optional<TraceSpan> fromReactor = ReactiveTraceHolder.current(ctx);
        if (fromReactor.isPresent()) {
            return fromReactor;
        }
        return TraceContext.currentSpan();
    }

    /**
     * @param source   原始 Mono
     * @param command  命令名
     * @param key      已截断的 key
     * @param remote   对端
     * @param props    配置
     * @param listener 上报
     * @return 订阅后才开始计时的 Mono
     */
    private static Mono<?> decorateMono(Mono<?> source,
                                        String command,
                                        String key,
                                        String remote,
                                        InsightBoot2Properties props,
                                        SpanReportingListener listener) {
        return Mono.deferContextual(ctx -> {
            Mono<Object> typed = source.cast(Object.class);
            Optional<TraceSpan> parent = parentOf(ctx);
            if (!parent.isPresent() || props == null || !props.isEnabled() || !props.isRedisTracingEnabled()) {
                return typed;
            }
            TraceSpan span = openClientSpan(parent.get(), command, key, remote);
            long start = System.currentTimeMillis();
            AtomicBoolean done = new AtomicBoolean();
            return typed
                    .doOnError(error -> finishOnce(done, span, props, listener, start, error))
                    .doOnSuccess(ignored -> finishOnce(done, span, props, listener, start, null))
                    .doOnCancel(() -> finishOnce(done, span, props, listener, start, null));
        });
    }

    /**
     * @param source   原始 Flux
     * @param command  命令名
     * @param key      已截断的 key
     * @param remote   对端
     * @param props    配置
     * @param listener 上报
     * @return 订阅后才开始计时的 Flux；元素本身不写入 Span
     */
    private static Flux<?> decorateFlux(Flux<?> source,
                                        String command,
                                        String key,
                                        String remote,
                                        InsightBoot2Properties props,
                                        SpanReportingListener listener) {
        return Flux.deferContextual(ctx -> {
            Flux<Object> typed = source.cast(Object.class);
            Optional<TraceSpan> parent = parentOf(ctx);
            if (!parent.isPresent() || props == null || !props.isEnabled() || !props.isRedisTracingEnabled()) {
                return typed;
            }
            TraceSpan span = openClientSpan(parent.get(), command, key, remote);
            long start = System.currentTimeMillis();
            AtomicBoolean done = new AtomicBoolean();
            return typed
                    .doOnError(error -> finishOnce(done, span, props, listener, start, error))
                    .doOnComplete(() -> finishOnce(done, span, props, listener, start, null))
                    .doOnCancel(() -> finishOnce(done, span, props, listener, start, null));
        });
    }

    /**
     * 按同步命令同一套字段建 CLIENT Span，不压入 Trace 栈。
     *
     * @param parent  当前链路
     * @param command 命令名
     * @param key     已截断的 key
     * @param remote  对端
     * @return 未结束的 Span
     */
    private static TraceSpan openClientSpan(TraceSpan parent, String command, String key, String remote) {
        String cmd = StringUtils.hasText(command) ? command : "UNKNOWN";
        TraceSpan span = new TraceSpan(parent.getTraceId(), parent.getSpanId());
        span.setSampled(parent.isSampled());
        span.setSpanKind("CLIENT");
        span.setComponent("REDIS");
        span.setOperationName("REDIS " + cmd);
        String remoteName = StringUtils.hasText(remote) ? remote : "redis";
        span.setRemoteService(remoteName);
        span.addTag("db.system", "redis");
        span.addTag("redis.command", cmd);
        if (StringUtils.hasText(key)) {
            span.addTag("redis.key", key);
            span.setRemoteEndpoint(key.length() > 120 ? key.substring(0, 120) + "…" : key);
        }
        return span;
    }

    /**
     * 结束信号可能重叠，只上报一次。
     */
    private static void finishOnce(AtomicBoolean done,
                                   TraceSpan span,
                                   InsightBoot2Properties props,
                                   SpanReportingListener listener,
                                   long startMs,
                                   Throwable error) {
        if (!done.compareAndSet(false, true)) {
            return;
        }
        finishSync(span, props, listener, startMs, error);
    }

    /**
     * 可抛受检异常的 Redis 调用。
     *
     * @param <T> 返回类型
     */
    @FunctionalInterface
    public interface RedisCallable<T> {
        /**
         * @return 调用结果
         * @throws Exception Redis 或业务异常
         */
        T call() throws Exception;
    }
}
