package io.github.iweidujiang.springinsight.agent.autoconfigure;

import com.mongodb.client.MongoClient;
import io.github.iweidujiang.springinsight.agent.instrumentation.InsightMongoProxies;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Mongo 同步追踪：包装 Spring 容器中的 {@link MongoClient}（默认关闭）。
 * <p>
 * 开启条件：{@code spring.insight.mongo-tracing-enabled=true}，且 classpath 有同步驱动。
 * 响应式客户端由单独的配置包装，共用这个开关。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026-12-16
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(MongoClient.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightMongoAutoConfiguration {

    /**
     * @param properties 配置
     * @param listener   上报
     * @return 客户端包装；未开启时返回空处理器
     */
    @Bean
    public static BeanPostProcessor insightMongoClientPostProcessor(
            InsightProperties properties,
            SpanReportingListener listener) {
        if (!properties.isMongoTracingEnabled()) {
            return new BeanPostProcessor() {
            };
        }
        log.info("[Mongo] 已启用同步 MongoClient 包装（慢阈值={}ms；错误始终上报；不记录文档原文）",
                properties.getMongoSlowThresholdMs());
        return new InsightMongoClientPostProcessor(listener, properties);
    }

    private static final class InsightMongoClientPostProcessor implements BeanPostProcessor {
        private final SpanReportingListener listener;
        private final InsightProperties properties;

        private InsightMongoClientPostProcessor(SpanReportingListener listener, InsightProperties properties) {
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (InsightMongoProxies.isInsightWrapped(bean)) {
                return bean;
            }
            if (bean instanceof MongoClient client) {
                log.debug("[Mongo] 包装 MongoClient bean={}", beanName);
                return InsightMongoProxies.wrapClient(client, properties, listener);
            }
            return bean;
        }
    }
}
