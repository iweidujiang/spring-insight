package io.github.iweidujiang.springinsight.server.settings;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 链路列表已存筛选的读写（写入 runtime-settings.json）。
 *
 * @author 苏渡苇
 * @since 2026-12-25
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/ui/traces")
@RequiredArgsConstructor
@Tag(name = "TraceSavedFilters", description = "链路列表已存筛选")
public class TraceSavedFiltersController {

    private final InsightRuntimeSettingsService settingsService;

    /**
     * @return 已存筛选与上次套用的 ID
     */
    @GetMapping("/saved-filters")
    @Operation(summary = "获取链路列表已存筛选")
    public Map<String, Object> getSavedFilters() {
        return toBody(settingsService.getTraceSavedFilters(), settingsService.getLastTraceSavedFilterId());
    }

    /**
     * 整份替换已存筛选。
     *
     * @param body 含 {@code filters} 与可选 {@code lastAppliedId}
     * @return 保存后的列表
     */
    @PutMapping("/saved-filters")
    @Operation(summary = "保存链路列表已存筛选")
    public ResponseEntity<?> putSavedFilters(@RequestBody Map<String, Object> body) {
        try {
            List<TraceSavedFilter> filters = readFilters(body);
            String lastAppliedId = readLastAppliedId(body);
            List<TraceSavedFilter> saved = settingsService.updateTraceSavedFilters(filters, lastAppliedId);
            return ResponseEntity.ok(toBody(saved, settingsService.getLastTraceSavedFilterId()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (Exception e) {
            log.warn("[链路已存筛选] 保存失败: {}", e.getMessage());
            return ResponseEntity.internalServerError().body(Map.of("message", "保存失败"));
        }
    }

    private static Map<String, Object> toBody(List<TraceSavedFilter> filters, String lastAppliedId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("filters", filters);
        body.put("lastAppliedId", lastAppliedId == null ? "" : lastAppliedId);
        return body;
    }

    @SuppressWarnings("unchecked")
    private static List<TraceSavedFilter> readFilters(Map<String, Object> body) {
        if (body == null || !body.containsKey("filters")) {
            throw new IllegalArgumentException("filters 不能为空");
        }
        Object raw = body.get("filters");
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("filters 须为数组");
        }
        List<TraceSavedFilter> out = new ArrayList<>();
        for (Object item : list) {
            if (item == null) {
                continue;
            }
            if (item instanceof TraceSavedFilter filter) {
                out.add(filter);
                continue;
            }
            if (!(item instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException("filters 项须为对象");
            }
            Map<String, Object> typed = (Map<String, Object>) map;
            TraceSavedFilter filter = new TraceSavedFilter();
            filter.setId(text(typed.get("id")));
            filter.setName(text(typed.get("name")));
            filter.setService(text(typed.get("service")));
            filter.setStatus(text(typed.get("status")));
            filter.setMinDurationMs(intValue(typed.get("minDurationMs")));
            filter.setPathPrefix(text(typed.get("pathPrefix")));
            out.add(filter);
        }
        return out;
    }

    private static String readLastAppliedId(Map<String, Object> body) {
        if (body == null || !body.containsKey("lastAppliedId") || body.get("lastAppliedId") == null) {
            return "";
        }
        return String.valueOf(body.get("lastAppliedId")).trim();
    }

    private static String text(Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    private static int intValue(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        if (raw == null) {
            return 0;
        }
        try {
            return Integer.parseInt(String.valueOf(raw).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
