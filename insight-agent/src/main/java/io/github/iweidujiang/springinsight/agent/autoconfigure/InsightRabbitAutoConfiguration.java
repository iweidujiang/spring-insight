package io.github.iweidujiang.springinsight.agent.autoconfigure;

import io.github.iweidujiang.springinsight.agent.instrumentation.InsightRabbitProxies;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.config.AbstractRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * RabbitMQ 追踪：包装 {@link RabbitTemplate}（生产）并挂接 Listener 容器工厂 advice（消费）。
 * <p>
 * 开启条件：{@code spring.insight.rabbit-tracing-enabled=true}（默认关）。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026-11-28
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(RabbitTemplate.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightRabbitAutoConfiguration {

    /**
     * @param properties 配置
     * @param listener   上报
     * @return 生产 + 消费包装 BPP；未开启时返回 no-op
     */
    @Bean
    public static BeanPostProcessor insightRabbitTracingPostProcessor(
            InsightProperties properties,
            SpanReportingListener listener) {
        if (!properties.isRabbitTracingEnabled()) {
            return new BeanPostProcessor() {
            };
        }
        log.info("[Rabbit] 已启用 Rabbit 生产/消费追踪（慢发布阈值={}ms；消费入口始终尝试上报）",
                properties.getRabbitSlowThresholdMs());
        return new InsightRabbitTracingPostProcessor(listener, properties);
    }

    private static final class InsightRabbitTracingPostProcessor implements BeanPostProcessor {
        private final SpanReportingListener listener;
        private final InsightProperties properties;

        InsightRabbitTracingPostProcessor(SpanReportingListener listener, InsightProperties properties) {
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (bean instanceof RabbitTemplate template) {
                if (InsightRabbitProxies.isInsightWrapped(template)) {
                    return template;
                }
                log.debug("[Rabbit] 包装 RabbitTemplate bean={}", beanName);
                return InsightRabbitProxies.wrap(template, listener, properties);
            }
            if (bean instanceof AbstractRabbitListenerContainerFactory<?> factory) {
                if (InsightRabbitProxies.isConsumeAdviceInstalled(factory)) {
                    return bean;
                }
                log.debug("[Rabbit] 挂接消费 advice 到 Listener 容器工厂 bean={}", beanName);
                InsightRabbitProxies.installConsumeAdvice(factory, listener, properties);
            }
            return bean;
        }
    }
}
