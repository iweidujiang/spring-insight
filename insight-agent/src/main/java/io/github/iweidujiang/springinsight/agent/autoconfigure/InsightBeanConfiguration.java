package io.github.iweidujiang.springinsight.agent.autoconfigure;

import io.github.iweidujiang.springinsight.agent.collector.AgentHeartbeatReporter;
import io.github.iweidujiang.springinsight.agent.collector.AsyncSpanReporter;
import io.github.iweidujiang.springinsight.agent.collector.JvmMetricsCollector;
import io.github.iweidujiang.springinsight.agent.collector.JvmMetricsReporter;
import io.github.iweidujiang.springinsight.agent.context.InsightTraceMdc;
import io.github.iweidujiang.springinsight.agent.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.micrometer.InsightMicrometerBridge;
import io.github.iweidujiang.springinsight.agent.sink.HttpInsightBatchSink;
import io.github.iweidujiang.springinsight.agent.sink.InsightBatchSink;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.util.StringUtils;

/**
 * Spring Insight 核心 Bean 配置（不含 WebMvcConfigurer，避免与 MVC 循环依赖）。
 * <p>
 * 由 Agent Starter 自动导入或 {@code @EnableSpringInsight} 导入；业务侧使用 agent-starter 时
 * <strong>不必</strong>再写注解（注解仅作可选显式开关 / 属性覆盖）。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026/1/10
 */
@Slf4j
@Configuration
@EnableConfigurationProperties({
        InsightProperties.class,
        InsightJvmMetricsProperties.class,
        InsightHeartbeatProperties.class,
        InsightDropStatsProperties.class,
        InsightReporterProperties.class
})
@ConditionalOnProperty(prefix = "spring.insight", name = "enabled", havingValue = "true", matchIfMissing = true)
public class InsightBeanConfiguration {

    /** Insight 主配置（可能已由 yaml / 注解填充） */
    private final InsightProperties properties;

    /** JVM 指标子配置 */
    private final InsightJvmMetricsProperties jvmMetricsProperties;

    /** 心跳子配置 */
    private final InsightHeartbeatProperties heartbeatProperties;

    /** 丢弃统计子配置 */
    private final InsightDropStatsProperties dropStatsProperties;

    /** 上报队列子配置 */
    private final InsightReporterProperties reporterProperties;

    /**
     * 注入配置并解析服务名，再做校验。
     *
     * @param properties            {@code spring.insight.*}
     * @param jvmMetricsProperties  {@code spring.insight.jvm-metrics.*}
     * @param heartbeatProperties   {@code spring.insight.heartbeat.*}
     * @param dropStatsProperties   {@code spring.insight.drop-stats.*}
     * @param reporterProperties    {@code spring.insight.reporter.*}
     * @param environment           用于读取 {@code spring.application.name}
     */
    public InsightBeanConfiguration(InsightProperties properties,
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
        // service-name 空时回退到 spring.application.name；仍空则只警告、不中断启动
        properties.resolveServiceNameFromEnvironment(environment);
        if (!properties.validate()) {
            log.warn("[Spring Insight] 未解析到服务名，本次不采集。请配置 spring.application.name 或 spring.insight.service-name。");
            return;
        }
        if (!properties.hasServerUrl()) {
            log.warn("[Spring Insight] 未配置 spring.insight.server-url，Span 不会上报到监测中心。");
        }
        log.info("[Bean配置] 开始初始化 Spring Insight 核心组件: serviceName={}, serverUrl={}",
                properties.getServiceName(),
                properties.hasServerUrl() ? properties.normalizeServerUrl() : "(未配置)");
    }

    /**
     * HTTP 批量上报 Sink：仅当配置了 {@code spring.insight.server-url} 时启用。
     * <p>
     * 与 embedded 进程内 Sink 互斥：有 server-url 时优先本 Bean；Starter 侧 Local Sink
     * 应在「未配置 server-url」时才注册。
     * </p>
     * <p>
     * 序列化使用 Sink 内置 ObjectMapper（含 JavaTimeModule），不注入宿主 Jackson Bean，
     * 避免启动顺序拿到裸 mapper 导致 {@code Instant} 序列化失败。
     * </p>
     *
     * @return 指向 Insight Server 的 {@link InsightBatchSink}
     */
    @Bean
    @ConditionalOnMissingBean(InsightBatchSink.class)
    @ConditionalOnProperty(prefix = "spring.insight", name = "server-url")
    public InsightBatchSink httpInsightBatchSink() {
        if (!StringUtils.hasText(properties.normalizeServerUrl())) {
            throw new IllegalStateException("spring.insight.server-url 已声明但值为空");
        }
        return new HttpInsightBatchSink(properties);
    }

    /**
     * 异步上报器 Bean。
     *
     * @param batchSinkProvider 可选批量 Sink（有 server-url 时为 HTTP Sink）
     * @return 已 start 的异步上报器
     */
    @Bean
    @ConditionalOnMissingBean(AsyncSpanReporter.class)
    public AsyncSpanReporter asyncSpanReporter(ObjectProvider<InsightBatchSink> batchSinkProvider) {
        String serviceInstance = properties.getServiceInstance();
        if (serviceInstance == null || serviceInstance.trim().isEmpty()) {
            serviceInstance = "localhost:" + getServerPort();
        }

        int capacity = reporterProperties.normalizedQueueCapacity();
        AsyncSpanReporter reporter = new AsyncSpanReporter(
                properties.getServiceName(),
                serviceInstance,
                batchSinkProvider,
                capacity
        );
        reporter.start();
        log.info("[Bean配置] 异步上报器初始化完成，queueCapacity={}", capacity);
        return reporter;
    }

    /**
     * Span 报告监听器 Bean。
     *
     * @param asyncSpanReporter 异步上报器
     * @param micrometerBridge  可选 Micrometer 桥
     * @return 监听器
     */
    @Bean
    @ConditionalOnMissingBean(SpanReportingListener.class)
    public SpanReportingListener spanReportingListener(AsyncSpanReporter asyncSpanReporter,
                                                       ObjectProvider<InsightMicrometerBridge> micrometerBridge) {
        log.info("[Bean配置] Span报告监听器初始化完成");
        return new SpanReportingListener(asyncSpanReporter, micrometerBridge, properties);
    }

    /**
     * 同步诊断日志开关到 TraceContext（静态上下文）
     */
    @Bean
    public ApplicationRunner insightTraceContextDiagnosticSync() {
        TraceContext.setDiagnosticLogs(properties.isDiagnosticLogs());
        InsightTraceMdc.setEnabled(properties.isMdcEnabled());
        return args -> {
            TraceContext.setDiagnosticLogs(properties.isDiagnosticLogs());
            InsightTraceMdc.setEnabled(properties.isMdcEnabled());
            log.info("[Bean配置] TraceContext 诊断日志: {}，日志上下文: {}",
                    properties.isDiagnosticLogs(), properties.isMdcEnabled());
        };
    }

    /**
     * 获取服务器端口（简化实现）
     */
    private String getServerPort() {
        try {
            String port = System.getProperty("server.port", "8080");
            return "0".equals(port) ? "8080" : port;
        } catch (Exception e) {
            return "8080";
        }
    }

    /**
     * JVM指标收集器 Bean
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "spring.insight.jvm-metrics", name = "enabled", havingValue = "true", matchIfMissing = false)
    public JvmMetricsCollector jvmMetricsCollector() {
        String serviceInstance = properties.getServiceInstance();
        if (serviceInstance == null || serviceInstance.trim().isEmpty()) {
            serviceInstance = "localhost:" + getServerPort();
        }
        
        Integer hostPort = null;
        try {
            hostPort = Integer.parseInt(getServerPort());
        } catch (NumberFormatException e) {
            log.warn("[Bean配置] 无法解析服务器端口，使用默认值: 8080");
            hostPort = 8080;
        }
        
        JvmMetricsCollector collector = new JvmMetricsCollector(
                properties.getServiceName(),
                serviceInstance,
                hostPort
        );
        log.info("[Bean配置] JVM指标收集器初始化完成");
        return collector;
    }
    
    /**
     * JVM指标报告器 Bean
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "spring.insight.jvm-metrics", name = "enabled", havingValue = "true", matchIfMissing = false)
    public JvmMetricsReporter jvmMetricsReporter(JvmMetricsCollector jvmMetricsCollector, AsyncSpanReporter asyncSpanReporter) {
        JvmMetricsReporter reporter = new JvmMetricsReporter(
                jvmMetricsCollector,
                asyncSpanReporter,
                jvmMetricsProperties.getReportInterval()
        );
        log.info("[Bean配置] JVM指标报告器初始化完成，上报间隔: {}ms", jvmMetricsProperties.getReportInterval());
        return reporter;
    }
    
    /**
     * 应用关闭时清理资源的钩子
     */
    @Bean
    public ShutdownHook shutdownHook(AsyncSpanReporter asyncSpanReporter) {
        log.info("[Bean配置] 注册应用关闭钩子");
        return new ShutdownHook(asyncSpanReporter);
    }

    /**
     * 存活心跳报告器：需开启心跳且已配置 server-url。
     *
     * @param batchSinkProvider    HTTP Sink（无 server-url 时本 Bean 不装配）
     * @param spanReporterProvider 异步上报器（取丢弃统计）
     * @return 心跳报告器
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "spring.insight.heartbeat", name = "enabled", havingValue = "true", matchIfMissing = true)
    @ConditionalOnProperty(prefix = "spring.insight", name = "server-url")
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
     * 开启 JVM 指标或心跳时启用调度，驱动定时上报。
     */
    @Configuration
    @EnableScheduling
    @Conditional(SchedulingNeededCondition.class)
    static class InsightSchedulingConfiguration {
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
     * 关闭钩子内部类
     */
    private static class ShutdownHook {
        private final AsyncSpanReporter reporter;
        public ShutdownHook(AsyncSpanReporter reporter) {
            this.reporter = reporter;
            // 注册JVM关闭钩子
            Runtime.getRuntime().addShutdownHook(new Thread(this::shutdown));
        }
        private void shutdown() {
            log.info("[关闭钩子] 正在停止 Spring Insight Agent 组件...");
            if (reporter != null) {
                reporter.stop(); // 调用上报器的停止方法， flush剩余数据
            }
            log.info("[关闭钩子] Spring Insight Agent 组件已停止");
        }
    }
}
