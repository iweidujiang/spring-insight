package io.github.iweidujiang.springinsight.agent.autoconfigure;

import io.github.iweidujiang.springinsight.agent.instrumentation.InsightJdkHttpClient;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.http.HttpClient;

/**
 * 有 JDK HttpClient 且开启了 HTTP 追踪时，给容器中的客户端挂上出站调用。
 * 没有这类客户端 Bean 时行为与现在一样。直接 {@code HttpClient.newHttpClient()} 且不交给容器的看不到。
 *
 * @author 苏渡苇
 * @since 2026-12-08
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(HttpClient.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
@ConditionalOnProperty(prefix = "spring.insight", name = "http-tracing-enabled", havingValue = "true", matchIfMissing = true)
public class InsightJdkHttpClientAutoConfiguration {

    /**
     * @param listener   上报
     * @param properties 配置
     * @return 客户端包装
     */
    @Bean
    public static BeanPostProcessor insightJdkHttpClientPostProcessor(
            SpanReportingListener listener,
            InsightProperties properties) {
        log.info("[HTTP] 已启用 JDK HttpClient 出站追踪（客户端需由 Spring 容器创建）");
        return new InsightJdkHttpClientPostProcessor(listener, properties);
    }

    private static final class InsightJdkHttpClientPostProcessor implements BeanPostProcessor {
        private final SpanReportingListener listener;
        private final InsightProperties properties;

        InsightJdkHttpClientPostProcessor(SpanReportingListener listener, InsightProperties properties) {
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (!(bean instanceof HttpClient client)) {
                return bean;
            }
            HttpClient wrapped = InsightJdkHttpClient.install(client, listener, properties);
            if (wrapped != client) {
                log.debug("[HTTP] 包装 JDK HttpClient bean={}", beanName);
            }
            return wrapped;
        }
    }
}
