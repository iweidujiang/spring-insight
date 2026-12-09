package io.github.iweidujiang.springinsight.agent.boot2.autoconfigure;

import io.github.iweidujiang.springinsight.agent.boot2.instrumentation.InsightMyBatisSupport;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * 有 MyBatis 且开启了 JDBC 追踪时，把 Mapper 方法名记到 SQL 链路上。
 * 没有 MyBatis 时这个配置不会被导入。
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(SqlSessionFactory.class)
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightMyBatisAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(InsightMyBatisAutoConfiguration.class);

    /**
     * @param properties  配置
     * @param environment 用于识别旧的数据库追踪开关
     * @return 语句名挂载；未开启 JDBC 追踪时为空处理器
     */
    @Bean
    public static BeanPostProcessor insightMyBatisStatementPostProcessor(
            InsightBoot2Properties properties,
            Environment environment) {
        boolean enabled = properties.isJdbcTracingEnabled()
                || environment.getProperty("spring.insight.db-metrics.enabled", Boolean.class, false);
        if (!enabled) {
            return new BeanPostProcessor() {
            };
        }
        log.info("[JDBC] 已启用 MyBatis 语句名（SQL 链路会带上 Mapper 方法名）");
        return new InsightMyBatisStatementPostProcessor();
    }

    private static final class InsightMyBatisStatementPostProcessor implements BeanPostProcessor {

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
            if (InsightMyBatisSupport.install(bean)) {
                log.debug("[JDBC] 已挂上 MyBatis 语句名 bean={}", beanName);
            }
            return bean;
        }
    }
}
