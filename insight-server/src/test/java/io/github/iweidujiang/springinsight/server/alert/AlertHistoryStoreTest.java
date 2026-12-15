package io.github.iweidujiang.springinsight.server.alert;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 告警历史环形缓冲。
 *
 * @author 苏渡苇
 * @since 2026-11-10
 */
class AlertHistoryStoreTest {

    /**
     * 新事件在前，超容量淘汰最旧。
     */
    @Test
    void ringKeepsNewestFirst() {
        AlertHistoryStore store = new AlertHistoryStore();
        for (int i = 0; i < AlertHistoryStore.MAX_EVENTS + 5; i++) {
            store.record(
                    AlertHistoryStore.EVENT_FIRE,
                    "svc-" + i,
                    "error_rate",
                    12.0,
                    10.0,
                    "2026-11-10T00:00:00Z",
                    1_000L + i,
                    null,
                    true,
                    List.of());
        }
        assertEquals(AlertHistoryStore.MAX_EVENTS, store.size());
        List<Map<String, Object>> recent = store.recent(3);
        assertEquals(3, recent.size());
        assertEquals("svc-" + (AlertHistoryStore.MAX_EVENTS + 4), recent.get(0).get("serviceName"));
        assertTrue(recent.get(0).get("atEpochMs") instanceof Number);
    }

    /**
     * 可按服务、事件类型与时间窗筛选。
     */
    @Test
    void queryFiltersByServiceEventAndTime() {
        AlertHistoryStore store = new AlertHistoryStore();
        store.record(
                AlertHistoryStore.EVENT_FIRE,
                "order",
                "error_rate",
                12.0,
                10.0,
                "2026-12-03T01:00:00Z",
                1_000L,
                null,
                true,
                List.of());
        store.record(
                AlertHistoryStore.EVENT_RECOVER,
                "order",
                "error_rate",
                1.0,
                10.0,
                "2026-12-03T02:00:00Z",
                2_000L,
                30L,
                false,
                List.of());
        store.record(
                AlertHistoryStore.EVENT_FIRE,
                "user",
                "error_rate",
                20.0,
                10.0,
                "2026-12-03T03:00:00Z",
                3_000L,
                null,
                true,
                List.of());

        List<Map<String, Object>> byService = store.query("order", null, 0L, 0L, 50);
        assertEquals(2, byService.size());
        assertEquals("order", byService.get(0).get("serviceName"));

        List<Map<String, Object>> byEvent = store.query(null, "recover", 0L, 0L, 50);
        assertEquals(1, byEvent.size());
        assertEquals(AlertHistoryStore.EVENT_RECOVER, byEvent.get(0).get("event"));

        List<Map<String, Object>> byTime = store.query(null, null, 1_500L, 2_500L, 50);
        assertEquals(1, byTime.size());
        assertEquals(2_000L, ((Number) byTime.get(0).get("atEpochMs")).longValue());
    }

    /**
     * 尚未恢复时，同一服务同一指标再次触发只累加次数，深链和编号还在。
     * 恢复之后下一次再记新行。
     */
    @Test
    void repeatedFireBeforeRecoverIncrementsCount() {
        AlertHistoryStore store = new AlertHistoryStore();
        store.record(
                AlertHistoryStore.EVENT_FIRE,
                "order",
                "error_rate",
                12.0,
                10.0,
                "2026-12-15T01:00:00Z",
                1_000L,
                null,
                true,
                List.of());
        store.record(
                AlertHistoryStore.EVENT_FIRE,
                "order",
                "error_rate",
                18.0,
                10.0,
                "2026-12-15T01:30:00Z",
                2_000L,
                null,
                true,
                List.of());
        store.record(
                AlertHistoryStore.EVENT_FIRE,
                "pay",
                "error_rate",
                30.0,
                10.0,
                "2026-12-15T01:40:00Z",
                2_500L,
                null,
                true,
                List.of());

        assertEquals(2, store.size());
        List<Map<String, Object>> order = store.query("order", "fire", 0L, 0L, 20);
        assertEquals(1, order.size());
        assertEquals(2, ((Number) order.get(0).get("fireCount")).intValue());
        assertEquals(2_000L, ((Number) order.get(0).get("atEpochMs")).longValue());
        assertEquals(1_000L, ((Number) order.get(0).get("firstAtEpochMs")).longValue());
        assertEquals(18.0, ((Number) order.get(0).get("value")).doubleValue());
        String id = String.valueOf(order.get(0).get("id"));
        assertTrue(String.valueOf(order.get(0).get("tracesPath")).contains("order"));
        assertTrue(String.valueOf(order.get(0).get("servicePath")).contains("order"));

        store.record(
                AlertHistoryStore.EVENT_FIRE,
                "order",
                "p95_ms",
                800.0,
                500.0,
                "2026-12-15T01:42:00Z",
                2_800L,
                null,
                true,
                List.of());

        store.record(
                AlertHistoryStore.EVENT_FIRE,
                "order",
                "error_rate",
                19.0,
                10.0,
                "2026-12-15T01:45:00Z",
                3_000L,
                null,
                true,
                List.of());
        List<Map<String, Object>> stillOpen = store.query("order", "fire", 0L, 0L, 20);
        Map<String, Object> errorRate = stillOpen.stream()
                .filter(row -> "error_rate".equals(row.get("metric")))
                .findFirst()
                .orElseThrow();
        assertEquals(2, stillOpen.size());
        assertEquals(id, errorRate.get("id"));
        assertEquals(3, ((Number) errorRate.get("fireCount")).intValue());

        store.record(
                AlertHistoryStore.EVENT_RECOVER,
                "order",
                "error_rate",
                1.0,
                10.0,
                "2026-12-15T02:00:00Z",
                4_000L,
                60L,
                false,
                List.of());
        store.record(
                AlertHistoryStore.EVENT_FIRE,
                "order",
                "error_rate",
                21.0,
                10.0,
                "2026-12-15T03:00:00Z",
                5_000L,
                null,
                true,
                List.of());

        List<Map<String, Object>> afterRecover = store.query("order", "fire", 0L, 0L, 20);
        assertEquals(3, afterRecover.size());
        assertEquals("error_rate", afterRecover.get(0).get("metric"));
        assertEquals(1, ((Number) afterRecover.get(0).get("fireCount")).intValue());
        assertTrue(!id.equals(afterRecover.get(0).get("id")));
        assertTrue(afterRecover.stream().anyMatch(row -> id.equals(row.get("id"))
                && ((Number) row.get("fireCount")).intValue() == 3));
        assertTrue(String.valueOf(afterRecover.get(0).get("tracesPath")).startsWith("/"));
        assertTrue(String.valueOf(afterRecover.get(0).get("servicePath")).startsWith("/"));
    }
}
