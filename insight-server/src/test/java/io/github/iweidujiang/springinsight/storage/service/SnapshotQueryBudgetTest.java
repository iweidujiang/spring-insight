package io.github.iweidujiang.springinsight.storage.service;

import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.storage.impl.InMemorySpanStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 全量快照查询预算：超限时拓扑 / 错误拆解 / 时段汇总改走聚合下推。
 *
 * @author 苏渡苇
 * @since 2026-11-10
 */
class SnapshotQueryBudgetTest {

    private InsightServerStorageProperties props;
    private InMemorySpanStore store;
    private TraceSpanPersistenceService persistence;

    @BeforeEach
    void setUp() {
        props = new InsightServerStorageProperties();
        props.setMaxSpans(1000);
        props.setSnapshotQueryMaxSpans(5);
        store = new InMemorySpanStore(props, "memory");
        persistence = new TraceSpanPersistenceService(store, props);
    }

    /**
     * 持有量超过预算时依赖查询仍可用（边聚合下推）。
     */
    @Test
    void dependenciesUseAggregateWhenOverBudget() {
        seedSpans(6);
        assertTrue(persistence.isOverSnapshotBudget());
        List<Map<String, Object>> deps = persistence.getServiceDependencies(24);
        assertFalse(deps.isEmpty());
        assertEquals("svc-a", deps.get(0).get("source_service"));
        assertEquals("svc-b", deps.get(0).get("target_service"));
        assertTrue(((Number) deps.get(0).get("call_count")).longValue() >= 1L);
    }

    /**
     * 超预算时延迟摘要仍可用（聚合路径）。
     */
    @Test
    void latencyUsesAggregateWhenOverBudget() {
        seedSpans(6);
        List<Map<String, Object>> rows = persistence.getServiceLatencySummaries(24, 20);
        assertFalse(rows.isEmpty());
        assertEquals("svc-a", rows.get(0).get("service_name"));
        assertTrue(((Number) rows.get(0).get("span_count")).longValue() >= 1L);
    }

    /**
     * 超预算时错误拆解仍可用（仅扫错误 Span）。
     */
    @Test
    void errorBreakdownWorksWhenOverBudget() {
        seedSpans(6);
        TraceSpan err = new TraceSpan();
        err.setTraceId("t-err");
        err.setSpanId("s-err");
        err.setServiceName("svc-a");
        err.setStartTime(System.currentTimeMillis());
        err.setDurationMs(5L);
        err.setSuccess(false);
        err.setStatusCode("ERROR");
        err.setErrorCode("500");
        store.saveAll(List.of(err));

        Map<String, Object> body = persistence.findErrorBreakdown(24);
        assertTrue(((Number) body.get("total_error_spans")).longValue() >= 1L);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byService = (List<Map<String, Object>>) body.get("by_service");
        assertFalse(byService.isEmpty());
    }

    /**
     * 超预算时时段汇总走聚合，样例 Trace 可为空。
     */
    @Test
    void summarizeWindowAggregatedWhenOverBudget() {
        seedSpans(6);
        long now = System.currentTimeMillis();
        Map<String, Object> body = persistence.summarizeWindow(now - 3_600_000L, now + 1_000L, 10);
        assertTrue(((Number) body.get("spanCount")).longValue() >= 6L);
        assertEquals(Boolean.TRUE, body.get("aggregated"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hotEdges = (List<Map<String, Object>>) body.get("hotEdges");
        assertFalse(hotEdges.isEmpty());
    }

    /**
     * 预算为 0 时不限制。
     */
    @Test
    void zeroBudgetDisablesGuard() {
        props.setSnapshotQueryMaxSpans(0);
        seedSpans(6);
        assertFalse(persistence.isOverSnapshotBudget());
        persistence.getServiceDependencies(24);
    }

    private void seedSpans(int n) {
        List<TraceSpan> batch = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < n; i++) {
            TraceSpan s = new TraceSpan();
            s.setTraceId("t-" + i);
            s.setSpanId("s-" + i);
            s.setServiceName("svc-a");
            s.setRemoteService("svc-b");
            s.setSpanKind("CLIENT");
            s.setStartTime(now - i * 1000L);
            s.setDurationMs(10L + i);
            s.setSuccess(true);
            batch.add(s);
        }
        store.saveAll(batch);
    }
}
