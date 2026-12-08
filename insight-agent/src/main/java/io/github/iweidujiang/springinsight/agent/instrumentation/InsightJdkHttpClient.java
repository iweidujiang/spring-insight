package io.github.iweidujiang.springinsight.agent.instrumentation;

import io.github.iweidujiang.springinsight.agent.autoconfigure.InsightProperties;
import io.github.iweidujiang.springinsight.agent.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.context.W3cTracePropagator;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * 包一层 JDK {@link HttpClient}。有上游链路且开启了 HTTP 追踪时记一条客户端调用，不压入调用栈。
 *
 * @author 苏渡苇
 * @since 2026-12-08
 */
public final class InsightJdkHttpClient extends HttpClient {

    private final HttpClient delegate;
    private final SpanReportingListener listener;
    private final InsightProperties properties;

    /**
     * @param delegate   原始客户端
     * @param listener   上报
     * @param properties 配置
     */
    public InsightJdkHttpClient(HttpClient delegate,
                                SpanReportingListener listener,
                                InsightProperties properties) {
        this.delegate = delegate;
        this.listener = listener;
        this.properties = properties;
    }

    /**
     * @param client     容器里的客户端
     * @param listener   上报
     * @param properties 配置
     * @return 已包过则原样返回
     */
    public static HttpClient install(HttpClient client,
                                     SpanReportingListener listener,
                                     InsightProperties properties) {
        if (client == null || client instanceof InsightJdkHttpClient) {
            return client;
        }
        return new InsightJdkHttpClient(client, listener, properties);
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler)
            throws IOException, InterruptedException {
        Prepared prepared = prepare(request);
        if (prepared.span == null) {
            return delegate.send(prepared.request, responseBodyHandler);
        }
        try {
            HttpResponse<T> response = delegate.send(prepared.request, responseBodyHandler);
            finish(prepared.span, response.statusCode(), null);
            return response;
        } catch (IOException | InterruptedException | RuntimeException e) {
            finish(prepared.span, -1, e);
            throw e;
        }
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                                                            HttpResponse.BodyHandler<T> responseBodyHandler) {
        return sendAsync(request, responseBodyHandler, null);
    }

    @Override
    public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                                                            HttpResponse.BodyHandler<T> responseBodyHandler,
                                                            HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
        Prepared prepared = prepare(request);
        CompletableFuture<HttpResponse<T>> future = pushPromiseHandler == null
                ? delegate.sendAsync(prepared.request, responseBodyHandler)
                : delegate.sendAsync(prepared.request, responseBodyHandler, pushPromiseHandler);
        if (prepared.span == null) {
            return future;
        }
        TraceSpan span = prepared.span;
        return future.whenComplete((response, error) ->
                finish(span, response == null ? -1 : response.statusCode(), error));
    }

    private Prepared prepare(HttpRequest request) {
        if (properties == null || !properties.isEnabled() || !properties.isHttpTracingEnabled()) {
            return new Prepared(request, null);
        }
        Optional<TraceSpan> parentOpt = TraceContext.currentSpan();
        if (parentOpt.isEmpty()) {
            return new Prepared(request, null);
        }
        TraceSpan parent = parentOpt.get();
        URI uri = request.uri();
        String method = request.method() != null ? request.method() : "GET";
        String path = uri.getPath() != null && !uri.getPath().isEmpty() ? uri.getPath() : "/";
        String query = uri.getRawQuery();

        TraceSpan clientSpan = new TraceSpan(parent.getTraceId(), parent.getSpanId());
        clientSpan.setSampled(parent.isSampled());
        clientSpan.setSpanKind("CLIENT");
        clientSpan.setComponent("JdkHttpClient");
        clientSpan.setOperationName(method + " " + InsightClientHttpRequestInterceptor.compactOp(uri));
        clientSpan.setRemoteService(InsightClientHttpRequestInterceptor.resolveRemoteService(uri));
        clientSpan.setRemoteEndpoint(path);
        clientSpan.addTag("http.method", method)
                .addTag("http.path", path)
                .addTag("http.query", query != null ? query : "");

        HttpRequest outbound = request;
        if (properties.isHttpTracePropagationEnabled()) {
            HttpRequest.Builder builder = HttpRequest.newBuilder(request, (name, value) -> true);
            boolean injected = W3cTracePropagator.inject(
                    clientSpan.getTraceId(),
                    clientSpan.getSpanId(),
                    clientSpan.isSampled(),
                    builder::header);
            if (injected) {
                clientSpan.addTag("insight.propagation", "w3c");
                outbound = builder.build();
            }
        }
        return new Prepared(outbound, clientSpan);
    }

    private void finish(TraceSpan span, int status, Throwable error) {
        if (span == null || listener == null) {
            return;
        }
        if (error != null) {
            String message = error.getMessage() != null ? error.getMessage() : error.getClass().getSimpleName();
            span.finish("IO_ERROR", message);
        } else if (status >= 400) {
            span.addTag("http.status_code", String.valueOf(status));
            span.finish("HTTP_" + status, "HTTP Status: " + status);
        } else {
            if (status >= 0) {
                span.addTag("http.status_code", String.valueOf(status));
            }
            span.finish();
        }
        listener.reportSpan(TraceSpan.snapshot(span));
    }

    @Override
    public Optional<CookieHandler> cookieHandler() {
        return delegate.cookieHandler();
    }

    @Override
    public Optional<Duration> connectTimeout() {
        return delegate.connectTimeout();
    }

    @Override
    public Redirect followRedirects() {
        return delegate.followRedirects();
    }

    @Override
    public Optional<ProxySelector> proxy() {
        return delegate.proxy();
    }

    @Override
    public SSLContext sslContext() {
        return delegate.sslContext();
    }

    @Override
    public SSLParameters sslParameters() {
        return delegate.sslParameters();
    }

    @Override
    public Optional<Authenticator> authenticator() {
        return delegate.authenticator();
    }

    @Override
    public Version version() {
        return delegate.version();
    }

    @Override
    public Optional<Executor> executor() {
        return delegate.executor();
    }

    private record Prepared(HttpRequest request, TraceSpan span) {
    }
}
