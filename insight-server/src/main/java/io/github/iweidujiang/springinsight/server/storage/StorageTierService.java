package io.github.iweidujiang.springinsight.server.storage;

import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettings;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettingsService;
import io.github.iweidujiang.springinsight.storage.spi.SpanStore;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把小型 / 中型档位写到运行配置，并立刻按新上限与保留时间裁剪。
 *
 * @author 苏渡苇
 * @since 2026-12-04
 */
@Slf4j
@Service
@DependsOn("insightRuntimeSettingsService")
public class StorageTierService {

    private final InsightServerStorageProperties storageProperties;
    private final InsightRuntimeSettingsService settingsService;
    private final SpanStore spanStore;

    /**
     * @param storageProperties 启动配置（套用后就地改写，供存储实现读取）
     * @param settingsService   持久化档位，重启后仍生效
     * @param spanStore         立刻裁剪
     */
    public StorageTierService(InsightServerStorageProperties storageProperties,
                              InsightRuntimeSettingsService settingsService,
                              SpanStore spanStore) {
        this.storageProperties = storageProperties;
        this.settingsService = settingsService;
        this.spanStore = spanStore;
    }

    /**
     * 若上次已经套用过档位，启动时盖过环境变量里的条数与保留时间。
     */
    @PostConstruct
    void reapplySaved() {
        InsightRuntimeSettings.StorageTier saved = settingsService.snapshot().getStorageTier();
        if (saved == null || saved.getTier() == null || saved.getTier().isBlank()) {
            return;
        }
        StorageTiers.Spec spec = StorageTiers.find(saved.getTier());
        if (spec == null) {
            return;
        }
        writeProperties(spec);
        log.info("[存储] 已恢复档位 {}：maxSpans={}，保留 {} 小时",
                spec.id(), spec.maxSpans(), spec.maxAgeHours());
    }

    /**
     * 套用档位并立刻裁剪超出部分。
     *
     * @param tierId small 或 medium
     * @return 摘要；无法识别时抛出 {@link IllegalArgumentException}
     */
    public Map<String, Object> apply(String tierId) {
        StorageTiers.Spec spec = StorageTiers.find(tierId);
        if (spec == null) {
            throw new IllegalArgumentException("只支持 small 或 medium");
        }
        writeProperties(spec);
        InsightRuntimeSettings settings = settingsService.snapshot();
        InsightRuntimeSettings.StorageTier saved = new InsightRuntimeSettings.StorageTier();
        saved.setTier(spec.id());
        saved.setMaxSpans(spec.maxSpans());
        saved.setSnapshotQueryMaxSpans(spec.snapshotQueryMaxSpans());
        saved.setMaxAgeHours(spec.maxAgeHours());
        settings.setStorageTier(saved);
        settingsService.replaceSettings(settings);

        int trimmedByCount = spanStore.enforceMaxCount();
        long cutoff = Instant.now().minus(spec.maxAgeHours(), ChronoUnit.HOURS).toEpochMilli();
        int trimmedByAge = spanStore.purgeOlderThan(cutoff);
        log.info("[存储] 已套用档位 {}，按条数删除 {}，按时间删除 {}，剩余 {}",
                spec.id(), trimmedByCount, trimmedByAge, spanStore.size());

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tier", spec.id());
        body.put("title", spec.title());
        body.put("maxSpans", spec.maxSpans());
        body.put("maxAgeHours", spec.maxAgeHours());
        body.put("trimmedByCount", trimmedByCount);
        body.put("trimmedByAge", trimmedByAge);
        body.put("remaining", spanStore.size());
        return body;
    }

    /**
     * @return 当前已保存的档位 id；未套用过则为空串
     */
    public String currentTierId() {
        InsightRuntimeSettings.StorageTier saved = settingsService.snapshot().getStorageTier();
        if (saved == null || saved.getTier() == null) {
            return "";
        }
        return saved.getTier().trim().toLowerCase();
    }

    private void writeProperties(StorageTiers.Spec spec) {
        storageProperties.setMaxSpans(spec.maxSpans());
        storageProperties.setSnapshotQueryMaxSpans(spec.snapshotQueryMaxSpans());
        if (storageProperties.getRetention() == null) {
            storageProperties.setRetention(new InsightServerStorageProperties.Retention());
        }
        storageProperties.getRetention().setMaxAgeHours(spec.maxAgeHours());
    }
}
