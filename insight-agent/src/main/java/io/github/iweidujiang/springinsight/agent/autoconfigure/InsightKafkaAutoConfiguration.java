package io.github.iweidujiang.springinsight.agent.autoconfigure;

import io.github.iweidujiang.springinsight.agent.instrumentation.InsightKafkaListenerInterceptors;
import io.github.iweidujiang.springinsight.agent.instrumentation.InsightKafkaProxies;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.AbstractKafkaListenerContainerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * Kafka 追踪：包装 {@link KafkaTemplate}，并向监听容器工厂挂消费拦截器。
 * <p>
 * 开启条件：{@code spring.insight.kafka-tracing-enabled=true}（默认关）。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026-12-06
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(KafkaTemplate.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightKafkaAutoConfiguration {

    /**
     * @param properties 配置
     * @param listener   上报
     * @return 生产端包装；未开启时返回空处理器
     */
    @Bean
    public static BeanPostProcessor insightKafkaTracingPostProcessor(
            InsightProperties properties,
            SpanReportingListener listener) {
        if (!properties.isKafkaTracingEnabled()) {
            return new BeanPostProcessor() {
            };
        }
        log.info("[Kafka] 已启用 Kafka 生产/消费追踪（慢发送阈值={}ms；消费入口始终尝试上报）",
                properties.getKafkaSlowThresholdMs());
        return new InsightKafkaTracingPostProcessor(listener, properties);
    }

    private static final class InsightKafkaTracingPostProcessor implements BeanPostProcessor {
        private final SpanReportingListener listener;
        private final InsightProperties properties;

        InsightKafkaTracingPostProcessor(SpanReportingListener listener, InsightProperties properties) {
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (bean instanceof AbstractKafkaListenerContainerFactory<?, ?, ?> factory) {
                InsightKafkaListenerInterceptors.install(factory, listener, properties);
                return bean;
            }
            if (bean instanceof DefaultKafkaProducerFactory<?, ?> factory) {
                InsightKafkaProxies.installHeaderInterceptor(factory);
                return bean;
            }
            if (bean instanceof KafkaTemplate<?, ?> template) {
                if (InsightKafkaProxies.isInsightWrapped(template)) {
                    return template;
                }
                log.debug("[Kafka] 包装 KafkaTemplate bean={}", beanName);
                return InsightKafkaProxies.wrap(template, listener, properties);
            }
            return bean;
        }
    }
}
