package io.github.iweidujiang.springinsight.server.presence;

import io.github.iweidujiang.springinsight.server.config.InsightServerPresenceProperties;
import io.github.iweidujiang.springinsight.storage.service.TraceSpanPersistenceService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 按最近活动时间判定服务 Online / Stale。
 * <p>
 * 最近活动 = max(最近 Span，最近 Agent 心跳)；无心跳时行为与仅按 Span 判定一致。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026-11-10
 */
@Service
public class ServicePresenceService {

    /** 近期有上报 */
    public static final String ONLINE = "online";
    /** 超过阈值无新活动 */
    public static final String STALE = "stale";
    /** 未见过任何 Span / 心跳 */
    public static final String UNKNOWN = "unknown";

    private final TraceSpanPersistenceService persistenceService;
    private final AgentHeartbeatStore heartbeatStore;
    private final InsightServerPresenceProperties properties;

    /**
     * @param persistenceService Span 查询门面
     * @param heartbeatStore     Agent 心跳缓存
     * @param properties         沉默阈值
     */
    public ServicePresenceService(TraceSpanPersistenceService persistenceService,
                                  AgentHeartbeatStore heartbeatStore,
                                  InsightServerPresenceProperties properties) {
        this.persistenceService = persistenceService;
        this.heartbeatStore = heartbeatStore;
        this.properties = properties;
    }

    /**
     * 根据最近活动时间判定存活状态。
     *
     * @param lastActivityEpochMs 最近活动（Span 或心跳）；{@code null}/{@code <=0} 视为未知
     * @param nowEpochMs          当前时刻
     * @return {@link #ONLINE} / {@link #STALE} / {@link #UNKNOWN}
     */
    public String classify(Long lastActivityEpochMs, long nowEpochMs) {
        if (lastActivityEpochMs == null || lastActivityEpochMs <= 0L) {
            return UNKNOWN;
        }
        long age = Math.max(0L, nowEpochMs - lastActivityEpochMs);
        if (age <= properties.staleThresholdMillis()) {
            return ONLINE;
        }
        return STALE;
    }

    /**
     * 合并 Span 与心跳时间，取较新者。
     *
     * @param spanEpochMs      最近 Span；可空
     * @param heartbeatEpochMs 最近心跳；可空
     * @return 合并后的活动时间；皆无则 {@code null}
     */
    static Long mergeActivity(Long spanEpochMs, Long heartbeatEpochMs) {
        long span = spanEpochMs != null && spanEpochMs > 0L ? spanEpochMs : 0L;
        long hb = heartbeatEpochMs != null && heartbeatEpochMs > 0L ? heartbeatEpochMs : 0L;
        long merged = Math.max(span, hb);
        return merged > 0L ? merged : null;
    }

    /**
     * 全量服务存活列表（按服务名排序）。
     * <p>
     * 含仅有心跳、尚无 Span 的服务，避免低流量实例从列表中消失。
     * </p>
     *
     * @return 每行含 presence / last_activity_* / quiet_minutes 等
     */
    public List<Map<String, Object>> listPresence() {
        long now = System.currentTimeMillis();
        Map<String, Long> spanActivity = persistenceService.getLastActivityEpochMsByService();
        Map<String, Long> heartbeats = heartbeatStore.snapshot();
        Set<String> names = new LinkedHashSet<>();
        names.addAll(spanActivity.keySet());
        names.addAll(heartbeats.keySet());
        List<String> sorted = new ArrayList<>(names);
        sorted.sort(String::compareTo);
        Map<String, List<String>> spanEnvs = spanEnvironments();
        List<Map<String, Object>> out = new ArrayList<>(sorted.size());
        for (String name : sorted) {
            Long merged = mergeActivity(spanActivity.get(name), heartbeats.get(name));
            out.add(toRow(name, merged, now, spanEnvs));
        }
        return out;
    }

    /**
     * 单个服务的存活快照。
     *
     * @param serviceName 服务名
     * @return 存活字段；服务名为空时 presence=unknown
     */
    public Map<String, Object> presenceFor(String serviceName) {
        long now = System.currentTimeMillis();
        String svc = serviceName == null ? "" : serviceName.trim();
        Map<String, List<String>> spanEnvs = spanEnvironments();
        if (svc.isEmpty()) {
            return toRow("", null, now, spanEnvs);
        }
        Long span = persistenceService.getLastActivityEpochMsByService().get(svc);
        var hbOpt = heartbeatStore.getLastHeartbeatEpochMs(svc);
        Long hb = hbOpt.isPresent() ? hbOpt.getAsLong() : null;
        return toRow(svc, mergeActivity(span, hb), now, spanEnvs);
    }

    /**
     * 把存活字段挂到已有服务行（按 {@code service_name} / {@code serviceName} 匹配）。
     *
     * @param rows 延迟摘要等行
     * @return 同一列表（原地补充字段）
     */
    public List<Map<String, Object>> attachPresence(List<Map<String, Object>> rows) {
        if (rows == null || rows.isEmpty()) {
            return rows;
        }
        long now = System.currentTimeMillis();
        Map<String, Long> spanActivity = persistenceService.getLastActivityEpochMsByService();
        Map<String, Long> heartbeats = heartbeatStore.snapshot();
        Map<String, List<String>> spanEnvs = spanEnvironments();
        for (Map<String, Object> row : rows) {
            if (row == null) {
                continue;
            }
            Object rawName = row.containsKey("service_name") ? row.get("service_name") : row.get("serviceName");
            String name = rawName == null ? "" : String.valueOf(rawName).trim();
            Long merged = mergeActivity(spanActivity.get(name), heartbeats.get(name));
            Map<String, Object> presence = toRow(name, merged, now, spanEnvs);
            row.putAll(presence);
            // 保留原 service_name，避免被空 name 覆盖
            if (!name.isEmpty() && !row.containsKey("service_name")) {
                row.put("service_name", name);
            }
        }
        return rows;
    }

    /**
     * 组装一行存活字段（不含重复写 service_name 以外的业务 KPI）。
     *
     * @param serviceName         服务名
     * @param lastActivityEpochMs 最近活动（已合并 Span / 心跳）
     * @param nowEpochMs          当前时刻
     * @param spanEnvs            各服务在链路上出现过的环境名；可空
     * @return 字段 Map
     */
    Map<String, Object> toRow(String serviceName,
                              Long lastActivityEpochMs,
                              long nowEpochMs,
                              Map<String, List<String>> spanEnvs) {
        String presence = classify(lastActivityEpochMs, nowEpochMs);
        int threshold = properties.normalizedStaleThresholdMinutes();
        Map<String, Object> row = new LinkedHashMap<>();
        if (serviceName != null && !serviceName.isEmpty()) {
            row.put("service_name", serviceName);
        }
        row.put("presence", presence);
        row.put("env", envLabel(serviceName, spanEnvs));
        row.put("stale_threshold_minutes", threshold);
        if (lastActivityEpochMs != null && lastActivityEpochMs > 0L) {
            row.put("last_activity_epoch_ms", lastActivityEpochMs);
            row.put("last_activity_at", Instant.ofEpochMilli(lastActivityEpochMs)
                    .truncatedTo(ChronoUnit.SECONDS)
                    .toString());
            long quietMs = Math.max(0L, nowEpochMs - lastActivityEpochMs);
            row.put("quiet_minutes", quietMs / 60_000L);
        } else {
            row.put("last_activity_epoch_ms", null);
            row.put("last_activity_at", null);
            row.put("quiet_minutes", null);
        }
        return row;
    }

    /**
     * 链路上的环境名。查询失败或尚未实现时当空，避免服务列表整页失败。
     */
    private Map<String, List<String>> spanEnvironments() {
        try {
            Map<String, List<String>> raw = persistenceService.environmentsByService();
            return raw == null ? Map.of() : raw;
        } catch (RuntimeException ex) {
            return Map.of();
        }
    }

    /**
     * 心跳环境与链路上出现过的环境取并集，按字典序用顿号连接。都没有则空串。
     */
    private String envLabel(String serviceName, Map<String, List<String>> spanEnvs) {
        Set<String> names = new TreeSet<>();
        String heartbeatEnv = heartbeatStore.envOf(serviceName);
        if (!heartbeatEnv.isEmpty()) {
            names.add(heartbeatEnv);
        }
        if (serviceName != null && spanEnvs != null) {
            List<String> fromSpans = spanEnvs.get(serviceName);
            if (fromSpans != null) {
                for (String env : fromSpans) {
                    if (env != null && !env.isBlank()) {
                        names.add(env.trim());
                    }
                }
            }
        }
        if (names.isEmpty()) {
            return "";
        }
        return String.join("、", names);
    }
}
