package io.github.iweidujiang.springinsight.agent.instrumentation;

import io.github.iweidujiang.springinsight.agent.autoconfigure.InsightProperties;
import io.github.iweidujiang.springinsight.agent.context.ReactiveTraceHolder;
import io.github.iweidujiang.springinsight.agent.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.ReactiveRedisConnection;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.connection.ReactiveStringCommands;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RedisConnectionFactory / JedisPool 代理：同步命令上报；响应式命令在订阅后上报；Lettuce 异步 CompletionStage 延后结束。
 *
 * @since 2026-10-12
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
@ExtendWith(MockitoExtension.class)
class InsightRedisProxiesTest {

    @Mock
    private SpanReportingListener listener;

    private InsightProperties properties;

    @BeforeEach
    void setUp() {
        properties = new InsightProperties();
        properties.setEnabled(true);
        properties.setRedisTracingEnabled(true);
        properties.setRedisSlowThresholdMs(0L);
        TraceContext.clear();
    }

    @AfterEach
    void tearDown() {
        TraceContext.clear();
    }

    @Test
    void getConnectionGet_reportsClientSpan() {
        RedisConnectionFactory rawFactory = mock(RedisConnectionFactory.class, "cache.internal");
        RedisConnection rawConn = mock(RedisConnection.class);
        when(rawFactory.getConnection()).thenReturn(rawConn);
        when(rawConn.get("user:1".getBytes())).thenReturn("v".getBytes());

        TraceContext.startSpan("HTTP GET /orders");
        Object wrappedFactory = InsightRedisProxies.wrapFactory(rawFactory, listener, properties);
        assertTrue(wrappedFactory instanceof RedisConnectionFactory);
        RedisConnection wrapped = ((RedisConnectionFactory) wrappedFactory).getConnection();
        byte[] value = wrapped.get("user:1".getBytes());
        assertEquals("v", new String(value));

        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        TraceSpan span = captor.getValue();
        assertEquals("CLIENT", span.getSpanKind());
        assertEquals("REDIS", span.getComponent());
        assertEquals("REDIS GET", span.getOperationName());
        assertEquals("user:1", span.getTags().get("redis.key"));
        assertEquals(1, TraceContext.getStackDepth());
        verify(rawConn).get("user:1".getBytes());
    }

    @Test
    void close_skipsTrace() {
        RedisConnection raw = mock(RedisConnection.class);
        TraceContext.startSpan("HTTP GET /x");
        RedisConnection wrapped = InsightRedisProxies.wrapConnection(raw, listener, properties, "redis");
        wrapped.close();
        verify(raw).close();
        verify(listener, never()).reportSpan(org.mockito.ArgumentMatchers.any());
    }

    /**
     * Lettuce 同步路径：工厂同时实现 Reactive 接口时，同步 get 仍上报；未订阅的响应式连接不上报。
     */
    @Test
    void lettuceSyncApi_reportsClientSpan_andWrapsReactiveConnection() {
        LettuceLikeFactory rawFactory = mock(LettuceLikeFactory.class);
        RedisConnection rawConn = mock(RedisConnection.class);
        ReactiveRedisConnection reactiveConn = mock(ReactiveRedisConnection.class);
        when(rawFactory.getConnection()).thenReturn(rawConn);
        when(rawFactory.getReactiveConnection()).thenReturn(reactiveConn);
        when(rawConn.get("cache:1".getBytes())).thenReturn("ok".getBytes());

        TraceContext.startSpan("HTTP GET /lettuce");
        Object wrappedFactory = InsightRedisProxies.wrapFactory(rawFactory, listener, properties);
        assertInstanceOf(RedisConnectionFactory.class, wrappedFactory);
        assertInstanceOf(ReactiveRedisConnectionFactory.class, wrappedFactory);

        ReactiveRedisConnection wrappedReactive =
                ((ReactiveRedisConnectionFactory) wrappedFactory).getReactiveConnection();
        assertNotSame(reactiveConn, wrappedReactive);
        assertTrue(InsightRedisProxies.isInsightWrapped(wrappedReactive));

        RedisConnection wrapped = ((RedisConnectionFactory) wrappedFactory).getConnection();
        assertEquals("ok", new String(wrapped.get("cache:1".getBytes())));

        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        assertEquals("REDIS GET", captor.getValue().getOperationName());
        assertEquals("cache:1", captor.getValue().getTags().get("redis.key"));
        verify(listener, org.mockito.Mockito.times(1)).reportSpan(org.mockito.ArgumentMatchers.any());
    }

    /**
     * Lettuce 6 异步：原生 async 命令返回 CompletionStage 时，Span 在完成回调中结束且 Trace 快照可恢复。
     */
    @Test
    void lettuceAsyncApi_defersSpanUntilCompletionStageDone() throws Exception {
        LettuceNative nativeConn = mock(LettuceNative.class);
        LettuceAsyncCommands asyncCmds = mock(LettuceAsyncCommands.class);
        when(nativeConn.async()).thenReturn(asyncCmds);
        CompletableFuture<String> future = new CompletableFuture<>();
        when(asyncCmds.get("async:key")).thenReturn(future);

        RedisConnection rawConn = mock(RedisConnection.class);
        when(rawConn.getNativeConnection()).thenReturn(nativeConn);

        TraceContext.startSpan("HTTP GET /async");
        RedisConnection wrapped = InsightRedisProxies.wrapConnection(rawConn, listener, properties, "redis");
        Object wrappedNative = wrapped.getNativeConnection();
        assertTrue(Proxy.isProxyClass(wrappedNative.getClass()));
        assertTrue(InsightRedisProxies.isInsightWrapped(wrappedNative));

        Method asyncMethod = wrappedNative.getClass().getMethod("async");
        Object wrappedAsync = asyncMethod.invoke(wrappedNative);
        Method getMethod = wrappedAsync.getClass().getMethod("get", String.class);
        @SuppressWarnings("unchecked")
        CompletionStage<String> stage = (CompletionStage<String>) getMethod.invoke(wrappedAsync, "async:key");

        verify(listener, never()).reportSpan(org.mockito.ArgumentMatchers.any());

        future.complete("value");
        assertEquals("value", stage.toCompletableFuture().get(2, TimeUnit.SECONDS));

        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        TraceSpan span = captor.getValue();
        assertEquals("REDIS GET", span.getOperationName());
        assertEquals("async:key", span.getTags().get("redis.key"));
        assertEquals(1, TraceContext.getStackDepth());
    }

    /**
     * Spring Data 响应式 get：订阅后记 REDIS GET 和 key，不记返回值；线程切走后仍接当前链路。
     */
    @Test
    void reactiveGet_reportsCommandAndKeyWithoutValue() {
        ReactiveRedisConnection raw = mock(ReactiveRedisConnection.class);
        ReactiveStringCommands strings = mock(ReactiveStringCommands.class);
        when(raw.stringCommands()).thenReturn(strings);
        ByteBuffer key = ByteBuffer.wrap("order:1".getBytes(StandardCharsets.UTF_8));
        int remaining = key.remaining();
        when(strings.get(org.mockito.ArgumentMatchers.any(ByteBuffer.class))).thenReturn(Mono.just(ByteBuffer.wrap("secret-value".getBytes(StandardCharsets.UTF_8))));

        LettuceLikeFactory rawFactory = mock(LettuceLikeFactory.class);
        when(rawFactory.getReactiveConnection()).thenReturn(raw);
        TraceSpan parent = TraceContext.startSpan("HTTP GET /cache");
        Object wrappedFactory = InsightRedisProxies.wrapFactory(rawFactory, listener, properties);
        ReactiveRedisConnection wrapped =
                ((ReactiveRedisConnectionFactory) wrappedFactory).getReactiveConnection();

        Mono<ByteBuffer> pending = wrapped.stringCommands().get(key);
        verify(listener, never()).reportSpan(any());
        assertEquals(remaining, key.remaining());

        Context ctx = ReactiveTraceHolder.write(Context.empty(), parent);
        TraceContext.clear();
        pending.contextWrite(ctx).subscribe();

        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        TraceSpan span = captor.getValue();
        assertEquals("REDIS GET", span.getOperationName());
        assertEquals("GET", span.getTags().get("redis.command"));
        assertEquals("order:1", span.getTags().get("redis.key"));
        assertEquals(parent.getTraceId(), span.getTraceId());
        assertEquals("REDIS", span.getComponent());
        assertFalse(spanText(span).contains("secret-value"));
        assertEquals(0, TraceContext.getStackDepth());
    }

    /**
     * 响应式命令出错总会留下；快成功在慢阈值之上才上报。
     */
    @Test
    void reactiveGet_errorAlwaysReported_fastSuccessSkipped() {
        ReactiveRedisConnection raw = mock(ReactiveRedisConnection.class);
        ReactiveStringCommands strings = mock(ReactiveStringCommands.class);
        when(raw.stringCommands()).thenReturn(strings);
        when(strings.get(org.mockito.ArgumentMatchers.any(ByteBuffer.class))).thenReturn(Mono.error(new RuntimeException("boom")));
        ByteBuffer key = ByteBuffer.wrap("order:err".getBytes(StandardCharsets.UTF_8));

        LettuceLikeFactory rawFactory = mock(LettuceLikeFactory.class);
        when(rawFactory.getReactiveConnection()).thenReturn(raw);
        properties.setRedisSlowThresholdMs(500L);
        TraceContext.startSpan("HTTP GET /cache");
        ReactiveRedisConnection wrapped = ((ReactiveRedisConnectionFactory) InsightRedisProxies
                .wrapFactory(rawFactory, listener, properties)).getReactiveConnection();
        try {
            wrapped.stringCommands().get(key).block();
        } catch (RuntimeException expected) {
            assertEquals("boom", expected.getMessage());
        }

        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        assertEquals("REDIS_ERROR", captor.getValue().getErrorCode());
        assertEquals("order:err", captor.getValue().getTags().get("redis.key"));

        when(strings.get(org.mockito.ArgumentMatchers.any(ByteBuffer.class))).thenReturn(Mono.just(ByteBuffer.wrap("ok".getBytes(StandardCharsets.UTF_8))));
        wrapped.stringCommands().get(key).block();
        verify(listener, org.mockito.Mockito.times(1)).reportSpan(any());
    }

    /**
     * Lettuce 原生 reactive()：订阅完成后才上报，返回值不进 Span。
     */
    @Test
    void lettuceReactiveApi_reportsOnSubscribe() throws Exception {
        LettuceNative nativeConn = mock(LettuceNative.class);
        LettuceReactiveCommands reactive = mock(LettuceReactiveCommands.class);
        when(nativeConn.reactive()).thenReturn(reactive);
        when(reactive.get("rk")).thenReturn(Mono.just("secret-value"));
        RedisConnection rawConn = mock(RedisConnection.class);
        when(rawConn.getNativeConnection()).thenReturn(nativeConn);

        TraceContext.startSpan("HTTP GET /reactive");
        RedisConnection wrapped = InsightRedisProxies.wrapConnection(rawConn, listener, properties, "redis");
        Object wrappedNative = wrapped.getNativeConnection();
        Object wrappedReactive = wrappedNative.getClass().getMethod("reactive").invoke(wrappedNative);
        Method getMethod = wrappedReactive.getClass().getMethod("get", String.class);
        Mono<?> mono = (Mono<?>) getMethod.invoke(wrappedReactive, "rk");
        verify(listener, never()).reportSpan(any());
        mono.subscribe();

        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        TraceSpan span = captor.getValue();
        assertEquals("REDIS GET", span.getOperationName());
        assertEquals("rk", span.getTags().get("redis.key"));
        assertFalse(spanText(span).contains("secret-value"));
    }

    /**
     * 把命令、标签和错误信息拼起来，确认返回值没有被记进去。
     *
     * @param span 已上报的 Span
     * @return 可搜索的文本
     */
    private static String spanText(TraceSpan span) {
        StringBuilder text = new StringBuilder();
        if (span.getOperationName() != null) {
            text.append(span.getOperationName());
        }
        if (span.getErrorMessage() != null) {
            text.append(span.getErrorMessage());
        }
        if (span.getTags() != null) {
            text.append(span.getTags());
        }
        return text.toString();
    }

    /**
     * Jedis 连接池：getResource 返回包装连接；基本 get 上报；close 归还后代理标记关闭。
     */
    @Test
    void jedisPool_getResource_tracesBasicOps_andCleansOnClose() {
        JedisPool pool = mock(JedisPool.class);
        Jedis jedis = mock(Jedis.class);
        when(pool.getResource()).thenReturn(jedis);
        when(jedis.get("user:1")).thenReturn("v");

        TraceContext.startSpan("HTTP GET /jedis");
        Object wrappedPool = InsightRedisProxies.wrapJedisPool(pool, listener, properties);
        assertTrue(InsightRedisProxies.isInsightWrapped(wrappedPool));
        assertInstanceOf(JedisPool.class, wrappedPool);

        Jedis resource = ((JedisPool) wrappedPool).getResource();
        assertTrue(InsightRedisProxies.isInsightWrapped(resource));
        assertInstanceOf(Jedis.class, resource);
        assertEquals("v", resource.get("user:1"));

        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        assertEquals("REDIS GET", captor.getValue().getOperationName());
        assertEquals("user:1", captor.getValue().getTags().get("redis.key"));

        resource.close();
        verify(jedis).close();

        // 归还后再次命令仍转发，但已标记 closed（不再上报）
        when(jedis.get("user:2")).thenReturn("x");
        assertEquals("x", resource.get("user:2"));
        verify(listener, org.mockito.Mockito.times(1)).reportSpan(org.mockito.ArgumentMatchers.any());
    }

    /** 模拟 LettuceConnectionFactory：同步 + Reactive 双接口。 */
    interface LettuceLikeFactory extends RedisConnectionFactory, ReactiveRedisConnectionFactory {
    }

    /** 模拟 Lettuce StatefulRedisConnection。 */
    interface LettuceNative {
        LettuceAsyncCommands async();

        LettuceReactiveCommands reactive();
    }

    /** 模拟 Lettuce RedisAsyncCommands（返回 CompletionStage）。 */
    interface LettuceAsyncCommands {
        CompletionStage<String> get(String key);
    }

    /** 模拟 Lettuce RedisReactiveCommands（返回 Mono）。 */
    interface LettuceReactiveCommands {
        Mono<String> get(String key);
    }
}
