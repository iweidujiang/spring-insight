package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.context.W3cTracePropagator;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * JDK HttpClient 出站：有上游链路时上报客户端调用，并写入追踪头。
 *
 * @author 苏渡苇
 * @since 2026-12-08
 */
@ExtendWith(MockitoExtension.class)
class InsightJdkHttpClientTest {

    @Mock
    private SpanReportingListener listener;

    @Mock
    private HttpClient delegate;

    private InsightBoot2Properties properties;
    private InsightJdkHttpClient client;

    @BeforeEach
    void setUp() {
        properties = new InsightBoot2Properties();
        properties.setEnabled(true);
        properties.setHttpTracingEnabled(true);
        properties.setHttpTracePropagationEnabled(true);
        client = new InsightJdkHttpClient(delegate, listener, properties);
        TraceContext.clear();
    }

    @AfterEach
    void tearDown() {
        TraceContext.clear();
    }

    @Test
    void noParent_doesNotReport() throws Exception {
        when(delegate.send(any(), any())).thenAnswer(invocation -> response(200));
        client.send(request(), HttpResponse.BodyHandlers.ofString());
        verify(listener, never()).reportSpan(any());
    }

    @Test
    void withParent_reportsClientAndInjectsTraceparent() throws Exception {
        TraceContext.startSpan("HTTP GET /order/ping-jdkhttp");
        AtomicReference<HttpRequest> sent = new AtomicReference<>();
        when(delegate.send(any(), any())).thenAnswer(invocation -> {
            sent.set(invocation.getArgument(0));
            return response(200);
        });

        HttpResponse<String> response = client.send(request(), HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals(1, TraceContext.getStackDepth());
        assertTrue(sent.get().headers().firstValue(W3cTracePropagator.TRACEPARENT_HEADER)
                .orElse("")
                .startsWith("00-"));
        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        TraceSpan span = captor.getValue();
        assertEquals("CLIENT", span.getSpanKind());
        assertEquals("JdkHttpClient", span.getComponent());
        assertEquals("GET", span.getTags().get("http.method"));
        assertEquals("200", span.getTags().get("http.status_code"));
        assertEquals("w3c", span.getTags().get("insight.propagation"));
        assertTrue(span.getOperationName().startsWith("GET "));
    }

    @Test
    void ioError_reportsAndRethrows() throws Exception {
        TraceContext.startSpan("HTTP GET /order/ping-jdkhttp");
        when(delegate.send(any(), any())).thenThrow(new IOException("down"));

        IOException error = assertThrows(IOException.class,
                () -> client.send(request(), HttpResponse.BodyHandlers.ofString()));
        assertEquals("down", error.getMessage());
        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        assertEquals("IO_ERROR", captor.getValue().getErrorCode());
        assertEquals(1, TraceContext.getStackDepth());
    }

    @Test
    void install_once() {
        HttpClient once = InsightJdkHttpClient.install(delegate, listener, properties);
        HttpClient twice = InsightJdkHttpClient.install(once, listener, properties);
        assertSame(once, twice);
        assertTrue(once instanceof InsightJdkHttpClient);
    }

    private static HttpRequest request() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:18082/product/price/1")).GET().build();
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> response(int status) {
        HttpResponse<String> response = mock(HttpResponse.class);
        lenient().when(response.statusCode()).thenReturn(status);
        return response;
    }
}
