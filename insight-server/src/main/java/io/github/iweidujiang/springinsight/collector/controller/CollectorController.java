package io.github.iweidujiang.springinsight.collector.controller;

import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.collector.model.AgentHeartbeatRequest;
import io.github.iweidujiang.springinsight.collector.model.CollectorRequest;
import io.github.iweidujiang.springinsight.collector.model.JvmMetricBatchRequest;
import io.github.iweidujiang.springinsight.collector.service.TraceSpanCollectorService;
import io.github.iweidujiang.springinsight.server.CompanionAgentVersion;
import io.github.iweidujiang.springinsight.server.ServerVersion;
import io.github.iweidujiang.springinsight.server.jvm.JvmMetricQueryService;
import io.github.iweidujiang.springinsight.server.presence.AgentCompatHint;
import io.github.iweidujiang.springinsight.server.presence.AgentDropStatsStore;
import io.github.iweidujiang.springinsight.server.presence.AgentHeartbeatStore;
import io.github.iweidujiang.springinsight.server.presence.ReportedAgentMetaStore;
import io.github.iweidujiang.springinsight.server.presence.ReportedAgentMetaSupport;
import io.github.iweidujiang.springinsight.storage.service.TraceSpanPersistenceService;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ┌───────────────────────────────────────────────
 * │ 📦 数据收集控制器
 * │
 * │ 👤 作者：苏渡苇
 * │ 🔗 公众号：苏渡苇
 * │ 💻 GitHub：https://github.com/iweidujiang
 * │
 * | 📅 @since：2026/1/9
 * └───────────────────────────────────────────────
 */
@Slf4j
@RestController
@RequestMapping("/api/v1")
@Tag(name = "Ingest", description = "Agent 上报与健康检查")
public class CollectorController {

    private final TraceSpanCollectorService traceSpanCollectorService;
    private final TraceSpanPersistenceService persistenceService;
    private final JvmMetricQueryService jvmMetricQueryService;
    private final AgentHeartbeatStore agentHeartbeatStore;
    private final ReportedAgentMetaStore reportedAgentMetaStore;
    private final AgentDropStatsStore agentDropStatsStore;
    private final String serverVersion;
    private final String agentVersion;

    /**
     * @param traceSpanCollectorService 采集服务
     * @param persistenceService        持久化门面
     * @param jvmMetricQueryService     JVM 指标入库
     * @param agentHeartbeatStore       Agent 心跳缓存
     * @param reportedAgentMetaStore    最近上报 Agent 版本缓存
     * @param agentDropStatsStore       队列丢弃统计缓存
     * @param environment               用于解析版本
     * @param buildPropertiesProvider   Maven build-info（可选）
     */
    public CollectorController(TraceSpanCollectorService traceSpanCollectorService,
                               TraceSpanPersistenceService persistenceService,
                               JvmMetricQueryService jvmMetricQueryService,
                               AgentHeartbeatStore agentHeartbeatStore,
                               ReportedAgentMetaStore reportedAgentMetaStore,
                               AgentDropStatsStore agentDropStatsStore,
                               Environment environment,
                               ObjectProvider<BuildProperties> buildPropertiesProvider) {
        this.traceSpanCollectorService = traceSpanCollectorService;
        this.persistenceService = persistenceService;
        this.jvmMetricQueryService = jvmMetricQueryService;
        this.agentHeartbeatStore = agentHeartbeatStore;
        this.reportedAgentMetaStore = reportedAgentMetaStore;
        this.agentDropStatsStore = agentDropStatsStore;
        this.serverVersion = ServerVersion.resolve(environment, buildPropertiesProvider.getIfAvailable());
        this.agentVersion = CompanionAgentVersion.resolve(environment);
    }

    /**
     * 健康检查端点
     */
    @GetMapping("/health")
    public ResponseEntity<Map<String, Object>> health() {
        log.debug("[Collector控制器] 健康检查请求");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "UP");
        body.put("service", "spring-insight-server");
        body.put("timestamp", Instant.now());
        // version：兼容旧客户端；另拆 serverVersion / agentVersion 供关于页分开展示
        body.put("version", serverVersion);
        body.put("serverVersion", serverVersion);
        body.put("agentVersion", agentVersion);
        body.put("recommendedAgentVersion", agentVersion);
        Map<String, Object> compatibility = AgentCompatHint.build(
                serverVersion, agentVersion, reportedAgentMetaStore.listRows());
        body.put("compatibility", compatibility);
        body.put("reportedAgents", compatibility.get("reportedAgents"));
        body.put("storageMode", persistenceService.getStorageMode());
        body.put("storedSpans", persistenceService.getStoredSpanCount());
        body.put("evictedSpans", persistenceService.getEvictedSpanCount());
        return ResponseEntity.ok(body);
    }

    /**
     * 批量上报接口（主接口）
     */
    @PostMapping("/spans/batch")
    public ResponseEntity<?> collectSpansBatch(@Valid @RequestBody CollectorRequest request) {
        log.info("[Collector控制器] 收到批量Span上报请求: {}", request.getSummary());

        try {
            TraceSpanCollectorService.CollectorResponse response = traceSpanCollectorService.processBatchRequest(request);

            if (response.isSuccess()) {
                ReportedAgentMetaSupport.record(reportedAgentMetaStore, request);
                return ResponseEntity.accepted().body(response);
            } else {
                log.warn("[Collector控制器] 批量上报处理失败: {}, 原因: {}",
                        request.getSummary(), response.getMessage());
                return ResponseEntity.badRequest().body(response);
            }

        } catch (Exception e) {
            log.error("[Collector控制器] 批量上报处理异常: {}, 异常: {}",
                    request.getSummary(), e.getMessage(), e);

            TraceSpanCollectorService.CollectorResponse errorResponse =
                    TraceSpanCollectorService.CollectorResponse.error("服务器内部错误: " + e.getMessage());

            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse);
        }
    }

    /**
     * Agent 存活心跳上报。
     * <p>
     * 写入心跳缓存后，控制台在线/沉默会与最近 Span 取较新者合并判定。
     * </p>
     *
     * @param request 心跳请求
     * @return 受理结果
     */
    @PostMapping("/agent/heartbeat")
    public ResponseEntity<?> collectAgentHeartbeat(@Valid @RequestBody AgentHeartbeatRequest request) {
        log.debug("[Collector控制器] 收到 Agent 心跳: {}", request.getSummary());
        try {
            Instant at = request.getTimestamp() != null ? request.getTimestamp() : Instant.now();
            agentHeartbeatStore.record(request.getServiceName(), at.toEpochMilli(), request.getEnv());
            ReportedAgentMetaSupport.record(reportedAgentMetaStore, request);
            agentDropStatsStore.record(
                    request.getServiceName(),
                    request.getQueueDropped(),
                    request.getQueueSize(),
                    request.getQueueCapacity());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("serviceName", request.getServiceName());
            body.put("serviceInstance", request.getServiceInstance());
            body.put("timestamp", at);
            return ResponseEntity.accepted().body(body);
        } catch (Exception e) {
            log.error("[Collector控制器] 心跳处理异常: {}, 异常: {}",
                    request.getSummary(), e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                    "success", false,
                    "message", "服务器内部错误: " + e.getMessage()
            ));
        }
    }

    /**
     * JVM 指标批量上报。
     *
     * @param request 批次请求
     * @return 受理结果
     */
    @PostMapping("/jvm-metrics/batch")
    public ResponseEntity<?> collectJvmMetricsBatch(@Valid @RequestBody JvmMetricBatchRequest request) {
        log.info("[Collector控制器] 收到 JVM 指标上报: {}", request.getSummary());
        try {
            if (!request.hasMetrics()) {
                return ResponseEntity.badRequest().body(Map.of(
                        "success", false,
                        "message", "JVM 指标列表为空"
                ));
            }
            int accepted = jvmMetricQueryService.ingest(
                    request.getServiceName(),
                    request.getServiceInstance(),
                    request.getMetrics());
            ReportedAgentMetaSupport.record(reportedAgentMetaStore, request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("accepted", accepted);
            body.put("batchId", request.getBatchId());
            body.put("timestamp", Instant.now());
            return ResponseEntity.accepted().body(body);
        } catch (Exception e) {
            log.error("[Collector控制器] JVM 指标上报异常: {}, 异常: {}",
                    request.getSummary(), e.getMessage(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                    "success", false,
                    "message", "服务器内部错误: " + e.getMessage()
            ));
        }
    }

    /**
     * 单个Span上报接口（兼容接口）
     */
    @PostMapping("/spans/single")
    public ResponseEntity<?> collectSingleSpan(
            @RequestBody TraceSpan span,
            @RequestParam(value = "serviceName", required = false) String serviceName,
            @RequestParam(value = "serviceInstance", required = false) String serviceInstance) {

        log.debug("[Collector控制器] 收到单个Span上报: spanId={}", span.getSpanId());

        try {
            TraceSpanCollectorService.CollectorResponse response =
                    traceSpanCollectorService.processSingleSpan(span, serviceName, serviceInstance);

            if (response.isSuccess()) {
                return ResponseEntity.accepted().body(response);
            } else {
                return ResponseEntity.badRequest().body(response);
            }

        } catch (Exception e) {
            log.error("[Collector控制器] 单个Span上报处理异常: spanId={}, 异常: {}",
                    span.getSpanId(), e.getMessage(), e);

            TraceSpanCollectorService.CollectorResponse errorResponse =
                    TraceSpanCollectorService.CollectorResponse.error("服务器内部错误: " + e.getMessage());

            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse);
        }
    }

    /**
     * 获取收集器统计信息
     */
    @GetMapping("/stats")
    public ResponseEntity<TraceSpanCollectorService.CollectorStats> getStats() {
        log.debug("[Collector控制器] 获取统计信息");

        TraceSpanCollectorService.CollectorStats stats = traceSpanCollectorService.getStats();

        return ResponseEntity.ok(stats);
    }

    /**
     * 重置统计信息
     */
    @PostMapping("/stats/reset")
    public ResponseEntity<Map<String, Object>> resetStats() {
        log.info("[Collector控制器] 重置统计信息");

        traceSpanCollectorService.resetStats();

        return ResponseEntity.ok(Map.of(
                "message", "统计信息已重置",
                "timestamp", Instant.now()
        ));
    }

    /**
     * 服务器信息
     */
    @GetMapping("/info")
    public ResponseEntity<Map<String, Object>> getServerInfo() {
        return ResponseEntity.ok(Map.of(
                "service", "spring-insight-server",
                "version", serverVersion,
                "startupTime", Instant.now(),
                "status", "running",
                "endpoints", Map.of(
                        "health", "/api/v1/health",
                        "batchSpans", "/api/v1/spans/batch",
                        "batchJvmMetrics", "/api/v1/jvm-metrics/batch",
                        "agentHeartbeat", "/api/v1/agent/heartbeat",
                        "singleSpan", "/api/v1/spans/single",
                        "stats", "/api/v1/stats"
                )
        ));
    }
}
