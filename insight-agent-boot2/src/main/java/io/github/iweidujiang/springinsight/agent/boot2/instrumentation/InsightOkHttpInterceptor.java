package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.context.W3cTracePropagator;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.net.URI;
import java.util.Optional;

/**
 * OkHttp 出站调用。有上游链路且开启了 HTTP 追踪时记一条客户端调用，不压入调用栈。
 * 开启透传时写入 traceparent。
 *
 * @author 苏渡苇
 * @since 2026-12-08
 */
public class InsightOkHttpInterceptor implements Interceptor {

    private final SpanReportingListener spanReportingListener;
    private final InsightBoot2Properties InsightBoot2Properties;

    /**
     * @param spanReportingListener 上报
     * @param InsightBoot2Properties     配置
     */
    public InsightOkHttpInterceptor(SpanReportingListener spanReportingListener,
                                    InsightBoot2Properties InsightBoot2Properties) {
        this.spanReportingListener = spanReportingListener;
        this.InsightBoot2Properties = InsightBoot2Properties;
    }

    /**
     * 执行出站请求，并在有上游链路时上报。
     *
     * @param chain OkHttp 调用链
     * @return 下游响应
     * @throws IOException 网络失败
     */
    @Override
    public Response intercept(Chain chain) throws IOException {
        if (InsightBoot2Properties == null || !InsightBoot2Properties.isEnabled() || !InsightBoot2Properties.isHttpTracingEnabled()) {
            return chain.proceed(chain.request());
        }
        Optional<TraceSpan> parentOpt = TraceContext.currentSpan();
        if (!parentOpt.isPresent()) {
            return chain.proceed(chain.request());
        }

        TraceSpan parent = parentOpt.get();
        Request request = chain.request();
        URI uri = request.url().uri();
        String method = request.method() != null ? request.method() : "GET";
        String path = uri.getPath() != null && !uri.getPath().isEmpty() ? uri.getPath() : "/";
        String query = uri.getRawQuery();

        TraceSpan clientSpan = new TraceSpan(parent.getTraceId(), parent.getSpanId());
        clientSpan.setSampled(parent.isSampled());
        clientSpan.setSpanKind("CLIENT");
        clientSpan.setComponent("OkHttp");
        clientSpan.setOperationName(method + " " + InsightClientHttpRequestInterceptor.compactOp(uri));
        clientSpan.setRemoteService(InsightClientHttpRequestInterceptor.resolveRemoteService(uri));
        clientSpan.setRemoteEndpoint(path);
        clientSpan.addTag("http.method", method)
                .addTag("http.path", path)
                .addTag("http.query", query != null ? query : "");

        Request outbound = request;
        if (InsightBoot2Properties.isHttpTracePropagationEnabled()) {
            Request.Builder builder = request.newBuilder();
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

        try {
            Response response = chain.proceed(outbound);
            int status = response.code();
            clientSpan.addTag("http.status_code", String.valueOf(status));
            if (status >= 400) {
                clientSpan.finish("HTTP_" + status, "HTTP Status: " + status);
            } else {
                clientSpan.finish();
            }
            report(clientSpan);
            return response;
        } catch (IOException e) {
            clientSpan.finish("IO_ERROR", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            report(clientSpan);
            throw e;
        } catch (RuntimeException e) {
            clientSpan.finish("IO_ERROR", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            report(clientSpan);
            throw e;
        }
    }

    private void report(TraceSpan span) {
        if (spanReportingListener != null && span != null) {
            spanReportingListener.reportSpan(TraceSpan.snapshot(span));
        }
    }
}
