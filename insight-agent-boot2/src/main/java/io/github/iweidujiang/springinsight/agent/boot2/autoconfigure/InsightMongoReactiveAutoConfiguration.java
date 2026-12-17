package io.github.iweidujiang.springinsight.agent.boot2.autoconfigure;

import com.mongodb.reactivestreams.client.MongoClient;
import io.github.iweidujiang.springinsight.agent.boot2.instrumentation.InsightMongoReactiveProxies;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MongoDB 响应式追踪：包装容器中的响应式客户端，与同步访问共用
 * {@code spring.insight.mongo-tracing-enabled}（默认关闭）。
 * <p>classpath 没有响应式驱动时，本配置不会生效。</p>
 *
 * @author 苏渡苇
 * @since 2026-12-17
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(MongoClient.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightMongoReactiveAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(InsightMongoReactiveAutoConfiguration.class);

    /**
     * @param properties 配置
     * @param listener   上报
     * @return 客户端包装；未开启时返回空处理器
     */
    @Bean
    public static BeanPostProcessor insightReactiveMongoClientPostProcessor(
            InsightBoot2Properties properties,
            SpanReportingListener listener) {
        if (!properties.isMongoTracingEnabled()) {
            return new BeanPostProcessor() {
            };
        }
        log.info("[Mongo] 已启用响应式 MongoClient 包装（慢阈值={}ms；错误始终上报；不记录文档原文）",
                Long.valueOf(properties.getMongoSlowThresholdMs()));
        return new InsightReactiveMongoClientPostProcessor(listener, properties);
    }

    private static final class InsightReactiveMongoClientPostProcessor implements BeanPostProcessor {
        private final SpanReportingListener listener;
        private final InsightBoot2Properties properties;

        private InsightReactiveMongoClientPostProcessor(SpanReportingListener listener, InsightBoot2Properties properties) {
            this.listener = listener;
            this.properties = properties;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (InsightMongoReactiveProxies.isInsightWrapped(bean)) {
                return bean;
            }
            if (bean instanceof MongoClient) {
                log.debug("[Mongo] 包装响应式 MongoClient bean={}", beanName);
                return InsightMongoReactiveProxies.wrapClient((MongoClient) bean, properties, listener);
            }
            return bean;
        }
    }
}
