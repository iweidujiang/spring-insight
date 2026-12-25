package io.github.iweidujiang.springinsight.server.settings;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.iweidujiang.springinsight.server.config.InsightServerAiProperties;
import io.github.iweidujiang.springinsight.server.config.InsightServerAlertProperties;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 链路列表已存筛选：保存、恢复、删除、重启后仍在。
 *
 * @author 苏渡苇
 * @since 2026-12-25
 */
class TraceSavedFiltersPersistenceTest {

    @TempDir
    Path tempDir;

    private InsightRuntimeSettingsService settingsService;

    @BeforeEach
    void setUp() {
        settingsService = newService();
    }

    @Test
    void getReturnsEmptyWhenUnset() {
        assertTrue(settingsService.getTraceSavedFilters().isEmpty());
        assertEquals("", settingsService.getLastTraceSavedFilterId());
    }

    @Test
    void putThenGetReturnsSavedErrorAndSlowFilter() {
        TraceSavedFilter filter = errorAndSlow("仅异常且慢");
        List<TraceSavedFilter> saved = settingsService.updateTraceSavedFilters(List.of(filter), filter.getId());
        assertEquals(1, saved.size());
        assertEquals("仅异常且慢", saved.get(0).getName());
        assertEquals("error", saved.get(0).getStatus());
        assertEquals(500, saved.get(0).getMinDurationMs());
        assertEquals(saved.get(0).getId(), settingsService.getLastTraceSavedFilterId());
        assertEquals(saved.get(0).getId(), settingsService.getTraceSavedFilters().get(0).getId());
    }

    @Test
    void filtersSurviveServiceRestart() {
        TraceSavedFilter filter = errorAndSlow("排障");
        settingsService.updateTraceSavedFilters(List.of(filter), filter.getId());
        InsightRuntimeSettingsService restarted = newService();
        List<TraceSavedFilter> loaded = restarted.getTraceSavedFilters();
        assertEquals(1, loaded.size());
        assertEquals("error", loaded.get(0).getStatus());
        assertEquals(500, loaded.get(0).getMinDurationMs());
        assertEquals(loaded.get(0).getId(), restarted.getLastTraceSavedFilterId());
    }

    @Test
    void deleteClearsLastAppliedId() {
        TraceSavedFilter filter = errorAndSlow("临时");
        settingsService.updateTraceSavedFilters(List.of(filter), filter.getId());
        settingsService.updateTraceSavedFilters(List.of(), "");
        assertTrue(settingsService.getTraceSavedFilters().isEmpty());
        assertEquals("", settingsService.getLastTraceSavedFilterId());
    }

    @Test
    void settingsPutDoesNotDropSavedFilters() {
        TraceSavedFilter filter = errorAndSlow("保留");
        settingsService.updateTraceSavedFilters(List.of(filter), filter.getId());
        var patch = settingsService.snapshot();
        patch.getAi().setModel("gpt-test");
        settingsService.updateAndApply(patch);
        assertEquals(1, settingsService.getTraceSavedFilters().size());
        assertEquals("gpt-test", settingsService.effectiveAi().getModel());
    }

    private static TraceSavedFilter errorAndSlow(String name) {
        TraceSavedFilter filter = new TraceSavedFilter();
        filter.setId("slow-error");
        filter.setName(name);
        filter.setStatus("error");
        filter.setMinDurationMs(500);
        return filter;
    }

    private InsightRuntimeSettingsService newService() {
        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        storage.setMode("file");
        storage.setFilePath(tempDir.resolve("spans.json").toString());
        InsightRuntimeSettingsStore store = new InsightRuntimeSettingsStore(storage, new ObjectMapper());
        InsightRuntimeSettingsService service = new InsightRuntimeSettingsService(
                store, new InsightServerAlertProperties(), new InsightServerAiProperties());
        service.init();
        return service;
    }
}
