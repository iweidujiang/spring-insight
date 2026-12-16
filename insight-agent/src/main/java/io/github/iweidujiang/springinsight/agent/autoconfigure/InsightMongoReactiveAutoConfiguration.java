package io.github.iweidujiang.springinsight.agent.autoconfigure;

import com.mongodb.reactivestreams.client.MongoClient;
import io.github.iweidujiang.springinsight.agent.instrumentation.InsightMongoReactiveProxies;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MongoDB 响应式追踪：包装容器中的响应式客户端，与同步访问共用
 * {@code spring.insight.mongo-tracing-enabled}（默认关闭）。
 * <p>classpath 没有响应式驱动时，本配置不会被导入。</p>
 *
 * @author 苏渡苇
 * @since 2026-12-16
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(MongoClient.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightMongoReactiveAutoConfiguration {

    /**
     * @param properties 配置
     * @param listener   上报
     * @return 客户端包装；未开启时返回空处理器
     */
    @Bean
    public static BeanPostProcessor insightReactiveMongoClientPostProcessor(
            InsightProperties properties,
            SpanReportingListener listener) {
        if (!properties.isMongoTracingEnabled()) {
            return new BeanPostProcessor() {
            };
        }
        log.info("[Mongo] 已启用响应式 MongoClient 包装（慢阈值={}ms；错误始终上报；不记录文档原文）",
                properties.getMongoSlowThresholdMs());
        return new InsightReactiveMongoClientPostProcessor(listener, properties);
    }

    private static final class InsightReactiveMongoClientPostProcessor implements BeanPostProcessor {
        private final SpanReportingListener listener;
        private final InsightProperties properties;

        private InsightReactiveMongoClientPostProcessor(SpanReportingListener listener, InsightProperties properties) {
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (InsightMongoReactiveProxies.isInsightWrapped(bean)) {
                return bean;
            }
            if (bean instanceof MongoClient client) {
                log.debug("[Mongo] 包装响应式 MongoClient bean={}", beanName);
                return InsightMongoReactiveProxies.wrapClient(client, properties, listener);
            }
            return bean;
        }
    }
}
