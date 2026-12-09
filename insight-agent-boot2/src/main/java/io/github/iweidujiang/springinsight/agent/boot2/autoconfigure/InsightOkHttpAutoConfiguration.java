package io.github.iweidujiang.springinsight.agent.boot2.autoconfigure;

import io.github.iweidujiang.springinsight.agent.boot2.instrumentation.InsightOkHttpSupport;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 有 OkHttp 且开启了 HTTP 追踪时，给容器中的客户端挂上出站调用。
 * 没有 OkHttp 时这个配置不会被导入。直接 {@code new OkHttpClient()} 且不交给容器的看不到。
 *
 * @author 苏渡苇
 * @since 2026-12-08
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(OkHttpClient.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightOkHttpAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(InsightOkHttpAutoConfiguration.class);

    /**
     * @param listener   上报
     * @param properties 配置
     * @return 客户端包装
     */
    @Bean
    public static BeanPostProcessor insightOkHttpClientPostProcessor(
            SpanReportingListener listener,
            InsightBoot2Properties properties) {
        if (!properties.isHttpTracingEnabled()) {
            return new BeanPostProcessor() {
            };
        }
        log.info("[HTTP] 已启用 OkHttp 出站追踪（客户端需由 Spring 容器创建）");
        return new InsightOkHttpClientPostProcessor(listener, properties);
    }

    private static final class InsightOkHttpClientPostProcessor implements BeanPostProcessor {
        private final SpanReportingListener listener;
        private final InsightBoot2Properties properties;

        InsightOkHttpClientPostProcessor(SpanReportingListener listener, InsightBoot2Properties properties) {
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (!(bean instanceof OkHttpClient)) {
                return bean;
            }
            OkHttpClient client = (OkHttpClient) bean;
            OkHttpClient wrapped = InsightOkHttpSupport.install(client, listener, properties);
            if (wrapped != client) {
                log.debug("[HTTP] 包装 OkHttpClient bean={}", beanName);
            }
            return wrapped;
        }
    }
}
