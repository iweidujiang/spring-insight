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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 链路列表列显隐：默认值、保存持久化、必选列兜底。
 *
 * @author 苏渡苇
 * @since 2026-12-03
 */
class TraceListColumnsPersistenceTest {

    @TempDir
    Path tempDir;

    private InsightRuntimeSettingsService settingsService;

    @BeforeEach
    void setUp() {
        settingsService = newService();
    }

    @Test
    void getReturnsDefaultsWhenUnset() {
        List<String> columns = settingsService.getTraceListColumns();
        assertEquals(InsightRuntimeSettingsService.DEFAULT_TRACE_LIST_COLUMNS, columns);
    }

    @Test
    void putThenGetReturnsSavedColumns() {
        List<String> saved = settingsService.updateTraceListColumns(
                List.of("operation", "duration", "service"));
        assertTrue(saved.contains("check"));
        assertTrue(saved.contains("operation"));
        assertTrue(saved.contains("duration"));
        assertTrue(saved.contains("service"));
        assertTrue(saved.contains("act"));
        assertFalse(saved.contains("status"));
        assertFalse(saved.contains("time"));

        assertEquals(saved, settingsService.getTraceListColumns());
    }

    @Test
    void columnsSurviveServiceRestart() {
        settingsService.updateTraceListColumns(List.of("duration", "status"));
        InsightRuntimeSettingsService restarted = newService();
        List<String> loaded = restarted.getTraceListColumns();
        assertTrue(loaded.contains("duration"));
        assertTrue(loaded.contains("status"));
        assertFalse(loaded.contains("service"));
        assertTrue(loaded.contains("check"));
        assertTrue(loaded.contains("act"));
    }

    @Test
    void unknownKeysAreDropped() {
        List<String> saved = settingsService.updateTraceListColumns(
                List.of("duration", "nope", "status"));
        assertFalse(saved.contains("nope"));
        assertTrue(saved.contains("duration"));
        assertTrue(saved.contains("status"));
    }

    @Test
    void settingsPutDoesNotDropColumns() {
        settingsService.updateTraceListColumns(List.of("duration"));
        var patch = settingsService.snapshot();
        patch.getAi().setModel("gpt-test");
        settingsService.updateAndApply(patch);
        List<String> loaded = settingsService.getTraceListColumns();
        assertTrue(loaded.contains("duration"));
        assertFalse(loaded.contains("service"));
        assertEquals("gpt-test", settingsService.effectiveAi().getModel());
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
