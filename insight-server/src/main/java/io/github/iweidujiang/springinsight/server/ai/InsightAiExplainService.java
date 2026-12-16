package io.github.iweidujiang.springinsight.server.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerAiProperties;
import io.github.iweidujiang.springinsight.server.insight.InsightPeriodInsightService;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettingsService;
import io.github.iweidujiang.springinsight.storage.service.TraceContextExportService;
import io.github.iweidujiang.springinsight.storage.service.TraceSpanPersistenceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * 基于 OpenAI 兼容 Chat Completions 做结构化解读（Trace / 错误聚合 / 拓扑调用链路 / 时段 / Trace 对比 / 变更归因）。
 * <p>
 * 配置取自 {@link InsightRuntimeSettingsService#effectiveAi()}；结果为 schemaVersion=1
 *（summary / evidence / suggestions），并保留 markdown 兼容字段。
 * </p>
 *
 * @since 2026-09-18
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
@Slf4j
@Service
public class InsightAiExplainService {

    private final InsightRuntimeSettingsService settingsService;
    private final TraceContextExportService contextExportService;
    private final TraceSpanPersistenceService persistenceService;
    private final InsightPeriodInsightService periodInsightService;
    private final InsightAiAuditLog auditLog;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    /** 告警 AI 调用时间戳（epoch ms），用于每小时限流 */
    private final ConcurrentLinkedDeque<Long> alertAiCallTimes = new ConcurrentLinkedDeque<>();

    /** 时段 AI 小结调用时间戳（epoch ms），用于每小时限流 */
    private final ConcurrentLinkedDeque<Long> periodAiCallTimes = new ConcurrentLinkedDeque<>();

    /**
     * @param settingsService      运行时设置
     * @param contextExportService Context 导出
     * @param persistenceService   错误/依赖聚合
     * @param periodInsightService 时段事实
     * @param auditLog             调用审计
     * @param objectMapper         JSON
     */
    public InsightAiExplainService(InsightRuntimeSettingsService settingsService,
                                   TraceContextExportService contextExportService,
                                   TraceSpanPersistenceService persistenceService,
                                   InsightPeriodInsightService periodInsightService,
                                   InsightAiAuditLog auditLog,
                                   ObjectMapper objectMapper) {
        this.settingsService = settingsService;
        this.contextExportService = contextExportService;
        this.persistenceService = persistenceService;
        this.periodInsightService = periodInsightService;
        this.auditLog = auditLog;
        this.objectMapper = objectMapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /**
     * @return 状态摘要（UI 灰显按钮 / 设置页诚实展示用）
     */
    public Map<String, Object> status() {
        InsightServerAiProperties properties = settingsService.effectiveAi();
        boolean ready = properties.isInvokeReady() && isOpenAiCompatible(properties.getProvider());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", properties.isEnabled());
        body.put("invokeReady", ready);
        body.put("provider", properties.getProvider() != null ? properties.getProvider() : "");
        body.put("model", properties.getModel() != null ? properties.getModel() : "");
        body.put("baseUrl", properties.normalizedBaseUrl());
        body.put("statusLabel", aiStatusLabel(properties, ready));
        body.put("reason", aiStatusReason(properties, ready));
        return body;
    }

    /**
     * @param properties AI 配置
     * @param ready      是否可调用
     * @return 短标签：就绪 / 未启用 / 未就绪
     */
    static String aiStatusLabel(InsightServerAiProperties properties, boolean ready) {
        if (ready) {
            return "就绪";
        }
        if (properties == null || !properties.isEnabled()) {
            return "未启用";
        }
        return "未就绪";
    }

    /**
     * @param properties AI 配置
     * @param ready      是否可调用
     * @return 用户可读原因（含模型名提示）
     */
    static String aiStatusReason(InsightServerAiProperties properties, boolean ready) {
        if (properties == null || !properties.isEnabled()) {
            return "未启用：请到「设置 → AI 解读」打开开关并填写 base-url / api-key。";
        }
        if (!StringUtils.hasText(properties.normalizedApiKey())) {
            return "已启用但未配置 api-key。";
        }
        if (!StringUtils.hasText(properties.normalizedBaseUrl())) {
            return "已启用但未配置 base-url。";
        }
        if (!isOpenAiCompatible(properties.getProvider())) {
            return "当前仅支持 provider=openai-compatible（DeepSeek / OpenAI / 兼容网关）。";
        }
        if (ready) {
            String model = properties.getModel() != null ? properties.getModel().trim() : "";
            return StringUtils.hasText(model)
                    ? "就绪：可调用模型 " + model
                    : "就绪：可调用模型（未填写 model 时由对端默认）。";
        }
        return "未就绪：请检查 AI 配置。";
    }

    /**
     * 解释指定 Trace；未启用或调用失败时返回 {@code degraded=true}，不抛 500。
     *
     * @param traceId Trace ID
     * @return 响应体；Trace 不存在时返回 null
     */
    public Map<String, Object> explain(String traceId) {
        InsightServerAiProperties properties = settingsService.effectiveAi();
        Map<String, Object> context = contextExportService.buildContext(traceId);
        if (context == null) {
            return null;
        }
        Map<String, Object> truncated = truncateContext(context, properties.getMaxInputSpans());
        Map<String, Object> nav = Map.of("traceId", traceId);

        Map<String, Object> gate = gateOrNull(properties, "trace", nav);
        if (gate != null) {
            return gate;
        }

        try {
            String raw = callChatCompletions(
                    properties,
                    """
                            你是 Spring Insight 分布式链路诊断助手。根据用户提供的 Trace Context JSON（已脱敏）做简要分析。
                            """ + InsightAiExplainSchema.JSON_OUTPUT_RULES + """
                            对本场景：优先指出失败或最慢的 Span（type=span，ref=spanId），再给处置建议。
                            """,
                    "请解释以下 Trace Context：\n```json\n"
                            + objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(truncated)
                            + "\n```");
            Map<String, Object> ok = completeExplain("trace", raw, properties, nav);
            auditLog.record("trace", traceId, Boolean.TRUE.equals(ok.get("degraded")), properties.getModel(),
                    String.valueOf(ok.getOrDefault("summary", "")));
            return ok;
        } catch (Exception e) {
            log.warn("[AI] 解释失败: traceId={}, error={}", traceId, e.getMessage());
            Map<String, Object> degraded = InsightAiExplainSchema.buildResponse(
                    "trace",
                    true,
                    "模型调用失败：" + safeMsg(e) + "。请检查「设置」中的 base-url/model/api-key；也可「复制 Context」。",
                    properties.getModel(),
                    properties.getProvider(),
                    null,
                    nav);
            auditLog.record("trace", traceId, true, properties.getModel(),
                    String.valueOf(degraded.getOrDefault("summary", "")));
            return degraded;
        }
    }

    /**
     * 对比两条 Trace：对齐同名操作、筛出耗时差 &gt; 20% 的 Span，再调用模型解读。
     *
     * @param traceIdA Trace A
     * @param traceIdB Trace B
     * @return 对比解读；任一侧 Trace 不存在时返回 null
     */
    public Map<String, Object> explainCompareTraces(String traceIdA, String traceIdB) {
        String idA = traceIdA != null ? traceIdA.trim() : "";
        String idB = traceIdB != null ? traceIdB.trim() : "";
        if (!StringUtils.hasText(idA) || !StringUtils.hasText(idB)) {
            return InsightAiExplainSchema.buildCompareResponse(
                    true, "失败", "请提供 traceIdA 与 traceIdB",
                    "", "", "", List.of(), List.of(), idA, idB);
        }
        if (idA.equals(idB)) {
            return InsightAiExplainSchema.buildCompareResponse(
                    true, "失败", "请选择两条不同的 Trace",
                    "", "", "", List.of(), List.of(), idA, idB);
        }

        List<TraceSpan> spansA = persistenceService.getTraceById(idA);
        List<TraceSpan> spansB = persistenceService.getTraceById(idB);
        if (spansA == null || spansA.isEmpty() || spansB == null || spansB.isEmpty()) {
            return null;
        }

        InsightServerAiProperties properties = settingsService.effectiveAi();
        String subject = idA + "|" + idB;
        Map<String, Object> gate = compareGateOrNull(properties, idA, idB);
        if (gate != null) {
            auditLog.record("compare-traces", subject, true, properties.getModel(),
                    String.valueOf(gate.getOrDefault("summary", "")));
            return gate;
        }

        List<InsightAiTraceCompare.DiffRow> diffs = InsightAiTraceCompare.significantDiffs(spansA, spansB);
        List<Map<String, Object>> factRows = InsightAiTraceCompare.toPayloadRows(diffs);
        long rootA = InsightAiTraceCompare.rootDurationMs(spansA);
        long rootB = InsightAiTraceCompare.rootDurationMs(spansB);

        if (factRows.isEmpty()) {
            String summary = "两条 Trace 对齐后未发现耗时差异超过 20% 的操作（A 约 "
                    + rootA + "ms，B 约 " + rootB + "ms）。";
            Map<String, Object> empty = InsightAiExplainSchema.buildCompareResponse(
                    false, "就绪", null,
                    properties.getModel(), properties.getProvider(),
                    summary, List.of(),
                    List.of("可核对瀑布中仅单侧出现的操作，或换一对耗时差更大的 Trace"),
                    idA, idB);
            auditLog.record("compare-traces", subject, false, properties.getModel(), summary);
            return empty;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("traceIdA", idA);
        payload.put("traceIdB", idB);
        payload.put("rootDurationA", rootA);
        payload.put("rootDurationB", rootB);
        payload.put("rootDelta", rootB - rootA);
        payload.put("significantDiffs", factRows);
        payload.put("threshold", "相对差 > 20%（按 operationName+remoteService 对齐，取同名 max 耗时）");

        try {
            String raw = callChatCompletions(
                    properties,
                    """
                            你是 Spring Insight 链路对比助手。用户提供两条 Trace 的显著差异操作（已按 operationName+remoteService 对齐）。
                            """ + InsightAiExplainSchema.COMPARE_JSON_OUTPUT_RULES + """
                            对本场景：说明 B 相对 A 变慢或变快的主要贡献操作，并给出可执行排查建议。
                            """,
                    "请对比解读以下 Trace 差异：\n```json\n"
                            + objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
                            + "\n```");
            Map<String, Object> parsed = InsightAiExplainSchema.parseCompareStructured(factRows, raw, objectMapper);
            if (!InsightAiExplainSchema.isStructuredOk(parsed)) {
                String msg = String.valueOf(parsed.getOrDefault("summary",
                        "模型未输出结构化结论。可换非推理模型，或增大 max_tokens 后重试。"));
                Map<String, Object> degraded = InsightAiExplainSchema.buildCompareResponse(
                        true, "失败", msg,
                        properties.getModel(), properties.getProvider(),
                        msg, factRowsWithBlankAnalysis(factRows), List.of(), idA, idB);
                auditLog.record("compare-traces", subject, true, properties.getModel(), msg);
                return degraded;
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> evidence = (List<Map<String, Object>>) parsed.getOrDefault("evidence", factRows);
            @SuppressWarnings("unchecked")
            List<String> suggestions = (List<String>) parsed.getOrDefault("suggestions", List.of());
            String summary = String.valueOf(parsed.getOrDefault("summary", ""));
            Map<String, Object> ok = InsightAiExplainSchema.buildCompareResponse(
                    false, "就绪", null,
                    properties.getModel(), properties.getProvider(),
                    summary, evidence, suggestions, idA, idB);
            auditLog.record("compare-traces", subject, false, properties.getModel(), summary);
            return ok;
        } catch (HttpTimeoutException e) {
            log.warn("[AI] Trace 对比超时: {} error={}", subject, e.getMessage());
            Map<String, Object> degraded = InsightAiExplainSchema.buildCompareResponse(
                    true, "超时", "模型调用超时，请稍后重试或增大 timeout。",
                    properties.getModel(), properties.getProvider(),
                    null, factRowsWithBlankAnalysis(factRows), List.of(), idA, idB);
            auditLog.record("compare-traces", subject, true, properties.getModel(),
                    String.valueOf(degraded.getOrDefault("summary", "")));
            return degraded;
        } catch (Exception e) {
            log.warn("[AI] Trace 对比失败: {} error={}", subject, e.getMessage());
            String reason = "模型调用失败：" + safeMsg(e);
            if (isTimeoutMessage(e)) {
                Map<String, Object> degraded = InsightAiExplainSchema.buildCompareResponse(
                        true, "超时", "模型调用超时，请稍后重试或增大 timeout。",
                        properties.getModel(), properties.getProvider(),
                        null, factRowsWithBlankAnalysis(factRows), List.of(), idA, idB);
                auditLog.record("compare-traces", subject, true, properties.getModel(),
                        String.valueOf(degraded.getOrDefault("summary", "")));
                return degraded;
            }
            Map<String, Object> degraded = InsightAiExplainSchema.buildCompareResponse(
                    true, "失败", reason,
                    properties.getModel(), properties.getProvider(),
                    null, factRowsWithBlankAnalysis(factRows), List.of(), idA, idB);
            auditLog.record("compare-traces", subject, true, properties.getModel(),
                    String.valueOf(degraded.getOrDefault("summary", "")));
            return degraded;
        }
    }

    /**
     * 上线前后变更归因：对比 hoursBefore / hoursAfter 两窗指标，由 AI 给出可能原因与排查建议。
     *
     * @param hoursBefore 上线前窗口小时
     * @param hoursAfter  上线后窗口小时（相对当前时刻）
     * @return 结构化结果（含 changes / possibleCauses）；降级时 degraded=true
     */
    public Map<String, Object> explainChangeAttribution(int hoursBefore, int hoursAfter) {
        InsightAiChangeAttribution.WindowBounds bounds =
                InsightAiChangeAttribution.bounds(hoursBefore, hoursAfter, System.currentTimeMillis());
        int hb = bounds.hoursBefore();
        int ha = bounds.hoursAfter();
        String subject = hb + "h|" + ha + "h";

        Map<String, Object> beforeWin = persistenceService.summarizeChangeWindow(
                bounds.beforeFrom(), bounds.beforeTo());
        Map<String, Object> afterWin = persistenceService.summarizeChangeWindow(
                bounds.afterFrom(), bounds.afterTo());
        List<Map<String, Object>> changes = InsightAiChangeAttribution.diffChanges(beforeWin, afterWin);
        String factSummary = InsightAiChangeAttribution.factSummary(changes, hb, ha);
        boolean aggregated = Boolean.TRUE.equals(beforeWin.get("aggregated"))
                || Boolean.TRUE.equals(afterWin.get("aggregated"));

        InsightServerAiProperties properties = settingsService.effectiveAi();
        Map<String, Object> gate = changeAttributionGateOrNull(properties, changes, factSummary, hb, ha);
        if (gate != null) {
            auditLog.record("change-attribution", subject, true, properties.getModel(),
                    String.valueOf(gate.getOrDefault("summary", "")));
            return withAggregated(gate, aggregated);
        }

        if (changes.isEmpty()) {
            Map<String, Object> empty = InsightAiExplainSchema.buildChangeAttributionResponse(
                    false, "就绪", null,
                    properties.getModel(), properties.getProvider(),
                    factSummary, List.of(), List.of(),
                    List.of("可扩大 hoursBefore / hoursAfter，或确认近期确有流量与发布"),
                    hb, ha);
            auditLog.record("change-attribution", subject, false, properties.getModel(), factSummary);
            return withAggregated(empty, aggregated);
        }

        Map<String, Object> payload = InsightAiChangeAttribution.buildPayload(
                bounds, beforeWin, afterWin, changes);
        try {
            String raw = callChatCompletions(
                    properties,
                    """
                            你是 Spring Insight 变更归因助手。以下是一个服务上线前后的指标对比（before=上线前窗口，after=上线后窗口）。
                            请分析可能的原因和排查建议。
                            """ + InsightAiExplainSchema.CHANGE_ATTRIBUTION_JSON_OUTPUT_RULES,
                    "请解读以下上线前后变更：\n```json\n"
                            + objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
                            + "\n```");
            Map<String, Object> parsed = InsightAiExplainSchema.parseChangeAttributionStructured(
                    changes, raw, objectMapper);
            if (!InsightAiExplainSchema.isStructuredOk(parsed)) {
                String msg = String.valueOf(parsed.getOrDefault("summary",
                        "模型未输出结构化结论。可换非推理模型，或增大 max_tokens 后重试。"));
                Map<String, Object> degraded = InsightAiExplainSchema.buildChangeAttributionResponse(
                        true, "失败", msg,
                        properties.getModel(), properties.getProvider(),
                        msg, changes, List.of(), List.of(), hb, ha);
                auditLog.record("change-attribution", subject, true, properties.getModel(), msg);
                return withAggregated(degraded, aggregated);
            }
            @SuppressWarnings("unchecked")
            List<String> causes = (List<String>) parsed.getOrDefault("possibleCauses", List.of());
            @SuppressWarnings("unchecked")
            List<String> suggestions = (List<String>) parsed.getOrDefault("suggestions", List.of());
            String summary = String.valueOf(parsed.getOrDefault("summary", factSummary));
            Map<String, Object> ok = InsightAiExplainSchema.buildChangeAttributionResponse(
                    false, "就绪", null,
                    properties.getModel(), properties.getProvider(),
                    summary, changes, causes, suggestions, hb, ha);
            auditLog.record("change-attribution", subject, false, properties.getModel(), summary);
            return withAggregated(ok, aggregated);
        } catch (HttpTimeoutException e) {
            log.warn("[AI] 变更归因超时: {} error={}", subject, e.getMessage());
            Map<String, Object> degraded = InsightAiExplainSchema.buildChangeAttributionResponse(
                    true, "超时", "模型调用超时，请稍后重试或增大 timeout。",
                    properties.getModel(), properties.getProvider(),
                    factSummary, changes, List.of(), List.of(), hb, ha);
            auditLog.record("change-attribution", subject, true, properties.getModel(),
                    String.valueOf(degraded.getOrDefault("summary", "")));
            return withAggregated(degraded, aggregated);
        } catch (Exception e) {
            log.warn("[AI] 变更归因失败: {} error={}", subject, e.getMessage());
            String reason = "模型调用失败：" + safeMsg(e);
            if (isTimeoutMessage(e)) {
                Map<String, Object> degraded = InsightAiExplainSchema.buildChangeAttributionResponse(
                        true, "超时", "模型调用超时，请稍后重试或增大 timeout。",
                        properties.getModel(), properties.getProvider(),
                        factSummary, changes, List.of(), List.of(), hb, ha);
                auditLog.record("change-attribution", subject, true, properties.getModel(),
                        String.valueOf(degraded.getOrDefault("summary", "")));
                return withAggregated(degraded, aggregated);
            }
            Map<String, Object> degraded = InsightAiExplainSchema.buildChangeAttributionResponse(
                    true, "失败", reason,
                    properties.getModel(), properties.getProvider(),
                    factSummary, changes, List.of(), List.of(), hb, ha);
            auditLog.record("change-attribution", subject, true, properties.getModel(),
                    String.valueOf(degraded.getOrDefault("summary", "")));
            return withAggregated(degraded, aggregated);
        }
    }

    /**
     * 调用太多时标成汇总，本地对比仍留在结果里。
     */
    private static Map<String, Object> withAggregated(Map<String, Object> body, boolean aggregated) {
        if (aggregated && body != null) {
            body.put("aggregated", true);
        }
        return body;
    }

    /**
     * 变更归因门禁：未启用 / 未配齐 / provider 不支持（仍返回本地 changes）。
     *
     * @param properties   AI 配置
     * @param changes      事实变更
     * @param factSummary  事实摘要
     * @param hoursBefore  上线前小时
     * @param hoursAfter   上线后小时
     * @return 降级体或 null
     */
    private Map<String, Object> changeAttributionGateOrNull(InsightServerAiProperties properties,
                                                            List<Map<String, Object>> changes,
                                                            String factSummary,
                                                            int hoursBefore,
                                                            int hoursAfter) {
        if (!properties.isEnabled()) {
            return InsightAiExplainSchema.buildChangeAttributionResponse(
                    true, "未启用",
                    "AI 未启用。请到控制台「设置」打开 AI 后再试。",
                    properties.getModel(), properties.getProvider(),
                    factSummary, changes, List.of(), List.of(), hoursBefore, hoursAfter);
        }
        if (!properties.isInvokeReady()) {
            return InsightAiExplainSchema.buildChangeAttributionResponse(
                    true, "失败",
                    "AI 已启用但未配齐 base-url / api-key。请到「设置」页填写后重试。",
                    properties.getModel(), properties.getProvider(),
                    factSummary, changes, List.of(), List.of(), hoursBefore, hoursAfter);
        }
        if (!isOpenAiCompatible(properties.getProvider())) {
            return InsightAiExplainSchema.buildChangeAttributionResponse(
                    true, "失败",
                    "当前仅支持 provider=openai-compatible（可用 DeepSeek / OpenAI / 兼容网关）。",
                    properties.getModel(), properties.getProvider(),
                    factSummary, changes, List.of(), List.of(), hoursBefore, hoursAfter);
        }
        return null;
    }

    /**
     * 对比场景门禁：未启用 / 未配齐 / provider 不支持。
     *
     * @param properties AI 配置
     * @param traceIdA   A
     * @param traceIdB   B
     * @return 降级体或 null
     */
    private Map<String, Object> compareGateOrNull(InsightServerAiProperties properties,
                                                  String traceIdA,
                                                  String traceIdB) {
        if (!properties.isEnabled()) {
            return InsightAiExplainSchema.buildCompareResponse(
                    true, "未启用",
                    "AI 未启用。请到控制台「设置」打开 AI 后再试。",
                    properties.getModel(), properties.getProvider(),
                    null, List.of(), List.of(), traceIdA, traceIdB);
        }
        if (!properties.isInvokeReady()) {
            return InsightAiExplainSchema.buildCompareResponse(
                    true, "失败",
                    "AI 已启用但未配齐 base-url / api-key。请到「设置」页填写后重试。",
                    properties.getModel(), properties.getProvider(),
                    null, List.of(), List.of(), traceIdA, traceIdB);
        }
        if (!isOpenAiCompatible(properties.getProvider())) {
            return InsightAiExplainSchema.buildCompareResponse(
                    true, "失败",
                    "当前仅支持 provider=openai-compatible（可用 DeepSeek / OpenAI / 兼容网关）。",
                    properties.getModel(), properties.getProvider(),
                    null, List.of(), List.of(), traceIdA, traceIdB);
        }
        return null;
    }

    private static List<Map<String, Object>> factRowsWithBlankAnalysis(List<Map<String, Object>> facts) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (facts == null) {
            return out;
        }
        for (Map<String, Object> fact : facts) {
            Map<String, Object> row = new LinkedHashMap<>(fact);
            row.putIfAbsent("analysis", "");
            row.remove("ratio");
            out.add(row);
            if (out.size() >= 5) {
                break;
            }
        }
        return out;
    }

    private static boolean isTimeoutMessage(Exception e) {
        String name = e.getClass().getName();
        if (name.contains("Timeout")) {
            return true;
        }
        String m = e.getMessage();
        return m != null && m.toLowerCase().contains("timed out");
    }

    /**
     * 解释错误分析聚合摘要（错误页「一键解读」）。
     *
     * @param hours 时间窗口小时；{@code <=0} 表示全部已存
     * @return 解释结果
     */
    public Map<String, Object> explainErrors(int hours) {
        InsightServerAiProperties properties = settingsService.effectiveAi();
        Map<String, Object> breakdown = persistenceService.findErrorBreakdown(hours);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("hours", hours);
        payload.put("totalErrorSpans", breakdown.get("total_error_spans"));
        payload.put("byService", limitList(breakdown.get("by_service"), 15));
        payload.put("byStatusCode", limitList(breakdown.get("by_status_code"), 10));
        payload.put("byException", limitList(breakdown.get("by_exception"), 10));
        Map<String, Object> nav = Map.of("hours", hours);

        Map<String, Object> gate = gateOrNull(properties, "errors", nav);
        if (gate != null) {
            return gate;
        }

        Number total = (Number) breakdown.getOrDefault("total_error_spans", 0);
        if (total == null || total.longValue() <= 0) {
            Map<String, Object> emptyParsed = new LinkedHashMap<>();
            emptyParsed.put("structured", true);
            emptyParsed.put("summary", "所选时间范围内没有错误 Span");
            emptyParsed.put("evidence", List.of());
            emptyParsed.put("suggestions", List.of("扩大时间窗口，或确认业务侧是否上报错误 Span"));
            return InsightAiExplainSchema.buildResponse(
                    "errors", false, null, properties.getModel(), properties.getProvider(), emptyParsed, nav);
        }
        try {
            String raw = callChatCompletions(
                    properties,
                    """
                            你是 Spring Insight 错误分析助手。根据用户提供的错误聚合 JSON（按服务 / 状态码 / 异常类）做简要解读。
                            """ + InsightAiExplainSchema.JSON_OUTPUT_RULES + """
                            对本场景：evidence 优先用 type=service / status / exception，ref 取 JSON 中已有键；
                            若有 sample_trace_id 可用 type=trace。建议应可直接指导下钻。
                            """,
                    "请解读以下错误分析摘要：\n```json\n"
                            + objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
                            + "\n```");
            Map<String, Object> ok = completeExplain("errors", raw, properties, nav);
            auditLog.record("errors", "hours=" + hours, Boolean.TRUE.equals(ok.get("degraded")), properties.getModel(),
                    String.valueOf(ok.getOrDefault("summary", "")));
            return ok;
        } catch (Exception e) {
            log.warn("[AI] 错误解读失败: hours={}, error={}", hours, e.getMessage());
            Map<String, Object> degraded = InsightAiExplainSchema.buildResponse(
                    "errors", true, "模型调用失败：" + safeMsg(e),
                    properties.getModel(), properties.getProvider(), null, nav);
            auditLog.record("errors", "hours=" + hours, true, properties.getModel(),
                    String.valueOf(degraded.getOrDefault("summary", "")));
            return degraded;
        }
    }

    /**
     * 解释拓扑边（源 → 目标）调用摘要。
     *
     * @param source 源服务
     * @param target 目标服务
     * @param hours  窗口小时
     * @return 解读结果
     */
    public Map<String, Object> explainDependency(String source, String target, int hours) {
        InsightServerAiProperties properties = settingsService.effectiveAi();
        List<Map<String, Object>> deps = persistenceService.getServiceDependencies(hours);
        Map<String, Object> edge = null;
        for (Map<String, Object> row : deps) {
            String s = String.valueOf(row.getOrDefault("source_service", row.get("sourceService")));
            String t = String.valueOf(row.getOrDefault("target_service", row.get("targetService")));
            if (source.equals(s) && target.equals(t)) {
                edge = row;
                break;
            }
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", source);
        payload.put("target", target);
        payload.put("hours", hours);
        payload.put("edge", edge);

        Map<String, Object> nav = new LinkedHashMap<>();
        nav.put("source", source);
        nav.put("target", target);
        nav.put("hours", hours);

        String subject = source + "->" + target;
        Map<String, Object> gate = gateOrNull(properties, "dependency", nav);
        if (gate != null) {
            return gate;
        }
        if (edge == null) {
            return InsightAiExplainSchema.buildResponse(
                    "dependency",
                    true,
                    "所选时段内没有 " + subject + " 的调用链路。",
                    properties.getModel(),
                    properties.getProvider(),
                    null,
                    nav);
        }
        try {
            String raw = callChatCompletions(
                    properties,
                    """
                            你是 Spring Insight 拓扑助手。根据服务间调用链路 JSON（调用次数、平均耗时等）说明这条调用关系可能意味着什么。
                            """ + InsightAiExplainSchema.JSON_OUTPUT_RULES + """
                            对本场景：至少一条 evidence 使用 type=edge，ref 为「源服务->目标服务」；
                            建议侧重超时、错误率与下游容量。
                            """,
                    "请解释调用链路：\n```json\n"
                            + objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
                            + "\n```");
            Map<String, Object> ok = completeExplain("dependency", raw, properties, nav);
            auditLog.record("dependency", subject, Boolean.TRUE.equals(ok.get("degraded")), properties.getModel(),
                    String.valueOf(ok.getOrDefault("summary", "")));
            return ok;
        } catch (Exception e) {
            log.warn("[AI] 调用链路解读失败: {} error={}", subject, e.getMessage());
            Map<String, Object> degraded = InsightAiExplainSchema.buildResponse(
                    "dependency", true, "模型调用失败：" + safeMsg(e),
                    properties.getModel(), properties.getProvider(), null, nav);
            auditLog.record("dependency", subject, true, properties.getModel(),
                    String.valueOf(degraded.getOrDefault("summary", "")));
            return degraded;
        }
    }

    /**
     * 时段洞察 AI 小结：先算事实，再喂模型。
     * <p>
     * 失败时 {@code degraded=true}，面板只展示失败原因（事实 headline 已在上方卡片，不再重复进 summary，避免「成功结论 + 失败原因」并存）。
     * </p>
     *
     * @param hours 时段小时；{@code <=0} 表示全部已存（无环比）
     * @return schemaVersion=1 解读；含 {@code factsHeadline}
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> explainPeriod(int hours) {
        InsightServerAiProperties properties = settingsService.effectiveAi();
        Map<String, Object> facts = periodInsightService.build(hours);
        String headline = String.valueOf(facts.getOrDefault("headline", ""));
        Map<String, Object> nav = new LinkedHashMap<>();
        nav.put("hours", hours);

        Map<String, Object> gate = gateOrNull(properties, "period", nav);
        if (gate != null) {
            return periodDegraded(properties, nav, headline, String.valueOf(gate.getOrDefault("summary", "")));
        }

        Map<String, Object> current = facts.get("current") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();
        long spans = current.get("spanCount") instanceof Number n ? n.longValue() : 0L;
        if (spans <= 0) {
            Map<String, Object> emptyParsed = new LinkedHashMap<>();
            emptyParsed.put("structured", true);
            emptyParsed.put("summary", StringUtils.hasText(headline) ? headline : "所选时段暂无 Span");
            emptyParsed.put("evidence", List.of());
            emptyParsed.put("suggestions", List.of("确认业务服务已上报，或扩大时间范围"));
            Map<String, Object> body = InsightAiExplainSchema.buildResponse(
                    "period", false, null, properties.getModel(), properties.getProvider(), emptyParsed, nav);
            body.put("factsHeadline", headline);
            return body;
        }

        int maxPerHour = properties.getPeriodMaxPerHour() > 0 ? properties.getPeriodMaxPerHour() : 20;
        if (!tryAcquirePeriodQuota(maxPerHour)) {
            return periodDegraded(properties, nav, headline,
                    "本小时时段 AI 小结已达上限（" + maxPerHour + " 次）。请稍后再试，或在设置中调高「时段 AI 每小时上限」。");
        }

        Map<String, Object> payload = slimPeriodFacts(facts);
        try {
            // 推理模型思考占 token，时段小结抬高下限，降低 finish_reason=length
            String raw = callChatCompletions(
                    properties,
                    """
                            你是 Spring Insight 时段洞察助手。根据「本时段 vs 此前同等时长」事实 JSON 做简要小结。
                            """ + InsightAiExplainSchema.JSON_OUTPUT_RULES + """
                            对本场景：
                            - summary 用中文概括环比与风险，不超过 80 字；
                            - evidence 优先 type=service / edge / trace / errors；edge 的 ref 为「源->目标」；
                            - 样本过少时明确说明不宜下结论，勿夸大。
                            """,
                    "请解读以下时段事实：\n```json\n"
                            + objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
                            + "\n```",
                    1600);
            Map<String, Object> ok = completeExplain("period", raw, properties, nav);
            ok.put("factsHeadline", headline);
            auditLog.record("period", "hours=" + hours, Boolean.TRUE.equals(ok.get("degraded")),
                    properties.getModel(), String.valueOf(ok.getOrDefault("summary", "")));
            return ok;
        } catch (Exception e) {
            log.warn("[AI] 时段解读失败: hours={}, error={}", hours, e.getMessage());
            Map<String, Object> degraded = periodDegraded(
                    properties, nav, headline, friendlyPeriodAiError(e));
            auditLog.record("period", "hours=" + hours, true, properties.getModel(),
                    String.valueOf(degraded.getOrDefault("summary", "")));
            return degraded;
        }
    }

    /**
     * AI 不可用或失败时：面板只展示一条原因；事实 headline 单独放在 {@code factsHeadline}。
     *
     * @param properties AI 配置
     * @param nav        跳转上下文
     * @param headline   事实一句话（给前端备用，不写入 summary）
     * @param aiMessage  AI 侧原因（作为 summary）
     * @return 降级响应
     */
    private Map<String, Object> periodDegraded(InsightServerAiProperties properties,
                                               Map<String, Object> nav,
                                               String headline,
                                               String aiMessage) {
        String reason = StringUtils.hasText(aiMessage) ? aiMessage.trim() : "AI 小结未能生成";
        Map<String, Object> parsed = new LinkedHashMap<>();
        parsed.put("structured", true);
        parsed.put("summary", reason);
        parsed.put("evidence", List.of());
        parsed.put("suggestions", List.of());
        Map<String, Object> body = InsightAiExplainSchema.buildResponse(
                "period",
                true,
                null,
                properties.getModel(),
                properties.getProvider(),
                parsed,
                nav);
        body.put("factsHeadline", headline != null ? headline : "");
        return body;
    }

    /**
     * 将模型异常收成用户可读的一句，避免堆叠技术字段。
     *
     * @param e 调用异常
     * @return 短文案
     */
    private static String friendlyPeriodAiError(Exception e) {
        String m = e.getMessage() != null ? e.getMessage() : "";
        if (m.contains("finish_reason=length") || m.contains("思考过程")) {
            return "AI 小结失败：模型输出被截断或未给出结论。请在设置中增大 max_tokens，或改用非推理模型后重试。";
        }
        return "AI 小结失败：" + safeMsg(e);
    }

    /**
     * 压缩时段事实，控制 token。
     *
     * @param facts {@link InsightPeriodInsightService#build(int)} 结果
     * @return 供模型阅读的精简 Map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> slimPeriodFacts(Map<String, Object> facts) {
        Map<String, Object> slim = new LinkedHashMap<>();
        slim.put("hours", facts.get("hours"));
        slim.put("compare", facts.get("compare"));
        slim.put("headline", facts.get("headline"));
        slim.put("window", facts.get("window"));
        slim.put("previousWindow", facts.get("previousWindow"));
        slim.put("delta", facts.get("delta"));
        Map<String, Object> current = facts.get("current") instanceof Map<?, ?> m
                ? (Map<String, Object>) m
                : Map.of();
        Map<String, Object> curSlim = new LinkedHashMap<>();
        curSlim.put("spanCount", current.get("spanCount"));
        curSlim.put("errorSpanCount", current.get("errorSpanCount"));
        curSlim.put("errorServices", limitList(current.get("errorServices"), 5));
        curSlim.put("slowServices", limitList(current.get("slowServices"), 5));
        curSlim.put("hotEdges", limitList(current.get("hotEdges"), 5));
        curSlim.put("sampleErrorTraceIds", limitList(current.get("sampleErrorTraceIds"), 3));
        curSlim.put("sampleSlowTraceIds", limitList(current.get("sampleSlowTraceIds"), 3));
        slim.put("current", curSlim);
        if (facts.get("previous") instanceof Map<?, ?> prevRaw) {
            Map<String, Object> prev = (Map<String, Object>) prevRaw;
            slim.put("previous", Map.of(
                    "spanCount", prev.getOrDefault("spanCount", 0),
                    "errorSpanCount", prev.getOrDefault("errorSpanCount", 0)));
        }
        return slim;
    }

    /**
     * 告警触发时的短解读：写入 Webhook/邮件的 {@code aiSummary} / {@code aiSuggestions}。
     * <p>
     * 未开 attachToAlerts、未配齐、或触达每小时上限时返回 {@code skipped=true}，不调模型。
     * </p>
     *
     * @param serviceName   告警服务
     * @param metric        指标名
     * @param value         当前指标值
     * @param threshold     阈值
     * @param windowMinutes 窗口分钟
     * @return 供告警 payload 合并的字段
     */
    public Map<String, Object> explainForAlert(String serviceName,
                                               String metric,
                                               double value,
                                               double threshold,
                                               int windowMinutes) {
        InsightServerAiProperties properties = settingsService.effectiveAi();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("aiAttached", false);
        if (!properties.isAttachToAlerts()) {
            out.put("skipped", true);
            out.put("skipReason", "attachToAlerts=false");
            return out;
        }
        if (!properties.isInvokeReady()) {
            out.put("skipped", true);
            out.put("skipReason", "ai_not_ready");
            return out;
        }
        if (!isOpenAiCompatible(properties.getProvider())) {
            out.put("skipped", true);
            out.put("skipReason", "provider_unsupported");
            return out;
        }
        int maxPerHour = properties.getAlertMaxPerHour() > 0 ? properties.getAlertMaxPerHour() : 10;
        if (!tryAcquireAlertQuota(maxPerHour)) {
            out.put("skipped", true);
            out.put("skipReason", "rate_limited");
            log.info("[AI] 告警解读达每小时上限({})，本次只推指标", maxPerHour);
            return out;
        }

        // 错误聚合按小时桶；短窗口也至少取近 1 小时摘要
        int hours = Math.max(1, (int) Math.ceil(windowMinutes / 60.0));
        Map<String, Object> breakdown = persistenceService.findErrorBreakdown(hours);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("serviceName", serviceName);
        payload.put("metric", metric);
        payload.put("value", value);
        payload.put("threshold", threshold);
        payload.put("windowMinutes", windowMinutes);
        payload.put("totalErrorSpans", breakdown.get("total_error_spans"));
        payload.put("byService", filterServiceRows(breakdown.get("by_service"), serviceName, 5));
        payload.put("byStatusCode", limitList(breakdown.get("by_status_code"), 5));
        payload.put("byException", limitList(breakdown.get("by_exception"), 5));

        try {
            String raw = callChatCompletions(
                    properties,
                    """
                            你是 Spring Insight 告警助手。根据告警指标与错误聚合 JSON，用极短中文说明为何触发、先查什么。
                            """ + InsightAiExplainSchema.JSON_OUTPUT_RULES + """
                            对本场景：summary 不超过 60 字；suggestions 最多 3 条；evidence 可空或 1～2 条 type=service/status/exception。
                            """,
                    "请解读以下告警上下文：\n```json\n"
                            + objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(payload)
                            + "\n```");
            Map<String, Object> parsed = InsightAiExplainSchema.parseStructured(raw, objectMapper);
            out.put("aiAttached", true);
            if (!InsightAiExplainSchema.isStructuredOk(parsed)) {
                out.put("aiDegraded", true);
                out.put("aiSummary", String.valueOf(parsed.getOrDefault("summary",
                        "模型未输出结构化结论")));
                out.put("aiSuggestions", List.of());
            } else {
                out.put("aiDegraded", false);
                out.put("aiSummary", String.valueOf(parsed.getOrDefault("summary", "")));
                @SuppressWarnings("unchecked")
                List<String> suggestions = (List<String>) parsed.getOrDefault("suggestions", List.of());
                out.put("aiSuggestions", suggestions);
            }
            out.put("aiModel", properties.getModel() != null ? properties.getModel() : "");
            auditLog.record("alert", serviceName, Boolean.TRUE.equals(out.get("aiDegraded")), properties.getModel(),
                    String.valueOf(out.get("aiSummary")));
            return out;
        } catch (Exception e) {
            log.warn("[AI] 告警解读失败: service={}, error={}", serviceName, e.getMessage());
            out.put("aiAttached", true);
            out.put("aiDegraded", true);
            out.put("aiSummary", "模型调用失败：" + safeMsg(e));
            out.put("aiSuggestions", List.of());
            out.put("aiModel", properties.getModel() != null ? properties.getModel() : "");
            auditLog.record("alert", serviceName, true, properties.getModel(),
                    String.valueOf(out.get("aiSummary")));
            return out;
        }
    }

    /**
     * 尝试占用一次告警 AI 配额（滑动 1 小时窗口）。
     *
     * @param maxPerHour 上限
     * @return 是否允许本次调用
     */
    boolean tryAcquireAlertQuota(int maxPerHour) {
        return tryAcquireQuota(alertAiCallTimes, maxPerHour);
    }

    /**
     * 尝试占用一次时段 AI 配额（滑动 1 小时窗口）。
     *
     * @param maxPerHour 上限
     * @return 是否允许本次调用
     */
    boolean tryAcquirePeriodQuota(int maxPerHour) {
        return tryAcquireQuota(periodAiCallTimes, maxPerHour);
    }

    /**
     * 滑动 1 小时窗口配额。
     *
     * @param times      调用时间戳队列
     * @param maxPerHour 上限；{@code <=0} 视为不允许
     * @return 是否允许
     */
    private static boolean tryAcquireQuota(ConcurrentLinkedDeque<Long> times, int maxPerHour) {
        if (maxPerHour <= 0) {
            return false;
        }
        long now = System.currentTimeMillis();
        long cutoff = now - 3_600_000L;
        while (true) {
            Long oldest = times.peekFirst();
            if (oldest == null || oldest >= cutoff) {
                break;
            }
            times.pollFirst();
        }
        if (times.size() >= maxPerHour) {
            return false;
        }
        times.addLast(now);
        return true;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> filterServiceRows(Object raw, String serviceName, int max) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> matched = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> row)) {
                continue;
            }
            Object name = row.get("service_name");
            if (name == null) {
                name = row.get("serviceName");
            }
            if (serviceName != null && serviceName.equals(String.valueOf(name))) {
                matched.add((Map<String, Object>) row);
            }
        }
        if (matched.isEmpty()) {
            Object limited = limitList(raw, max);
            if (limited instanceof List<?> l) {
                List<Map<String, Object>> copy = new ArrayList<>();
                for (Object o : l) {
                    if (o instanceof Map<?, ?> m) {
                        copy.add((Map<String, Object>) m);
                    }
                }
                return copy;
            }
            return List.of();
        }
        return matched.size() <= max ? matched : matched.subList(0, max);
    }

    /**
     * 未启用 / 未配齐 / provider 不支持时返回降级响应，否则 null。
     *
     * @param properties AI 配置
     * @param kind       场景
     * @param nav        导航上下文
     * @return 降级体或 null
     */
    private Map<String, Object> gateOrNull(InsightServerAiProperties properties,
                                           String kind,
                                           Map<String, Object> nav) {
        if (!properties.isEnabled()) {
            return InsightAiExplainSchema.buildResponse(
                    kind, true,
                    "AI 未启用。请到控制台「设置」打开 AI，或「复制 Context」粘贴到任意 LLM。",
                    properties.getModel(), properties.getProvider(), null, nav);
        }
        if (!properties.isInvokeReady()) {
            return InsightAiExplainSchema.buildResponse(
                    kind, true,
                    "AI 已启用但未配齐 base-url / api-key。请到「设置」页填写后重试。",
                    properties.getModel(), properties.getProvider(), null, nav);
        }
        if (!isOpenAiCompatible(properties.getProvider())) {
            return InsightAiExplainSchema.buildResponse(
                    kind, true,
                    "当前仅支持 provider=openai-compatible（可用 DeepSeek / OpenAI / 兼容网关）。",
                    properties.getModel(), properties.getProvider(), null, nav);
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Object limitList(Object raw, int max) {
        if (!(raw instanceof List<?> list) || list.size() <= max) {
            return raw;
        }
        return list.subList(0, max);
    }

    /**
     * @param context       原始 Context
     * @param maxInputSpans 最大 Span 条数
     * @return 可能截断后的副本
     */
    @SuppressWarnings("unchecked")
    Map<String, Object> truncateContext(Map<String, Object> context, int maxInputSpans) {
        Map<String, Object> copy = new LinkedHashMap<>(context);
        Object spansObj = copy.get("spans");
        if (!(spansObj instanceof List<?> spans) || spans.isEmpty()) {
            return copy;
        }
        int max = maxInputSpans > 0 ? maxInputSpans : 40;
        if (spans.size() <= max) {
            return copy;
        }
        List<Map<String, Object>> keep = new ArrayList<>(max);
        for (Object o : spans) {
            if (!(o instanceof Map<?, ?> row)) {
                continue;
            }
            Object success = row.get("success");
            if (Boolean.FALSE.equals(success) && keep.size() < max) {
                keep.add((Map<String, Object>) row);
            }
        }
        for (Object o : spans) {
            if (keep.size() >= max) {
                break;
            }
            if (!(o instanceof Map<?, ?> row)) {
                continue;
            }
            if (!keep.contains(row)) {
                keep.add((Map<String, Object>) row);
            }
        }
        copy.put("spans", keep);
        copy.put("truncated", true);
        copy.put("originalSpanCount", spans.size());
        return copy;
    }

    /**
     * 解析模型原文：无结构化 JSON 时降级，避免把思考草稿展示为结论。
     *
     * @param kind       场景
     * @param raw        模型正文
     * @param properties AI 配置
     * @param nav        跳转上下文
     * @return 统一响应
     */
    private Map<String, Object> completeExplain(String kind,
                                                String raw,
                                                InsightServerAiProperties properties,
                                                Map<String, Object> nav) {
        Map<String, Object> parsed = InsightAiExplainSchema.parseStructured(raw, objectMapper);
        if (!InsightAiExplainSchema.isStructuredOk(parsed)) {
            String msg = String.valueOf(parsed.getOrDefault("summary",
                    "模型未输出结构化结论。可换非推理模型，或增大 max_tokens 后重试。"));
            return InsightAiExplainSchema.buildResponse(
                    kind, true, msg, properties.getModel(), properties.getProvider(), null, nav);
        }
        return InsightAiExplainSchema.buildResponse(
                kind, false, null, properties.getModel(), properties.getProvider(), parsed, nav);
    }

    private String callChatCompletions(InsightServerAiProperties properties,
                                       String systemPrompt,
                                       String userContent) throws Exception {
        return callChatCompletions(properties, systemPrompt, userContent, 600);
    }

    /**
     * @param properties   AI 配置
     * @param systemPrompt system
     * @param userContent  user
     * @param minMaxTokens max_tokens 下限（推理模型可抬高）
     * @return assistant 文本
     */
    private String callChatCompletions(InsightServerAiProperties properties,
                                       String systemPrompt,
                                       String userContent,
                                       int minMaxTokens) throws Exception {
        String url = properties.normalizedBaseUrl() + "/chat/completions";
        int timeoutMs = properties.getTimeoutMs() > 0 ? properties.getTimeoutMs() : 30_000;

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", properties.getModel());
        int maxTokens = properties.getMaxTokens() > 0 ? properties.getMaxTokens() : 800;
        int floor = Math.max(600, minMaxTokens);
        body.put("max_tokens", Math.max(maxTokens, floor));
        body.put("temperature", 0.2);

        List<Map<String, String>> messages = new ArrayList<>(2);
        messages.add(Map.of("role", "system", "content", systemPrompt));
        messages.add(Map.of("role", "user", "content", userContent));
        body.put("messages", messages);

        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + properties.normalizedApiKey())
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("HTTP " + status + ": " + abbreviate(response.body(), 200));
        }
        return extractContent(response.body());
    }

    /**
     * 从 Chat Completions 响应取出 assistant 文本。
     * <p>
     * 兼容：字符串 {@code content}、多段 content 数组、部分推理模型的
     * {@code reasoning_content}（仅作兜底，优先正式 content）。
     * </p>
     *
     * @param responseBody Chat Completions JSON
     * @return assistant 文本
     */
    String extractContent(String responseBody) throws Exception {
        JsonNode root = objectMapper.readTree(responseBody);
        JsonNode choice0 = root.path("choices").path(0);
        if (choice0.isMissingNode() || choice0.isNull()) {
            throw new IllegalStateException(
                    "响应缺少 choices[0]：" + abbreviate(responseBody, 180));
        }
        JsonNode message = choice0.path("message");
        String fromContent = readMessageText(message.path("content"));
        if (StringUtils.hasText(fromContent)) {
            return fromContent.trim();
        }
        // 推理模型：content 常为空，仅 reasoning_content 有草稿；只有抽出含 summary 的 JSON 才可用
        String fromReasoning = readMessageText(message.path("reasoning_content"));
        if (!StringUtils.hasText(fromReasoning)) {
            fromReasoning = readMessageText(message.path("reasoning"));
        }
        if (StringUtils.hasText(fromReasoning)) {
            String json = InsightAiExplainSchema.extractJsonObject(fromReasoning);
            if (StringUtils.hasText(json) && json.contains("\"summary\"")) {
                log.warn("[AI] content 为空，已从 reasoning_content 提取 JSON；finish_reason={}",
                        choice0.path("finish_reason").asText(""));
                return json;
            }
            throw new IllegalStateException(
                    "模型仅返回思考过程、未在正文给出 JSON 结论。可换非推理模型，或增大 max_tokens 后重试。"
                            + " finish_reason=" + choice0.path("finish_reason").asText("?"));
        }
        String finish = choice0.path("finish_reason").asText("");
        String refusal = readMessageText(message.path("refusal"));
        String hint = StringUtils.hasText(refusal)
                ? "refusal=" + abbreviate(refusal, 80)
                : "finish_reason=" + (finish.isBlank() ? "?" : finish);
        throw new IllegalStateException(
                "响应缺少可用正文（content）；" + hint + "；"
                        + abbreviate(responseBody, 160));
    }

    /**
     * 读取 message 字段：纯文本，或 OpenAI 多段 content 数组中的 text。
     *
     * @param node content / reasoning_content 节点
     * @return 拼接后的文本；无有效内容时为空串
     */
    private static String readMessageText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText();
        }
        if (node.isArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonNode part : node) {
                if (part == null || part.isNull()) {
                    continue;
                }
                if (part.isTextual()) {
                    sb.append(part.asText());
                    continue;
                }
                String text = part.path("text").asText("");
                if (!text.isBlank()) {
                    sb.append(text);
                    continue;
                }
                // 少数网关用 content 字段嵌套
                String nested = part.path("content").asText("");
                if (!nested.isBlank()) {
                    sb.append(nested);
                }
            }
            return sb.toString();
        }
        // 个别实现把 content 做成对象
        if (node.isObject()) {
            String text = node.path("text").asText("");
            if (!text.isBlank()) {
                return text;
            }
            return node.path("content").asText("");
        }
        return "";
    }

    private static boolean isOpenAiCompatible(String provider) {
        if (!StringUtils.hasText(provider)) {
            return true;
        }
        String p = provider.trim().toLowerCase();
        return "openai-compatible".equals(p) || "openai".equals(p) || "deepseek".equals(p);
    }

    private static String safeMsg(Exception e) {
        String m = e.getMessage();
        return m != null && !m.isBlank() ? abbreviate(m, 160) : e.getClass().getSimpleName();
    }

    private static String abbreviate(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\n', ' ').trim();
        return t.length() <= max ? t : t.substring(0, max) + "...";
    }
}
