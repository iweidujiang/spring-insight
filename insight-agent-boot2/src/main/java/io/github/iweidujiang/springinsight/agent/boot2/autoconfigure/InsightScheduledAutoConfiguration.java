package io.github.iweidujiang.springinsight.agent.boot2.autoconfigure;

import io.github.iweidujiang.springinsight.agent.boot2.instrumentation.InsightScheduledSupport;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;

/**
 * 定时任务追踪：包装容器中的 {@link TaskScheduler}，为 {@code @Scheduled} 建立入口 Span。
 * <p>
 * 开启条件：{@code spring.insight.scheduled-tracing-enabled=true}（默认关）。
 * Spring Boot 在 {@code @EnableScheduling} 时会注册 {@code ThreadPoolTaskScheduler}。
 * 没有该 Bean、只在 {@code ScheduledTaskRegistrar} 里自建线程池的任务不会被包到。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(TaskScheduler.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightScheduledAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(InsightScheduledAutoConfiguration.class);

    /**
     * @param properties 配置
     * @param listener   上报
     * @return 调度器包装；未开启时返回空处理器
     */
    @Bean
    public static BeanPostProcessor insightScheduledTracingPostProcessor(
            InsightBoot2Properties properties,
            SpanReportingListener listener) {
        if (!properties.isScheduledTracingEnabled()) {
            return new BeanPostProcessor() {
            };
        }
        log.info("[定时任务] 已启用 @Scheduled 追踪（慢成功阈值={}ms；失败总会上报）",
                properties.getScheduledSlowThresholdMs());
        return new InsightScheduledTracingPostProcessor(listener, properties);
    }

    private static final class InsightScheduledTracingPostProcessor implements BeanPostProcessor {
        private final SpanReportingListener listener;
        private final InsightBoot2Properties properties;

        InsightScheduledTracingPostProcessor(SpanReportingListener listener, InsightBoot2Properties properties) {
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (!(bean instanceof TaskScheduler) || InsightScheduledSupport.isWrappedScheduler(bean)) {
                return bean;
            }
            log.debug("[定时任务] 包装 TaskScheduler bean={}", beanName);
            return InsightScheduledSupport.wrapScheduler(bean, properties, listener);
        }
    }
}
