package io.github.iweidujiang.springinsight.agent.boot2.autoconfigure;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * InsightBoot2Properties：Boot2 线 spring.insight.* 配置。
 *
 * @since 2026-09-07
 * @author 苏渡苇 公众号：苏渡苇
 *
 * GitHub：https://github.com/iweidujiang
 */
@ConfigurationProperties(prefix = "spring.insight")
public class InsightBoot2Properties {

    private boolean enabled = true;
    private String serverUrl;
    private String serviceName;
    private String serviceInstance;
    private boolean httpTracingEnabled = true;
    /**
     * 采样率（0.0 - 1.0）。头部采样：本地根按概率；入站跟随 flags；子 Span 继承。
     * 错误 Span 是否仍上报见 {@link #alwaysSampleErrors}。
     */
    private double sampleRate = 1.0;
    /**
     * 头部采样未命中时，错误 Span 是否仍上报。默认 true（仅成功按采样丢弃）。
     */
    private boolean alwaysSampleErrors = true;
    /**
     * 匹配则强制不上报的 Ant 模式（操作名、http.path 或操作名中的路径）。
     * 默认空，不改变采样。命中后连错误一并丢弃，并优先于 {@link #sampleForcePatterns}。
     */
    private String[] sampleDropPatterns = new String[0];
    /**
     * 匹配则强制上报的 Ant 模式。默认空，不改变采样。
     * 与 {@link #sampleDropPatterns} 同时命中时以丢弃为准。
     */
    private String[] sampleForcePatterns = new String[0];
    /**
     * 是否在 HTTP 出入站透传 W3C {@code traceparent}（跨服务共享 TraceId）。
     * <p>默认 true；已覆盖 Servlet/WebFlux 入站、RestTemplate/OpenFeign/WebClient/Gateway 出站。</p>
     */
    private boolean httpTracePropagationEnabled = true;
    /**
     * 是否启用 JDBC 出站 CLIENT Span（DataSource 包装；默认关）。
     * 错误始终上报；成功仅当耗时 ≥ {@link #jdbcSlowThresholdMs}（阈值为 0 时成功也全报）。
     */
    private boolean jdbcTracingEnabled = false;
    /**
     * JDBC 慢 SQL 阈值（毫秒）。成功且耗时低于阈值时不上报；{@code <=0} 表示成功也上报。
     */
    private long jdbcSlowThresholdMs = 500L;
    /**
     * 是否启用 Redis 出站 CLIENT Span（包装 RedisConnectionFactory；默认关）。
     * 错误始终上报；成功仅当耗时 ≥ {@link #redisSlowThresholdMs}（阈值为 0 时成功也全报）。
     */
    private boolean redisTracingEnabled = false;
    /**
     * Redis 慢命令阈值（毫秒）。成功且耗时低于阈值时不上报；{@code <=0} 表示成功也上报。
     */
    private long redisSlowThresholdMs = 500L;
    /**
     * 是否启用 RabbitMQ 生产/消费追踪（默认关）。
     * 生产错误始终上报，成功受 {@link #rabbitSlowThresholdMs} 约束；消费为入口语义始终尝试上报。
     */
    private boolean rabbitTracingEnabled = false;
    /**
     * Rabbit 生产慢发布阈值（毫秒）。{@code <=0} 表示成功也上报。
     */
    private long rabbitSlowThresholdMs = 0L;
    /** 是否桥接宿主 MeterRegistry（无 Micrometer/无 MeterRegistry 时自动跳过） */
    private boolean micrometerEnabled = true;
    private boolean diagnosticLogs = false;
    /**
     * 上报 Token（可选）；非空则带 X-Insight-Token
     */
    private String ingestToken = "";
    private String[] excludePatterns = new String[]{
            "/actuator/**",
            "/health",
            "/prometheus",
            "/favicon.ico"
    };

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getServerUrl() {
        return serverUrl;
    }

    public void setServerUrl(String serverUrl) {
        this.serverUrl = serverUrl;
    }

    public String getServiceName() {
        return serviceName;
    }

    public void setServiceName(String serviceName) {
        this.serviceName = serviceName;
    }

    public String getServiceInstance() {
        return serviceInstance;
    }

    public void setServiceInstance(String serviceInstance) {
        this.serviceInstance = serviceInstance;
    }

    public boolean isHttpTracingEnabled() {
        return httpTracingEnabled;
    }

    public void setHttpTracingEnabled(boolean httpTracingEnabled) {
        this.httpTracingEnabled = httpTracingEnabled;
    }

    /**
     * @return 采样率 0～1
     */
    public double getSampleRate() {
        return sampleRate;
    }

    /**
     * @param sampleRate 采样率
     */
    public void setSampleRate(double sampleRate) {
        this.sampleRate = sampleRate;
    }

    /**
     * @return 未采样错误是否仍上报
     */
    public boolean isAlwaysSampleErrors() {
        return alwaysSampleErrors;
    }

    /**
     * @param alwaysSampleErrors 未采样错误是否仍上报
     */
    public void setAlwaysSampleErrors(boolean alwaysSampleErrors) {
        this.alwaysSampleErrors = alwaysSampleErrors;
    }

    /**
     * @return 采样丢弃名单
     */
    public String[] getSampleDropPatterns() {
        return sampleDropPatterns;
    }

    /**
     * @param sampleDropPatterns 采样丢弃名单
     */
    public void setSampleDropPatterns(String[] sampleDropPatterns) {
        this.sampleDropPatterns = sampleDropPatterns;
    }

    /**
     * @return 采样强制上报名单
     */
    public String[] getSampleForcePatterns() {
        return sampleForcePatterns;
    }

    /**
     * @param sampleForcePatterns 采样强制上报名单
     */
    public void setSampleForcePatterns(String[] sampleForcePatterns) {
        this.sampleForcePatterns = sampleForcePatterns;
    }

    /**
     * @return 是否启用 HTTP W3C traceparent 透传
     */
    public boolean isHttpTracePropagationEnabled() {
        return httpTracePropagationEnabled;
    }

    /**
     * @param httpTracePropagationEnabled 是否启用 HTTP W3C 透传
     */
    public void setHttpTracePropagationEnabled(boolean httpTracePropagationEnabled) {
        this.httpTracePropagationEnabled = httpTracePropagationEnabled;
    }

    /**
     * @return 是否启用 JDBC 追踪
     */
    public boolean isJdbcTracingEnabled() {
        return jdbcTracingEnabled;
    }

    /**
     * @param jdbcTracingEnabled 是否启用 JDBC 追踪
     */
    public void setJdbcTracingEnabled(boolean jdbcTracingEnabled) {
        this.jdbcTracingEnabled = jdbcTracingEnabled;
    }

    /**
     * @return 慢 SQL 阈值（毫秒）
     */
    public long getJdbcSlowThresholdMs() {
        return jdbcSlowThresholdMs;
    }

    /**
     * @param jdbcSlowThresholdMs 慢 SQL 阈值；{@code <=0} 表示成功也上报
     */
    public void setJdbcSlowThresholdMs(long jdbcSlowThresholdMs) {
        this.jdbcSlowThresholdMs = jdbcSlowThresholdMs;
    }

    /**
     * @return 是否启用 Redis 追踪
     */
    public boolean isRedisTracingEnabled() {
        return redisTracingEnabled;
    }

    /**
     * @param redisTracingEnabled 是否启用 Redis 追踪
     */
    public void setRedisTracingEnabled(boolean redisTracingEnabled) {
        this.redisTracingEnabled = redisTracingEnabled;
    }

    /**
     * @return Redis 慢命令阈值（毫秒）
     */
    public long getRedisSlowThresholdMs() {
        return redisSlowThresholdMs;
    }

    /**
     * @param redisSlowThresholdMs 慢命令阈值；{@code <=0} 表示成功也上报
     */
    public void setRedisSlowThresholdMs(long redisSlowThresholdMs) {
        this.redisSlowThresholdMs = redisSlowThresholdMs;
    }

    /**
     * @return 是否启用 Rabbit 追踪
     */
    public boolean isRabbitTracingEnabled() {
        return rabbitTracingEnabled;
    }

    /**
     * @param rabbitTracingEnabled 是否启用 Rabbit 追踪
     */
    public void setRabbitTracingEnabled(boolean rabbitTracingEnabled) {
        this.rabbitTracingEnabled = rabbitTracingEnabled;
    }

    /**
     * @return Rabbit 慢发布阈值（毫秒）
     */
    public long getRabbitSlowThresholdMs() {
        return rabbitSlowThresholdMs;
    }

    /**
     * @param rabbitSlowThresholdMs 慢发布阈值；{@code <=0} 表示成功也上报
     */
    public void setRabbitSlowThresholdMs(long rabbitSlowThresholdMs) {
        this.rabbitSlowThresholdMs = rabbitSlowThresholdMs;
    }

    /**
     * @return 是否启用 Micrometer 联动
     */
    public boolean isMicrometerEnabled() {
        return micrometerEnabled;
    }

    /**
     * @param micrometerEnabled 是否启用 Micrometer 联动
     */
    public void setMicrometerEnabled(boolean micrometerEnabled) {
        this.micrometerEnabled = micrometerEnabled;
    }

    public boolean isDiagnosticLogs() {
        return diagnosticLogs;
    }

    public void setDiagnosticLogs(boolean diagnosticLogs) {
        this.diagnosticLogs = diagnosticLogs;
    }

    public String getIngestToken() {
        return ingestToken;
    }

    public void setIngestToken(String ingestToken) {
        this.ingestToken = ingestToken;
    }

    /**
     * @return 规范化 ingest token；未配置为空串
     */
    public String normalizedIngestToken() {
        return ingestToken == null ? "" : ingestToken.trim();
    }

    public String[] getExcludePatterns() {
        return excludePatterns;
    }

    public void setExcludePatterns(String[] excludePatterns) {
        this.excludePatterns = excludePatterns;
    }

    public String normalizeServerUrl() {
        if (serverUrl == null) {
            return "";
        }
        String u = serverUrl.trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    public boolean hasServerUrl() {
        return !normalizeServerUrl().isEmpty();
    }

    public String[] resolveExcludePatterns() {
        List<String> list = new ArrayList<String>(Arrays.asList(excludePatterns));
        return list.toArray(new String[0]);
    }

    public void resolveServiceNameFromEnvironment(Environment environment) {
        if (StringUtils.hasText(serviceName) || environment == null) {
            return;
        }
        String appName = environment.getProperty("spring.application.name");
        if (StringUtils.hasText(appName)) {
            this.serviceName = appName.trim();
        }
    }

    /**
     * 检查启用状态下是否已解析到服务名。
     * <p>
     * 须在 {@link #resolveServiceNameFromEnvironment(Environment)} 之后调用。
     * 未解析到服务名时不抛异常，将 enabled 置为 false，由调用方打 WARN。
     * </p>
     *
     * @return {@code true} 表示可以采集；{@code false} 表示已关闭或缺少服务名
     */
    public boolean validate() {
        if (!enabled) {
            return false;
        }
        if (!StringUtils.hasText(serviceName)) {
            // 只引入 Starter、未配 service-name / application.name 时允许启动
            this.enabled = false;
            return false;
        }
        return true;
    }
}
