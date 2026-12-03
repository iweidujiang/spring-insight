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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 链路列表可见列读写（写入 runtime-settings.json）。
 *
 * @author 苏渡苇
 * @since 2026-12-03
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/ui/traces")
@RequiredArgsConstructor
@Tag(name = "TraceListColumns", description = "链路列表列显隐")
public class TraceListColumnsController {

    private final InsightRuntimeSettingsService settingsService;

    /**
     * @return 当前可见列；未保存过时为默认全集
     */
    @GetMapping("/columns")
    @Operation(summary = "获取链路列表可见列")
    public Map<String, Object> getColumns() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("columns", settingsService.getTraceListColumns());
        body.put("defaults", InsightRuntimeSettingsService.DEFAULT_TRACE_LIST_COLUMNS);
        return body;
    }

    /**
     * 保存可见列到 runtime-settings.json。
     *
     * @param body 含 {@code columns} 数组
     * @return 保存后的列
     */
    @PutMapping("/columns")
    @Operation(summary = "保存链路列表可见列")
    public ResponseEntity<?> putColumns(@RequestBody Map<String, Object> body) {
        try {
            List<String> columns = readColumns(body);
            List<String> saved = settingsService.updateTraceListColumns(columns);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("columns", saved);
            out.put("defaults", InsightRuntimeSettingsService.DEFAULT_TRACE_LIST_COLUMNS);
            return ResponseEntity.ok(out);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (Exception e) {
            log.warn("[链路列表列] 保存失败: {}", e.getMessage());
            return ResponseEntity.internalServerError().body(Map.of("message", "保存失败"));
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> readColumns(Map<String, Object> body) {
        if (body == null || !body.containsKey("columns")) {
            throw new IllegalArgumentException("columns 不能为空");
        }
        Object raw = body.get("columns");
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("columns 须为数组");
        }
        return (List<String>) (List<?>) list;
    }
}
