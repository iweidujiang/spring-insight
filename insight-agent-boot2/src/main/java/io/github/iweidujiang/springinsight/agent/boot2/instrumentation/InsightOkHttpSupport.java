package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;

/**
 * 给 Spring 容器里的 OkHttp 客户端挂上出站追踪。同一个客户端只挂一次。
 *
 * @author 苏渡苇
 * @since 2026-12-08
 */
public final class InsightOkHttpSupport {

    private InsightOkHttpSupport() {
    }

    /**
     * @param client   原始客户端
     * @param listener 上报
     * @param properties 配置
     * @return 已挂拦截器的客户端；已经挂过则返回原实例
     */
    public static OkHttpClient install(OkHttpClient client,
                                       SpanReportingListener listener,
                                       InsightBoot2Properties properties) {
        if (client == null) {
            return null;
        }
        for (Interceptor interceptor : client.interceptors()) {
            if (interceptor instanceof InsightOkHttpInterceptor) {
                return client;
            }
        }
        return client.newBuilder()
                .addInterceptor(new InsightOkHttpInterceptor(listener, properties))
                .build();
    }
}
