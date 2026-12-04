package io.github.iweidujiang.springinsight.server.alert;

import io.github.iweidujiang.springinsight.storage.QueryWindow;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 告警历史只读 API（触发 / 恢复 / 升级）。
 *
 * @author 苏渡苇
 * @since 2026-11-10
 */
@RestController
@RequestMapping("/api/v1/ui/alert/history")
@Tag(name = "AlertHistory", description = "告警历史")
public class AlertHistoryController {

    private static final Set<String> ALLOWED_EVENTS = Set.of(
            AlertHistoryStore.EVENT_FIRE,
            AlertHistoryStore.EVENT_RECOVER,
            AlertHistoryStore.EVENT_ESCALATE,
            AlertHistoryStore.EVENT_COOLDOWN_END);

    private final AlertHistoryStore historyStore;

    /**
     * @param historyStore 环形历史
     */
    public AlertHistoryController(AlertHistoryStore historyStore) {
        this.historyStore = historyStore;
    }

    /**
     * 告警事件列表（可按服务 / 事件类型 / 时间窗筛选）。
     *
     * @param limit   条数，默认 50
     * @param service 服务名；空为全部
     * @param event   fire / recover / escalate / cooldown_end；空为全部
     * @param hours   滚动近 N 小时；0 表示不设下界；与 from/to 互斥时 from/to 优先
     * @param from    绝对起点 epoch ms（含）
     * @param to      绝对终点 epoch ms（不含）
     * @return {@code schemaVersion} + {@code items}
     */
    @GetMapping
    @Operation(summary = "告警历史（可筛选）")
    public Map<String, Object> recent(
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestParam(value = "service", required = false) String service,
            @RequestParam(value = "event", required = false) String event,
            @RequestParam(value = "hours", required = false) Integer hours,
            @RequestParam(value = "from", required = false) Long from,
            @RequestParam(value = "to", required = false) Long to) {
        QueryWindow window = QueryWindow.resolve(hours == null ? 24 : hours, from, to);
        String eventFilter = normalizeEvent(event);
        List<Map<String, Object>> items = historyStore.query(
                service,
                eventFilter,
                window.fromInclusiveMs(),
                window.toExclusiveMs(),
                limit);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemaVersion", 1);
        body.put("items", items);
        return body;
    }

    private static String normalizeEvent(String event) {
        if (event == null || event.isBlank()) {
            return "";
        }
        String normalized = event.trim().toLowerCase(Locale.ROOT);
        return ALLOWED_EVENTS.contains(normalized) ? normalized : "";
    }
}
