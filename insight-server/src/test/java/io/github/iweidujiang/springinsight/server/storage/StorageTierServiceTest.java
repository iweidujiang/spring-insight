package io.github.iweidujiang.springinsight.server.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerAiProperties;
import io.github.iweidujiang.springinsight.server.config.InsightServerAlertProperties;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettingsService;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettingsStore;
import io.github.iweidujiang.springinsight.storage.impl.InMemorySpanStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 存储档位套用后改上限、按时间裁剪，并在重启后仍生效。
 *
 * @author 苏渡苇
 * @since 2026-12-04
 */
class StorageTierServiceTest {

    @TempDir
    Path tempDir;

    private InsightServerStorageProperties storage;
    private InsightRuntimeSettingsStore store;
    private InsightRuntimeSettingsService settings;
    private InMemorySpanStore spans;
    private StorageTierService tiers;

    /**
     * 启动上限故意很小，模拟环境变量尚未被档位覆盖。
     */
    @BeforeEach
    void setUp() {
        storage = new InsightServerStorageProperties();
        storage.setMode("file");
        storage.setFilePath(tempDir.resolve("spans.json").toString());
        storage.setMaxSpans(200);
        storage.getRetention().setMaxAgeHours(0);
        store = new InsightRuntimeSettingsStore(storage, new ObjectMapper());
        settings = new InsightRuntimeSettingsService(
                store, new InsightServerAlertProperties(), new InsightServerAiProperties());
        ReflectionTestUtils.invokeMethod(settings, "init");
        spans = new InMemorySpanStore(storage, "memory");
        tiers = new StorageTierService(storage, settings, spans);
    }

    /**
     * 小型档会改条数与保留时间，并删掉超出 24 小时的旧数据。
     */
    @Test
    void applySmallTrimsByAgeAndPersists() {
        long old = Instant.now().minus(48, ChronoUnit.HOURS).toEpochMilli();
        long fresh = Instant.now().toEpochMilli();
        spans.saveAll(List.of(span("old", old), span("fresh", fresh)));

        Map<String, Object> body = tiers.apply(StorageTiers.SMALL);
        assertEquals(StorageTiers.SMALL, body.get("tier"));
        assertEquals(1, body.get("trimmedByAge"));
        assertEquals(1, spans.size());
        assertEquals(5_000, storage.getMaxSpans());
        assertEquals(2_000, storage.getSnapshotQueryMaxSpans());
        assertEquals(24, storage.getRetention().getMaxAgeHours());
        assertEquals(StorageTiers.SMALL, settings.snapshot().getStorageTier().getTier());

        InsightServerStorageProperties restarted = new InsightServerStorageProperties();
        restarted.setMaxSpans(200);
        restarted.getRetention().setMaxAgeHours(0);
        InsightRuntimeSettingsService reloaded = new InsightRuntimeSettingsService(
                store, new InsightServerAlertProperties(), new InsightServerAiProperties());
        ReflectionTestUtils.invokeMethod(reloaded, "init");
        StorageTierService again = new StorageTierService(restarted, reloaded, spans);
        again.reapplySaved();
        assertEquals(5_000, restarted.getMaxSpans());
        assertEquals(24, restarted.getRetention().getMaxAgeHours());
    }

    /**
     * 条数降到上限以下时立刻丢掉最旧的。
     */
    @Test
    void enforceMaxCountDropsOldest() {
        storage.setMaxSpans(2);
        long now = System.currentTimeMillis();
        spans.saveAll(List.of(span("a", now), span("b", now + 1), span("c", now + 2)));
        assertEquals(2, spans.size());
        storage.setMaxSpans(1);
        assertEquals(1, spans.enforceMaxCount());
        assertEquals(1, spans.size());
        assertEquals("c", spans.findByTraceId("t-c").get(0).getServiceName());
    }

    /**
     * 无法识别的档位不改配置。
     */
    @Test
    void unknownTierRejected() {
        assertThrows(IllegalArgumentException.class, () -> tiers.apply("huge"));
        assertEquals(200, storage.getMaxSpans());
        assertTrue(settings.snapshot().getStorageTier() == null);
    }

    private static TraceSpan span(String name, long start) {
        TraceSpan s = new TraceSpan();
        s.setTraceId("t-" + name);
        s.setSpanId("s-" + name);
        s.setServiceName(name);
        s.setSuccess(true);
        s.setStatusCode("OK");
        s.setStartTime(start);
        s.setEndTime(start + 10);
        s.setDurationMs(10L);
        return s;
    }
}
