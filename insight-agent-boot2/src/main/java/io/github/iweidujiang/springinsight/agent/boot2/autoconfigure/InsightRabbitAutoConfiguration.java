package io.github.iweidujiang.springinsight.agent.boot2.autoconfigure;

import io.github.iweidujiang.springinsight.agent.boot2.instrumentation.InsightRabbitProxies;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
 * @since 2026-11-30
 */
@Configuration
@ConditionalOnClass(RabbitTemplate.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightRabbitAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(InsightRabbitAutoConfiguration.class);

    /**
     * @param properties 配置
     * @param listener   上报
     * @return 生产 + 消费包装 BPP；未开启时返回 no-op
     */
    @Bean
    public static BeanPostProcessor insightRabbitTracingPostProcessor(
            InsightBoot2Properties properties,
            SpanReportingListener listener) {
        if (!properties.isRabbitTracingEnabled()) {
            return new BeanPostProcessor() {
            };
        }
        log.info("[Rabbit] 已启用 Rabbit 生产/消费追踪（慢发布阈值={}ms；消费入口始终尝试上报）",
                Long.valueOf(properties.getRabbitSlowThresholdMs()));
        return new InsightRabbitTracingPostProcessor(listener, properties);
    }

    private static final class InsightRabbitTracingPostProcessor implements BeanPostProcessor {
        private final SpanReportingListener listener;
        private final InsightBoot2Properties properties;

        InsightRabbitTracingPostProcessor(SpanReportingListener listener, InsightBoot2Properties properties) {
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (bean instanceof RabbitTemplate) {
                RabbitTemplate template = (RabbitTemplate) bean;
                if (InsightRabbitProxies.isInsightWrapped(template)) {
                    return template;
                }
                log.debug("[Rabbit] 包装 RabbitTemplate bean={}", beanName);
                return InsightRabbitProxies.wrap(template, listener, properties);
            }
            if (bean instanceof AbstractRabbitListenerContainerFactory) {
                AbstractRabbitListenerContainerFactory<?> factory =
                        (AbstractRabbitListenerContainerFactory<?>) bean;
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