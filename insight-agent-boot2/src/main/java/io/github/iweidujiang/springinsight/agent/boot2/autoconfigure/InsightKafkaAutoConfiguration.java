package io.github.iweidujiang.springinsight.agent.boot2.autoconfigure;

import io.github.iweidujiang.springinsight.agent.boot2.instrumentation.InsightKafkaListenerInterceptors;
import io.github.iweidujiang.springinsight.agent.boot2.instrumentation.InsightKafkaProxies;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(KafkaTemplate.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightKafkaAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(InsightKafkaAutoConfiguration.class);

    /**
     * @param properties 配置
     * @param listener   上报
     * @return 生产端包装；未开启时返回空处理器
     */
    @Bean
    public static BeanPostProcessor insightKafkaTracingPostProcessor(
            InsightBoot2Properties properties,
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
        private final InsightBoot2Properties properties;

        InsightKafkaTracingPostProcessor(SpanReportingListener listener, InsightBoot2Properties properties) {
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (bean instanceof AbstractKafkaListenerContainerFactory) {
                InsightKafkaListenerInterceptors.install(
                        (AbstractKafkaListenerContainerFactory<?, ?, ?>) bean, listener, properties);
                return bean;
            }
            if (bean instanceof DefaultKafkaProducerFactory) {
                InsightKafkaProxies.installHeaderInterceptor((DefaultKafkaProducerFactory<?, ?>) bean);
                return bean;
            }
            if (bean instanceof KafkaTemplate) {
                KafkaTemplate<?, ?> template = (KafkaTemplate<?, ?>) bean;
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
