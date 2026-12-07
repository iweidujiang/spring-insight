package io.github.iweidujiang.springinsight.agent.sink;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.github.iweidujiang.springinsight.agent.AgentBuildInfo;
import io.github.iweidujiang.springinsight.agent.autoconfigure.InsightProperties;
import io.github.iweidujiang.springinsight.agent.model.AgentHeartbeatReport;
import io.github.iweidujiang.springinsight.agent.model.JvmMetric;
import io.github.iweidujiang.springinsight.agent.model.JvmMetricBatchReport;
import io.github.iweidujiang.springinsight.agent.model.TraceBatchReport;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 将批量 TraceSpan 通过 HTTP POST 上报到独立 Insight Server。
 * <p>
 * 对应服务端接口：{@code POST {serverUrl}/api/v1/spans/batch}，请求体与 {@link TraceBatchReport} /
 * Collector 侧 {@code CollectorRequest} 字段对齐（serviceName、serviceInstance、batchId、spans）。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026/8/13
 */
@Slf4j
public class HttpInsightBatchSink implements InsightBatchSink {

    /** 相对 Server 根地址的 Span 批量上报路径 */
    private static final String SPANS_BATCH_PATH = "/api/v1/spans/batch";

    /** 相对 Server 根地址的 JVM 指标批量上报路径 */
    private static final String JVM_METRICS_BATCH_PATH = "/api/v1/jvm-metrics/batch";

    /** 相对 Server 根地址的 Agent 存活心跳路径 */
    private static final String AGENT_HEARTBEAT_PATH = "/api/v1/agent/heartbeat";

    /** 单次 HTTP 连接/请求超时，避免拖垮业务异步上报线程 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);

    /**
     * Insight 配置：提供 {@code serverUrl}、{@code serviceName}、{@code serviceInstance}
     */
    private final InsightProperties properties;

    /**
     * JSON 序列化器：将 {@link TraceBatchReport} 转为请求体（自带 JavaTimeModule）
     */
    private final ObjectMapper objectMapper;

    /**
     * JDK 标准 HTTP 客户端：不依赖 spring-web，便于 WebFlux/Gateway 场景使用
     */
    private final HttpClient httpClient;

    /**
     * 完整上报 URL，构造时由 {@code serverUrl + SPANS_BATCH_PATH} 拼出并缓存
     */
    private final String spansBatchUrl;

    /**
     * JVM 指标完整上报 URL
     */
    private final String jvmMetricsBatchUrl;

    /**
     * Agent 心跳完整上报 URL
     */
    private final String agentHeartbeatUrl;

    /**
     * 心跳连续失败是否已打过限频 WARN（避免每分钟刷屏）
     */
    private final AtomicBoolean heartbeatFailureWarned = new AtomicBoolean(false);

    /**
     * 使用内置上报专用 ObjectMapper（支持 {@link java.time.Instant} 等）。
     *
     * @param properties Insight 配置（须已配置非空 {@code server-url}）
     */
    public HttpInsightBatchSink(InsightProperties properties) {
        this(properties, createReportingObjectMapper());
    }

    /**
     * @param properties   Insight 配置（须已配置非空 {@code server-url}）
     * @param objectMapper Jackson 2 ObjectMapper；null 时使用 {@link #createReportingObjectMapper()}
     */
    public HttpInsightBatchSink(InsightProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper != null ? objectMapper : createReportingObjectMapper();
        // 规范化后的根地址，例如 http://localhost:9966
        String base = properties.normalizeServerUrl();
        if (base.isEmpty()) {
            throw new IllegalArgumentException("spring.insight.server-url 不能为空");
        }
        this.spansBatchUrl = base + SPANS_BATCH_PATH;
        this.jvmMetricsBatchUrl = base + JVM_METRICS_BATCH_PATH;
        this.agentHeartbeatUrl = base + AGENT_HEARTBEAT_PATH;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(REQUEST_TIMEOUT)
                .build();
        log.info("[HTTP上报] InsightBatchSink 已启用，目标={} / {} / {}",
                this.spansBatchUrl, this.jvmMetricsBatchUrl, this.agentHeartbeatUrl);
    }

    /**
     * 上报专用 mapper：注册 JSR-310，Instant 写成 ISO-8601。
     * <p>
     * 不复用宿主 Spring ObjectMapper，避免启动顺序拿到裸 mapper，或 Boot 4 仅有 Jackson 3。
     * </p>
     *
     * @return 已配置的 ObjectMapper
     */
    static ObjectMapper createReportingObjectMapper() {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return mapper;
    }

    /**
     * 将一批 Span 封装为 {@link TraceBatchReport} 并 POST 到 Insight Server。
     * <p>
     * 失败只打日志，不向调用方抛出，以免中断 {@code AsyncSpanReporter} 刷盘循环。
     * </p>
     *
     * @param spans 已结束的 Span 列表；空或 {@code null} 时直接返回
     */
    @Override
    public void acceptTraceSpans(List<TraceSpan> spans) {
        if (spans == null || spans.isEmpty()) {
            return;
        }

        TraceBatchReport report = new TraceBatchReport();
        // 批次归属服务：优先用配置，与 Collector 校验字段一致
        report.setServiceName(properties.getServiceName());
        report.setServiceInstance(resolveServiceInstance());
        fillAgentMeta(report);
        applyEnv(report);
        // 随机 batchId：便于服务端日志关联；当前服务端未做去重
        report.setBatchId(UUID.randomUUID().toString());
        report.addAllSpans(spans);

        try {
            byte[] body = objectMapper.writeValueAsBytes(report);
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(spansBatchUrl))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json");
            // 可选 ingest Token：与 Server spring.insight.server.security.ingest-token 对齐
            String token = properties.normalizedIngestToken();
            if (!token.isEmpty()) {
                builder.header("X-Insight-Token", token);
            }
            HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                log.debug("[HTTP上报] Span 批次成功: size={}, status={}", spans.size(), status);
            } else {
                log.warn("[HTTP上报] Span 批次失败: size={}, status={}, body={}",
                        spans.size(), status, abbreviate(response.body()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[HTTP上报] 被中断: size={}", spans.size());
        } catch (Exception e) {
            log.warn("[HTTP上报] Span 批次异常: size={}, error={}", spans.size(), e.getMessage());
        }
    }

    /**
     * 将一批 JVM 指标封装为 {@link JvmMetricBatchReport} 并 POST 到 Insight Server。
     * <p>
     * 失败只打日志，不向调用方抛出。
     * </p>
     *
     * @param metrics JVM 指标列表；空或 {@code null} 时直接返回
     */
    @Override
    public void acceptJvmMetrics(List<JvmMetric> metrics) {
        if (metrics == null || metrics.isEmpty()) {
            return;
        }

        JvmMetricBatchReport report = new JvmMetricBatchReport();
        report.setServiceName(properties.getServiceName());
        report.setServiceInstance(resolveServiceInstance());
        report.setAgentVersion(AgentBuildInfo.agentVersion());
        report.setProtocol(AgentBuildInfo.protocol());
        String env = properties.normalizedEnv();
        if (!env.isEmpty()) {
            report.setEnv(env);
        }
        report.setBatchId(UUID.randomUUID().toString());
        report.addAllMetrics(metrics);

        try {
            byte[] body = objectMapper.writeValueAsBytes(report);
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(jvmMetricsBatchUrl))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json");
            String token = properties.normalizedIngestToken();
            if (!token.isEmpty()) {
                builder.header("X-Insight-Token", token);
            }
            HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                log.debug("[HTTP上报] JVM 指标批次成功: size={}, status={}", metrics.size(), status);
            } else {
                log.warn("[HTTP上报] JVM 指标批次失败: size={}, status={}, body={}",
                        metrics.size(), status, abbreviate(response.body()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[HTTP上报] JVM 指标上报被中断: size={}", metrics.size());
        } catch (Exception e) {
            log.warn("[HTTP上报] JVM 指标批次异常: size={}, error={}", metrics.size(), e.getMessage());
        }
    }

    /**
     * 将存活心跳 POST 到 Insight Server。
     * <p>
     * 失败只打日志（404 等限频 WARN），不向调用方抛出。
     * </p>
     *
     * @param heartbeat 心跳包；null 时忽略
     */
    @Override
    public void acceptHeartbeat(AgentHeartbeatReport heartbeat) {
        if (heartbeat == null) {
            return;
        }
        if (heartbeat.getServiceName() == null || heartbeat.getServiceName().isBlank()) {
            log.debug("[HTTP上报] 心跳缺少 serviceName，跳过");
            return;
        }
        try {
            byte[] body = objectMapper.writeValueAsBytes(heartbeat);
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(agentHeartbeatUrl))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json");
            String token = properties.normalizedIngestToken();
            if (!token.isEmpty()) {
                builder.header("X-Insight-Token", token);
            }
            HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                heartbeatFailureWarned.set(false);
                log.debug("[HTTP上报] 心跳成功: service={}, status={}", heartbeat.getServiceName(), status);
            } else {
                String msg = String.format("[HTTP上报] 心跳失败: service=%s, status=%s, body=%s",
                        heartbeat.getServiceName(), status, abbreviate(response.body()));
                if (heartbeatFailureWarned.compareAndSet(false, true)) {
                    log.warn(msg);
                } else {
                    log.debug(msg);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[HTTP上报] 心跳被中断: service={}", heartbeat.getServiceName());
        } catch (Exception e) {
            String msg = String.format("[HTTP上报] 心跳异常: service=%s, error=%s",
                    heartbeat.getServiceName(), e.getMessage());
            if (heartbeatFailureWarned.compareAndSet(false, true)) {
                log.warn(msg);
            } else {
                log.debug(msg);
            }
        }
    }

    /**
     * 写入 Agent 版本与协议号（顶层 + metadata）。
     *
     * @param report Span 批次
     */
    private static void fillAgentMeta(TraceBatchReport report) {
        String version = AgentBuildInfo.agentVersion();
        String protocol = AgentBuildInfo.protocol();
        report.setAgentVersion(version);
        report.setProtocol(protocol);
        TraceBatchReport.Metadata metadata = report.getMetadata();
        if (metadata == null) {
            metadata = new TraceBatchReport.Metadata();
            report.setMetadata(metadata);
        }
        metadata.setAgentVersion(version);
        metadata.setSdkVersion(version);
        metadata.setProtocolVersion(protocol);
    }

    /**
     * 配置了环境名时写入批次，并同步 metadata。
     *
     * @param report Span 批次
     */
    private void applyEnv(TraceBatchReport report) {
        String env = properties.normalizedEnv();
        if (env.isEmpty()) {
            return;
        }
        report.setEnv(env);
        TraceBatchReport.Metadata metadata = report.getMetadata();
        if (metadata != null) {
            metadata.setEnvironment(env);
        }
    }

    /**
     * 解析服务实例标识：配置优先，否则 {@code localhost:{server.port}}。
     *
     * @return 非空的 serviceInstance 字符串
     */
    private String resolveServiceInstance() {
        String si = properties.getServiceInstance();
        if (si != null && !si.isBlank()) {
            return si;
        }
        String port = System.getProperty("server.port", "8080");
        if ("0".equals(port)) {
            port = "8080";
        }
        return "localhost:" + port;
    }

    /**
     * 截断过长响应体，避免日志刷屏。
     *
     * @param body 原始响应文本
     * @return 最多 200 字符的摘要
     */
    private static String abbreviate(String body) {
        if (body == null) {
            return "";
        }
        String t = body.trim();
        return t.length() <= 200 ? t : t.substring(0, 200) + "...";
    }
}
