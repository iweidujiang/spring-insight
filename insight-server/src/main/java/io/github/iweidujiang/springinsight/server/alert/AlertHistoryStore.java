package io.github.iweidujiang.springinsight.server.alert;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 进程内告警历史环形缓冲（触发 / 恢复 / 升级 / 冷却结束）；重启清空。
 * 同一服务、同一指标在恢复前再次触发时，累加这一行的次数，不另开一行。
 *
 * @author 苏渡苇
 * @since 2026-11-10
 */
@Component
public class AlertHistoryStore {

    /** 最多保留条数 */
    public static final int MAX_EVENTS = 200;

    public static final String EVENT_FIRE = "fire";
    public static final String EVENT_RECOVER = "recover";
    public static final String EVENT_ESCALATE = "escalate";
    /** 冷却刚结束、仍可再次推送（未恢复时） */
    public static final String EVENT_COOLDOWN_END = "cooldown_end";

    private final ArrayDeque<Map<String, Object>> events = new ArrayDeque<>();

    /**
     * 记录一条告警历史（默认 15 分钟窗）。
     */
    public void record(String event,
                       String serviceName,
                       String metric,
                       Double value,
                       Double threshold,
                       String atIso,
                       long atEpochMs,
                       Long durationMinutes,
                       boolean delivered,
                       List<Map<String, Object>> matchedConditions) {
        record(event, serviceName, metric, value, threshold, atIso, atEpochMs,
                durationMinutes, delivered, matchedConditions, null);
    }

    /**
     * 记录一条告警历史。
     *
     * @param event             {@link #EVENT_FIRE} / {@link #EVENT_RECOVER} / {@link #EVENT_ESCALATE} / {@link #EVENT_COOLDOWN_END}
     * @param serviceName       服务名
     * @param metric            指标
     * @param value             当前值
     * @param threshold         阈值
     * @param atIso             ISO 时间
     * @param atEpochMs         epoch 毫秒
     * @param durationMinutes   持续分钟（恢复 / 升级）；无则 null
     * @param delivered         是否成功推送到渠道
     * @param matchedConditions 命中条件（可空）
     * @param windowMinutes     告警统计窗；null 时按 15
     */
    public void record(String event,
                       String serviceName,
                       String metric,
                       Double value,
                       Double threshold,
                       String atIso,
                       long atEpochMs,
                       Long durationMinutes,
                       boolean delivered,
                       List<Map<String, Object>> matchedConditions,
                       Integer windowMinutes) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", UUID.randomUUID().toString());
        row.put("event", event == null ? "" : event);
        row.put("serviceName", serviceName == null ? "" : serviceName);
        row.put("metric", metric == null ? "" : metric);
        if (value != null) {
            row.put("value", value);
        }
        if (threshold != null) {
            row.put("threshold", threshold);
        }
        row.put("at", atIso);
        row.put("atEpochMs", atEpochMs);
        if (durationMinutes != null) {
            row.put("durationMinutes", durationMinutes);
        }
        row.put("delivered", delivered);
        if (matchedConditions != null && !matchedConditions.isEmpty()) {
            row.put("matchedConditions", matchedConditions);
        }
        int window = windowMinutes == null || windowMinutes <= 0 ? 15 : windowMinutes;
        applyLinks(row, serviceName, metric, window);
        synchronized (events) {
            if (EVENT_FIRE.equals(row.get("event"))) {
                Map<String, Object> open = findOpenFire(
                        String.valueOf(row.get("serviceName")),
                        String.valueOf(row.get("metric")));
                if (open != null) {
                    foldFire(open, row);
                    events.remove(open);
                    events.addFirst(open);
                    return;
                }
                row.put("fireCount", 1);
                row.put("firstAt", row.get("at"));
                row.put("firstAtEpochMs", row.get("atEpochMs"));
            }
            events.addFirst(row);
            while (events.size() > MAX_EVENTS) {
                events.removeLast();
            }
        }
    }

    /**
     * 把这一次触发并进尚未恢复的那一行：次数加一，时间和值改成最近一次，深链和编号保留。
     */
    private static void foldFire(Map<String, Object> open, Map<String, Object> incoming) {
        open.put("fireCount", toCount(open.get("fireCount")) + 1);
        copyIfPresent(incoming, open, "value");
        copyIfPresent(incoming, open, "threshold");
        copyIfPresent(incoming, open, "matchedConditions");
        open.put("at", incoming.get("at"));
        open.put("atEpochMs", incoming.get("atEpochMs"));
        open.put("delivered", incoming.get("delivered"));
        open.put("windowMinutes", incoming.get("windowMinutes"));
        open.put("hours", incoming.get("hours"));
        open.put("tracesPath", incoming.get("tracesPath"));
        open.put("servicePath", incoming.get("servicePath"));
    }

    /**
     * 从新到旧找到尚未被恢复关掉的同一次触发。
     */
    private Map<String, Object> findOpenFire(String serviceName, String metric) {
        for (Map<String, Object> row : events) {
            if (!sameAlert(serviceName, metric, row)) {
                continue;
            }
            String event = String.valueOf(row.getOrDefault("event", ""));
            if (EVENT_RECOVER.equals(event)) {
                return null;
            }
            if (EVENT_FIRE.equals(event)) {
                return row;
            }
        }
        return null;
    }

    private static boolean sameAlert(String serviceName, String metric, Map<String, Object> row) {
        if (!serviceName.equals(String.valueOf(row.getOrDefault("serviceName", "")))) {
            return false;
        }
        String rowMetric = String.valueOf(row.getOrDefault("metric", ""));
        return metric.equals(rowMetric) || metric.isEmpty() || rowMetric.isEmpty();
    }

    private static void applyLinks(Map<String, Object> row, String serviceName, String metric, int window) {
        Map<String, Object> links = AlertConsoleLinks.build("", serviceName, metric, window);
        row.put("windowMinutes", window);
        row.put("hours", links.get("hours"));
        row.put("tracesPath", links.get("tracesPath"));
        row.put("servicePath", links.get("servicePath"));
    }

    private static void copyIfPresent(Map<String, Object> from, Map<String, Object> to, String key) {
        if (from.containsKey(key)) {
            to.put(key, from.get(key));
        }
    }

    private static int toCount(Object raw) {
        if (raw instanceof Number number) {
            return Math.max(1, number.intValue());
        }
        return 1;
    }

    /**
     * 最近历史（新在前）。
     *
     * @param limit 条数
     * @return 副本列表
     */
    public List<Map<String, Object>> recent(int limit) {
        return query(null, null, 0L, 0L, limit);
    }

    /**
     * 按服务 / 事件类型 / 时间窗筛选历史（新在前）。
     * <p>时间按事件 {@code atEpochMs}；{@code fromInclusiveMs}/{@code toExclusiveMs} 为 0 表示该侧不限。</p>
     *
     * @param serviceName      服务名；空则不过滤
     * @param event            fire / recover / escalate / cooldown_end；空则不过滤
     * @param fromInclusiveMs  起始（含）；0 不限
     * @param toExclusiveMs    结束（不含）；0 不限
     * @param limit            条数上限
     * @return 副本列表
     */
    public List<Map<String, Object>> query(String serviceName,
                                           String event,
                                           long fromInclusiveMs,
                                           long toExclusiveMs,
                                           int limit) {
        int max = Math.max(1, Math.min(limit, MAX_EVENTS));
        String svc = serviceName == null ? "" : serviceName.trim();
        String ev = event == null ? "" : event.trim().toLowerCase();
        long from = Math.max(0L, fromInclusiveMs);
        long to = Math.max(0L, toExclusiveMs);
        synchronized (events) {
            List<Map<String, Object>> out = new ArrayList<>(Math.min(max, events.size()));
            for (Map<String, Object> row : events) {
                if (!svc.isEmpty() && !svc.equals(String.valueOf(row.getOrDefault("serviceName", "")))) {
                    continue;
                }
                if (!ev.isEmpty() && !ev.equals(String.valueOf(row.getOrDefault("event", "")).toLowerCase())) {
                    continue;
                }
                long at = toEpochMs(row.get("atEpochMs"));
                if (from > 0L && at < from) {
                    continue;
                }
                if (to > 0L && at >= to) {
                    continue;
                }
                out.add(new LinkedHashMap<>(row));
                if (out.size() >= max) {
                    break;
                }
            }
            return out;
        }
    }

    private static long toEpochMs(Object raw) {
        if (raw instanceof Number number) {
            return number.longValue();
        }
        if (raw == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    /**
     * @return 当前缓冲条数（测试用）
     */
    int size() {
        synchronized (events) {
            return events.size();
        }
    }
}
