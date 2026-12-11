package io.github.iweidujiang.springinsight.storage.service;

import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.storage.impl.InMemorySpanStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分钟汇总：关闭时忽略；明细没了或超过查询上限时，仪表盘仍能读到错误率和 p95。
 *
 * @author 苏渡苇
 * @since 2026-12-11
 */
class ServiceMinuteRollupTest {

    @Test
    void disabledIgnoresNullAndBlankService() {
        InsightServerStorageProperties props = props(100);
        ServiceMinuteRollup rollup = new ServiceMinuteRollup(new InMemorySpanStore(props, "memory"), props);
        rollup.record(null);
        TraceSpan nameless = span(" ", 10L, true);
        rollup.record(nameless);
        assertTrue(rollup.latencyRows(0L, 0L, null).isEmpty());
    }

    @Test
    void detailGoneStillReturnsRollup() {
        InsightServerStorageProperties props = props(100);
        props.getMinuteRollup().setEnabled(true);
        InMemorySpanStore store = new InMemorySpanStore(props, "memory");
        ServiceMinuteRollup rollup = new ServiceMinuteRollup(store, props);
        rollup.record(span("order", 1_000L, false));

        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, props);
        persistence.setMinuteRollup(rollup);
        List<Map<String, Object>> rows = persistence.getServiceLatencySummaries(24, 20);
        assertEquals(1, rows.size());
        assertEquals(Boolean.TRUE, rows.get(0).get("rollup"));
        assertEquals("order", rows.get(0).get("service_name"));
        assertEquals(1L, ((Number) rows.get(0).get("error_count")).longValue());
        assertEquals(100.0, ((Number) rows.get(0).get("error_rate")).doubleValue(), 0.01);

        List<Map<String, Object>> errors = persistence.findHighErrorServices(24);
        assertEquals(1, errors.size());
        assertEquals(Boolean.TRUE, errors.get(0).get("rollup"));
    }

    @Test
    void overBudgetUsesRollupUnderBudgetKeepsDetail() {
        InsightServerStorageProperties wide = props(100);
        wide.getMinuteRollup().setEnabled(true);
        InMemorySpanStore wideStore = new InMemorySpanStore(wide, "memory");
        ServiceMinuteRollup wideRollup = new ServiceMinuteRollup(wideStore, wide);
        TraceSpanPersistenceService widePersistence = new TraceSpanPersistenceService(wideStore, wide);
        widePersistence.setMinuteRollup(wideRollup);
        widePersistence.saveTraceSpans(List.of(span("order", 17L, true)));
        List<Map<String, Object>> exact = widePersistence.getServiceLatencySummaries(24, 20);
        assertFalse(Boolean.TRUE.equals(exact.get(0).get("rollup")));
        assertEquals(17L, ((Number) exact.get(0).get("p95_ms")).longValue());

        InsightServerStorageProperties tight = props(2);
        tight.getMinuteRollup().setEnabled(true);
        InMemorySpanStore tightStore = new InMemorySpanStore(tight, "memory");
        ServiceMinuteRollup tightRollup = new ServiceMinuteRollup(tightStore, tight);
        TraceSpanPersistenceService tightPersistence = new TraceSpanPersistenceService(tightStore, tight);
        tightPersistence.setMinuteRollup(tightRollup);
        tightPersistence.saveTraceSpans(List.of(
                span("order", 10L, true),
                span("order", 20L, true),
                span("order", 30L, false)));
        assertTrue(tightPersistence.isOverSnapshotBudget());
        List<Map<String, Object>> rolled = tightPersistence.getServiceLatencySummaries(24, 20);
        assertEquals(Boolean.TRUE, rolled.get(0).get("rollup"));
        assertEquals(3L, ((Number) rolled.get(0).get("span_count")).longValue());
        assertEquals(1L, ((Number) rolled.get(0).get("error_count")).longValue());
    }

    private static InsightServerStorageProperties props(int snapshotMax) {
        InsightServerStorageProperties props = new InsightServerStorageProperties();
        props.setMaxSpans(1000);
        props.setSnapshotQueryMaxSpans(snapshotMax);
        return props;
    }

    private static TraceSpan span(String service, long durationMs, boolean success) {
        TraceSpan span = new TraceSpan();
        span.setTraceId("t-" + service + "-" + durationMs);
        span.setSpanId("s-" + service + "-" + durationMs);
        span.setServiceName(service);
        span.setStartTime(System.currentTimeMillis());
        span.setDurationMs(durationMs);
        span.setSuccess(success);
        if (!success) {
            span.setStatusCode("ERROR");
        }
        return span;
    }
}
