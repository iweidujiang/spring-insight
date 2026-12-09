package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.context.W3cTracePropagator;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * OkHttp 出站：有上游链路时上报客户端调用，并写入追踪头。
 *
 * @author 苏渡苇
 * @since 2026-12-08
 */
@ExtendWith(MockitoExtension.class)
class InsightOkHttpInterceptorTest {

    @Mock
    private SpanReportingListener listener;

    private InsightBoot2Properties properties;
    private InsightOkHttpInterceptor interceptor;

    @BeforeEach
    void setUp() {
        properties = new InsightBoot2Properties();
        properties.setEnabled(true);
        properties.setHttpTracingEnabled(true);
        properties.setHttpTracePropagationEnabled(true);
        interceptor = new InsightOkHttpInterceptor(listener, properties);
        TraceContext.clear();
    }

    @AfterEach
    void tearDown() {
        TraceContext.clear();
    }

    @Test
    void noParent_doesNotReport() throws IOException {
        Interceptor.Chain chain = chainOf(request());
        when(chain.proceed(any())).thenReturn(ok(request()));
        interceptor.intercept(chain);
        verify(listener, never()).reportSpan(any());
    }

    @Test
    void withParent_reportsClientAndInjectsTraceparent() throws IOException {
        TraceContext.startSpan("HTTP GET /order/ping-okhttp");
        AtomicReference<Request> sent = new AtomicReference<>();
        Interceptor.Chain chain = chainOf(request());
        when(chain.proceed(any())).thenAnswer(invocation -> {
            Request outbound = invocation.getArgument(0);
            sent.set(outbound);
            return ok(outbound);
        });

        Response response = interceptor.intercept(chain);

        assertEquals(200, response.code());
        assertEquals(1, TraceContext.getStackDepth());
        assertTrue(sent.get().header(W3cTracePropagator.TRACEPARENT_HEADER) != null
                && sent.get().header(W3cTracePropagator.TRACEPARENT_HEADER).startsWith("00-"));
        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        TraceSpan span = captor.getValue();
        assertEquals("CLIENT", span.getSpanKind());
        assertEquals("OkHttp", span.getComponent());
        assertEquals("GET", span.getTags().get("http.method"));
        assertEquals("200", span.getTags().get("http.status_code"));
        assertEquals("w3c", span.getTags().get("insight.propagation"));
        assertTrue(span.getOperationName().startsWith("GET "));
    }

    @Test
    void ioError_reportsAndRethrows() throws IOException {
        TraceContext.startSpan("HTTP GET /order/ping-okhttp");
        Interceptor.Chain chain = chainOf(request());
        when(chain.proceed(any())).thenThrow(new IOException("down"));

        IOException error = assertThrows(IOException.class, () -> interceptor.intercept(chain));
        assertEquals("down", error.getMessage());
        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        assertEquals("IO_ERROR", captor.getValue().getErrorCode());
        assertEquals(1, TraceContext.getStackDepth());
    }

    @Test
    void install_once() {
        OkHttpClient raw = new OkHttpClient();
        OkHttpClient once = InsightOkHttpSupport.install(raw, listener, properties);
        OkHttpClient twice = InsightOkHttpSupport.install(once, listener, properties);
        assertSame(once, twice);
        assertEquals(1, once.interceptors().size());
        assertTrue(once.interceptors().get(0) instanceof InsightOkHttpInterceptor);
    }

    private static Request request() {
        return new Request.Builder().url("http://127.0.0.1:18082/product/price/1").build();
    }

    private static Interceptor.Chain chainOf(Request request) {
        Interceptor.Chain chain = mock(Interceptor.Chain.class);
        when(chain.request()).thenReturn(request);
        return chain;
    }

    private static Response ok(Request request) {
        return new Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .build();
    }
}
