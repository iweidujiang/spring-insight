package io.github.iweidujiang.springinsight.storage.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.storage.impl.InMemorySpanStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 排障包导入后能按原编号打开，超限时不写入。
 *
 * @author 苏渡苇
 * @since 2026-12-11
 */
class TroubleshootPackImportServiceTest {

    private InMemorySpanStore store;
    private TraceSpanPersistenceService persistence;
    private TroubleshootPackExportService exportService;
    private TroubleshootPackImportService importService;

    @BeforeEach
    void setUp() {
        InsightServerStorageProperties props = new InsightServerStorageProperties();
        props.setMaxSpans(5000);
        store = new InMemorySpanStore(props, "memory");
        persistence = new TraceSpanPersistenceService(store);
        TraceContextExportService context = new TraceContextExportService(store);
        MockEnvironment env = new MockEnvironment();
        exportService = new TroubleshootPackExportService(context, persistence, env, null);
        importService = new TroubleshootPackImportService(persistence, new ObjectMapper());
    }

    @Test
    void roundTripOpensTraceOnEmptyStore() {
        long now = System.currentTimeMillis();
        TraceSpan root = span("tid-in", "s1", null, "order", "GET /order", true, now - 500, 40);
        TraceSpan child = span("tid-in", "s2", "s1", "order", "SELECT", true, now - 400, 15);
        child.setComponent("JDBC");
        child.getTags().put("db.sql", "select 1");
        store.saveAll(List.of(root, child));
        Map<String, Object> pack = exportService.buildPack("tid-in", 1);
        store.clearAll();

        Map<String, Object> imported = importService.importPack(pack);
        assertEquals("tid-in", imported.get("traceId"));
        assertEquals(2, imported.get("spanCount"));
        assertFalse((Boolean) imported.get("alreadyPresent"));

        List<TraceSpan> opened = persistence.getTraceById("tid-in");
        assertEquals(2, opened.size());
        TraceSpan restoredChild = opened.stream().filter(s -> "s2".equals(s.getSpanId())).findFirst().orElseThrow();
        assertEquals("s1", restoredChild.getParentSpanId());
        assertEquals("SELECT", restoredChild.getOperationName());
        assertEquals("select ?", restoredChild.getTags().get("db.sql"));
    }

    @Test
    void existingTraceIsNotWrittenTwice() {
        store.saveAll(List.of(span("tid-in", "s1", null, "order", "GET /order", true, 10L, 5)));
        Map<String, Object> pack = exportService.buildPack("tid-in", 1);
        Map<String, Object> imported = importService.importPack(pack);
        assertTrue((Boolean) imported.get("alreadyPresent"));
        assertEquals(1, persistence.getTraceById("tid-in").size());
    }

    @Test
    void tooManySpansAreRejected() {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("traceId", "tid-big");
        List<Map<String, Object>> spans = new ArrayList<>();
        for (int i = 0; i < TroubleshootPackImportService.MAX_SPANS + 1; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("spanId", "s" + i);
            row.put("service", "order");
            row.put("name", "op");
            row.put("durationMs", 1);
            spans.add(row);
        }
        trace.put("spans", spans);
        Map<String, Object> pack = new LinkedHashMap<>();
        pack.put("schemaVersion", "1");
        pack.put("kind", "troubleshoot-pack");
        pack.put("trace", trace);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> importService.importPack(pack));
        assertTrue(error.getMessage().contains("2000"));
        assertTrue(persistence.getTraceById("tid-big").isEmpty());
    }

    @Test
    void oversizedBodyIsRejected() {
        byte[] raw = new byte[TroubleshootPackImportService.MAX_BYTES + 1];
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> importService.importPack(new ByteArrayInputStream(raw)));
        assertTrue(error.getMessage().contains("1 MB"));
    }

    @Test
    void plainTextIsRejected() {
        byte[] raw = "hello".getBytes(StandardCharsets.UTF_8);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> importService.importPack(new ByteArrayInputStream(raw)));
        assertTrue(error.getMessage().contains("不是排障包"));
    }

    private static TraceSpan span(String traceId, String spanId, String parent, String service,
                                  String op, boolean success, long start, long dur) {
        TraceSpan s = new TraceSpan(traceId, parent);
        s.setSpanId(spanId);
        s.setServiceName(service);
        s.setOperationName(op);
        s.setSpanKind("SERVER");
        s.setStartTime(start);
        s.setEndTime(start + dur);
        s.setDurationMs(dur);
        s.setSuccess(success);
        s.setStatusCode(success ? "OK" : "ERROR");
        s.setSampled(true);
        return s;
    }
}
