package io.github.iweidujiang.springinsight.server.storage;

import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.storage.service.ServiceMinuteRollup;
import io.github.iweidujiang.springinsight.storage.service.TraceSpanPersistenceService;
import io.github.iweidujiang.springinsight.storage.service.TroubleshootPackImportService;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletRequest;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 控制台存储摘要与清除历史 Span。
 *
 * @since 2026-09-20
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
@RestController
@RequestMapping("/api/v1/ui/storage")
@RequiredArgsConstructor
@Tag(name = "Storage", description = "容量摘要与清理")
public class InsightStorageController {

    private final TraceSpanPersistenceService persistenceService;
    private final InsightServerStorageProperties storageProperties;
    private final StorageTierService storageTierService;
    private final ServiceMinuteRollup minuteRollup;
    private final TroubleshootPackImportService troubleshootPackImportService;

    /**
     * @return 容量与保留策略摘要
     */
    @GetMapping("/summary")
    public Map<String, Object> summary() {
        int stored = persistenceService.getStoredSpanCount();
        int max = storageProperties.getMaxSpans();
        int maxAgeHours = storageProperties.getRetention() != null
                ? storageProperties.getRetention().getMaxAgeHours()
                : 0;
        String mode = persistenceService.getStorageMode();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", mode);
        body.put("stored", stored);
        body.put("max", max);
        body.put("evicted", persistenceService.getEvictedSpanCount());
        body.put("maxAgeHours", maxAgeHours);
        body.put("retentionEnabled", maxAgeHours > 0);
        body.put("usageRatio", max > 0 ? Math.min(1.0, (double) stored / max) : 0.0);
        if ("file".equalsIgnoreCase(mode)) {
            body.put("filePath", storageProperties.getFilePath());
        } else if ("sqlite".equalsIgnoreCase(mode)) {
            body.put("sqlitePath", storageProperties.getSqlite() != null
                    ? storageProperties.getSqlite().getPath()
                    : null);
        }
        body.put("tier", storageTierService.currentTierId());
        body.put("minuteRollupEnabled", minuteRollup.isEnabled());
        body.put("minuteRollupRetainHours", minuteRollup.retainHours());
        body.put("minuteRollupPolicy", minuteRollup.policyText());
        body.put("troubleshootPackLimit", TroubleshootPackImportService.limitText());
        List<Map<String, Object>> presets = new ArrayList<>();
        for (StorageTiers.Spec spec : StorageTiers.all()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", spec.id());
            row.put("title", spec.title());
            row.put("detail", spec.detail());
            row.put("maxSpans", spec.maxSpans());
            row.put("maxAgeHours", spec.maxAgeHours());
            presets.add(row);
        }
        body.put("presets", presets);
        return body;
    }

    /**
     * 套用小型或中型档位，并立刻裁剪超出部分。
     *
     * @param request tier=small|medium
     * @return 裁剪结果；无法识别时 400
     */
    /**
     * 打开或关闭分钟汇总。关闭后仪表盘回到明细；已经记下的分钟还在，直到保留时间到期或清空全部。
     *
     * @param request enabled
     * @return 当前开关和说明
     */
    @PostMapping("/minute-rollup")
    public Map<String, Object> updateMinuteRollup(@RequestBody MinuteRollupRequest request) {
        boolean enabled = request != null && Boolean.TRUE.equals(request.enabled());
        minuteRollup.updateEnabled(enabled);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("minuteRollupEnabled", minuteRollup.isEnabled());
        body.put("minuteRollupRetainHours", minuteRollup.retainHours());
        body.put("minuteRollupPolicy", minuteRollup.policyText());
        return body;
    }

    /**
     * 导入排障包。超过体积或条数时不写入，并返回说明。
     *
     * @param request 原始 JSON
     * @return 链路编号和页面说明；格式不对时 400
     */
    @PostMapping("/troubleshoot-pack")
    public ResponseEntity<Map<String, Object>> importTroubleshootPack(HttpServletRequest request) {
        try {
            return ResponseEntity.ok(troubleshootPackImportService.importPack(request.getInputStream()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.badRequest().body(Map.of("message", "这不是排障包文件，没有导入"));
        }
    }

    @PostMapping("/tier")
    public ResponseEntity<?> applyTier(@RequestBody TierRequest request) {
        if (request == null || !StringUtils.hasText(request.tier())) {
            return ResponseEntity.badRequest().body(Map.of("message", "tier 必填：small | medium"));
        }
        try {
            return ResponseEntity.ok(storageTierService.apply(request.tier()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    /**
     * 清除历史：all / older_than / service。
     *
     * @param request 请求体
     * @return 删除结果；参数非法时 400
     */
    @PostMapping("/clear")
    public ResponseEntity<?> clear(@RequestBody ClearRequest request) {
        if (request == null || !StringUtils.hasText(request.scope())) {
            return ResponseEntity.badRequest().body(Map.of("message", "scope 必填：all | older_than | service"));
        }
        String scope = request.scope().trim().toLowerCase(Locale.ROOT);
        int deleted;
        try {
            deleted = switch (scope) {
                case "all" -> persistenceService.clearAllSpans();
                case "older_than" -> purgeOlder(request);
                case "service" -> purgeService(request);
                default -> throw new IllegalArgumentException("不支持的 scope: " + request.scope());
            };
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deleted", deleted);
        body.put("remaining", persistenceService.getStoredSpanCount());
        body.put("mode", persistenceService.getStorageMode());
        body.put("scope", scope);
        return ResponseEntity.ok(body);
    }

    private int purgeOlder(ClearRequest request) {
        long cutoff;
        if (request.cutoffEpochMs() != null && request.cutoffEpochMs() > 0) {
            cutoff = request.cutoffEpochMs();
        } else if (request.olderThanHours() != null && request.olderThanHours() > 0) {
            cutoff = Instant.now().minus(request.olderThanHours(), ChronoUnit.HOURS).toEpochMilli();
        } else {
            throw new IllegalArgumentException("older_than 需提供 olderThanHours>0 或 cutoffEpochMs>0");
        }
        return persistenceService.purgeSpansOlderThan(cutoff);
    }

    private int purgeService(ClearRequest request) {
        if (!StringUtils.hasText(request.serviceName())) {
            throw new IllegalArgumentException("service 范围需提供 serviceName");
        }
        return persistenceService.purgeSpansByService(request.serviceName().trim());
    }

    /**
     * 档位套用请求。
     *
     * @param tier small 或 medium
     */
    public record TierRequest(String tier) {
    }

    /**
     * 分钟汇总开关。
     *
     * @param enabled 是否打开
     */
    public record MinuteRollupRequest(Boolean enabled) {
    }

    /**
     * 清除请求体。
     *
     * @param scope          all | older_than | service
     * @param olderThanHours 早于 N 小时（与 cutoffEpochMs 二选一）
     * @param cutoffEpochMs  绝对截止毫秒
     * @param serviceName    服务名
     */
    public record ClearRequest(
            String scope,
            Integer olderThanHours,
            Long cutoffEpochMs,
            String serviceName
    ) {
    }
}
