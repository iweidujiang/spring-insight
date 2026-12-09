package io.github.iweidujiang.springinsight.agent.boot2.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.iweidujiang.springinsight.agent.boot2.collector.AgentHeartbeatReporter;
import io.github.iweidujiang.springinsight.agent.boot2.collector.AsyncSpanReporter;
import io.github.iweidujiang.springinsight.agent.boot2.collector.JvmMetricsCollector;
import io.github.iweidujiang.springinsight.agent.boot2.collector.JvmMetricsReporter;
import io.github.iweidujiang.springinsight.agent.boot2.context.InsightTraceMdc;
import io.github.iweidujiang.springinsight.agent.boot2.instrumentation.HttpRequestInterceptor;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.sink.HttpInsightBatchSink;
import io.github.iweidujiang.springinsight.agent.boot2.sink.InsightBatchSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * InsightBoot2AutoConfiguration：Boot2 线自动装配入口（spring.factories），含 MVC HTTP 埋点。
 *
 * @since 2026-09-07
 * @author 苏渡苇 公众号：苏渡苇
 *
 * GitHub：https://github.com/iweidujiang
 */
@Configuration
@EnableConfigurationProperties({
        InsightBoot2Properties.class,
        InsightJvmMetricsProperties.class,
        InsightHeartbeatProperties.class,
        InsightDropStatsProperties.class,
        InsightReporterProperties.class
})
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightBoot2AutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(InsightBoot2AutoConfiguration.class);

    private final InsightBoot2Properties properties;
    private final InsightJvmMetricsProperties jvmMetricsProperties;
    private final InsightHeartbeatProperties heartbeatProperties;
    private final InsightDropStatsProperties dropStatsProperties;
    private final InsightReporterProperties reporterProperties;
    private final Environment environment;

    /**
     * 解析服务名并打印启动就绪日志。
     *
     * @param properties           Insight 配置
     * @param jvmMetricsProperties JVM 指标配置
     * @param heartbeatProperties  心跳配置
     * @param dropStatsProperties  丢弃统计配置
     * @param reporterProperties   上报队列配置
     * @param environment          Spring Environment
     */
    public InsightBoot2AutoConfiguration(InsightBoot2Properties properties,
                                         InsightJvmMetricsProperties jvmMetricsProperties,
                                         InsightHeartbeatProperties heartbeatProperties,
                                         InsightDropStatsProperties dropStatsProperties,
                                         InsightReporterProperties reporterProperties,
                                         Environment environment) {
        this.properties = properties;
        this.jvmMetricsProperties = jvmMetricsProperties;
        this.heartbeatProperties = heartbeatProperties;
        this.dropStatsProperties = dropStatsProperties;
        this.reporterProperties = reporterProperties;
        this.environment = environment;
        InsightTraceMdc.setEnabled(properties.isMdcEnabled());
        properties.resolveServiceNameFromEnvironment(environment);
        if (!properties.validate()) {
            log.warn("[Spring Insight] 未解析到服务名，本次不采集。请配置 spring.application.name 或 spring.insight.service-name。");
            return;
        }
        if (!properties.hasServerUrl()) {
            log.warn("[Spring Insight] 未配置 spring.insight.server-url，Span 不会上报到监测中心。");
        }
        log.info("[Boot2配置] Spring Insight Boot2 Agent 已就绪: serviceName={}, serverUrl={}",
                properties.getServiceName(),
                properties.hasServerUrl() ? properties.normalizeServerUrl() : "(未配置)");
    }

    /**
     * HTTP 批量上报 Sink（配置了 server-url 时启用）。
     *
     * @param objectMapper Jackson
     * @return Sink
     */
    @Bean
    @ConditionalOnMissingBean(InsightBatchSink.class)
    @ConditionalOnProperty(prefix = "spring.insight", name = "server-url")
    public InsightBatchSink httpInsightBatchSink(ObjectMapper objectMapper) {
        if (!StringUtils.hasText(properties.normalizeServerUrl())) {
            throw new IllegalStateException("spring.insight.server-url 不能为空");
        }
        return new HttpInsightBatchSink(properties, objectMapper);
    }

    /**
     * 异步 Span 上报器。
     *
     * @param batchSinkProvider Sink Provider
     * @return 已 start 的上报器
     */
    @Bean(destroyMethod = "stop")
    @ConditionalOnMissingBean
    public AsyncSpanReporter asyncSpanReporter(ObjectProvider<InsightBatchSink> batchSinkProvider) {
        int capacity = reporterProperties.normalizedQueueCapacity();
        AsyncSpanReporter reporter = new AsyncSpanReporter(
                properties.getServiceName(), batchSinkProvider, capacity);
        reporter.start();
        log.info("[Boot2配置] 异步上报器已启用，queueCapacity={}", Integer.valueOf(capacity));
        return reporter;
    }

    /**
     * Span 上报门面。
     *
     * @param asyncSpanReporter 异步上报器
     * @return 监听器
     */
    @Bean
    @ConditionalOnMissingBean
    public SpanReportingListener spanReportingListener(AsyncSpanReporter asyncSpanReporter,
                                                       ObjectProvider<io.github.iweidujiang.springinsight.agent.boot2.micrometer.InsightMicrometerBridge> micrometerBridge) {
        return new SpanReportingListener(asyncSpanReporter, micrometerBridge, properties);
    }

    /**
     * JVM 指标采集器（默认关）。
     *
     * @return 采集器
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "spring.insight.jvm-metrics", name = "enabled", havingValue = "true")
    public JvmMetricsCollector jvmMetricsCollector() {
        String serviceInstance = properties.getServiceInstance();
        if (!StringUtils.hasText(serviceInstance)) {
            serviceInstance = "localhost:" + resolveServerPort();
        }
        Integer hostPort = null;
        try {
            hostPort = Integer.valueOf(resolveServerPort());
        } catch (NumberFormatException e) {
            hostPort = Integer.valueOf(8080);
        }
        return new JvmMetricsCollector(properties.getServiceName(), serviceInstance, hostPort);
    }

    /**
     * JVM 指标定时上报。
     *
     * @param jvmMetricsCollector 采集器
     * @param asyncSpanReporter   异步队列
     * @return 报告器
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "spring.insight.jvm-metrics", name = "enabled", havingValue = "true")
    public JvmMetricsReporter jvmMetricsReporter(JvmMetricsCollector jvmMetricsCollector,
                                                 AsyncSpanReporter asyncSpanReporter) {
        log.info("[Boot2配置] JVM 指标报告器已启用，上报间隔: {}ms",
                Integer.valueOf(jvmMetricsProperties.getReportInterval()));
        return new JvmMetricsReporter(jvmMetricsCollector, asyncSpanReporter);
    }

    private String resolveServerPort() {
        String port = environment.getProperty("server.port", "8080");
        if (!StringUtils.hasText(port) || "0".equals(port)) {
            return "8080";
        }
        return port.trim();
    }

    /**
     * 存活心跳报告器：需开启心跳且已配置 server-url。
     *
     * @param batchSinkProvider    HTTP Sink
     * @param spanReporterProvider 异步上报器（取丢弃统计）
     * @return 心跳报告器
     */
    @Bean
    @ConditionalOnMissingBean
    @Conditional(HeartbeatEnabledCondition.class)
    public AgentHeartbeatReporter agentHeartbeatReporter(ObjectProvider<InsightBatchSink> batchSinkProvider,
                                                         ObjectProvider<AsyncSpanReporter> spanReporterProvider) {
        return new AgentHeartbeatReporter(
                properties,
                batchSinkProvider,
                spanReporterProvider,
                dropStatsProperties.isEnabled(),
                heartbeatProperties.getIntervalMs());
    }

    /**
     * 开启 JVM 指标或心跳时启用调度。
     */
    @Configuration
    @EnableScheduling
    @Conditional(SchedulingNeededCondition.class)
    static class InsightSchedulingConfiguration {
    }

    /**
     * 心跳开启（默认 true）且已配置 server-url。
     */
    static class HeartbeatEnabledCondition extends AllNestedConditions {

        HeartbeatEnabledCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "spring.insight.heartbeat", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class HeartbeatOn {
        }

        @ConditionalOnProperty(prefix = "spring.insight", name = "server-url")
        static class ServerUrlSet {
        }
    }

    /**
     * JVM 指标开启，或心跳开启（默认 true）时需要 {@code @EnableScheduling}。
     */
    static class SchedulingNeededCondition extends AnyNestedCondition {

        SchedulingNeededCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "spring.insight.jvm-metrics", name = "enabled", havingValue = "true")
        static class JvmMetricsOn {
        }

        @ConditionalOnProperty(prefix = "spring.insight.heartbeat", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class HeartbeatOn {
        }
    }

    /**
     * MVC HTTP 埋点（仅 Servlet Web 应用）。
     */
    @Configuration
    @ConditionalOnWebApplication
    @ConditionalOnClass(WebMvcConfigurer.class)
    @ConditionalOnProperty(prefix = "spring.insight", name = "http-tracing-enabled", havingValue = "true", matchIfMissing = true)
    static class MvcTracingConfiguration implements WebMvcConfigurer {

        private static final Logger log = LoggerFactory.getLogger(MvcTracingConfiguration.class);

        private final InsightBoot2Properties properties;
        private final ObjectProvider<HttpRequestInterceptor> interceptorProvider;

        /**
         * @param properties          配置
         * @param interceptorProvider 拦截器（避免 WebMvcConfigurer 循环依赖）
         */
        MvcTracingConfiguration(InsightBoot2Properties properties,
                                ObjectProvider<HttpRequestInterceptor> interceptorProvider) {
            this.properties = properties;
            this.interceptorProvider = interceptorProvider;
        }

        /**
         * HTTP 追踪拦截器 Bean。
         *
         * @param spanReportingListener 上报入口
         * @param props                 配置
         * @return 拦截器
         */
        @Bean
        @ConditionalOnMissingBean
        public HttpRequestInterceptor httpRequestInterceptor(SpanReportingListener spanReportingListener,
                                                             InsightBoot2Properties props) {
            return new HttpRequestInterceptor(spanReportingListener, props);
        }

        /**
         * 注册拦截器到 Spring MVC。
         *
         * @param registry 拦截器注册表
         */
        @Override
        public void addInterceptors(InterceptorRegistry registry) {
            HttpRequestInterceptor interceptor = interceptorProvider.getIfAvailable();
            if (interceptor != null && properties.isEnabled() && properties.isHttpTracingEnabled()) {
                registry.addInterceptor(interceptor)
                        .addPathPatterns("/**")
                        .excludePathPatterns(properties.resolveExcludePatterns());
                log.info("[Boot2-MVC] HTTP 追踪拦截器已注册");
            }
        }
    }
}
