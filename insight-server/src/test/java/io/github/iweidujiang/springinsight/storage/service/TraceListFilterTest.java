package io.github.iweidujiang.springinsight.storage.service;

import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.storage.QueryWindow;
import io.github.iweidujiang.springinsight.storage.impl.InMemorySpanStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Trace 列表筛选：路径前缀与组合条件。
 *
 * @since 2026-10-08
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
class TraceListFilterTest {

    @Test
    void normalizePathPrefixStripsMethodAndAddsSlash() {
        assertEquals("/api/orders", TraceSpanPersistenceService.normalizePathPrefix("GET /api/orders"));
        assertEquals("/api/orders", TraceSpanPersistenceService.normalizePathPrefix("api/orders"));
        assertEquals("", TraceSpanPersistenceService.normalizePathPrefix("  "));
    }

    @Test
    void operationPathMatchesPrefix() {
        assertTrue(TraceSpanPersistenceService.operationPathMatchesPrefix(
                "GET /api/orders/1", "/api/orders"));
        assertFalse(TraceSpanPersistenceService.operationPathMatchesPrefix(
                "GET /api/users", "/api/orders"));
        assertTrue(TraceSpanPersistenceService.operationPathMatchesPrefix(
                "POST /api/orders", "/api/orders"));
    }

    @Test
    void pickRootWhenAllSpansHaveRemoteParent() {
        long now = System.currentTimeMillis();
        // 入站根带远程 parent（W3C 透传常见），子 Span parent 指向本 Trace
        TraceSpan entry = span("sca-order", "t-x", "POST /order/create", true, now - 200, 200);
        entry.setSpanId("root-span");
        entry.setParentSpanId("remote-from-gateway");
        entry.setSpanKind("SERVER");
        TraceSpan child = span("sca-order", "t-x", "GET /product/1", true, now - 100, 80);
        child.setSpanId("child-span");
        child.setParentSpanId("root-span");
        child.setSpanKind("CLIENT");

        TraceSpanPersistenceService persistence = persistence(entry, child);
        List<Map<String, Object>> rows = persistence.getRecentTraceSummaries(
                24, 10, null, "all", null, 0, null);
        assertEquals(1, rows.size());
        assertEquals("POST /order/create", rows.get(0).get("operationName"));
        assertEquals("sca-order", rows.get(0).get("serviceName"));
    }

    @Test
    void pickRootPrefersServerWhenBothHaveRemoteParent() {
        long now = System.currentTimeMillis();
        TraceSpan client = span("sca-order", "t-y", "GET sca-product/product/price/1", true, now - 200, 215);
        client.setSpanId("client-1");
        client.setParentSpanId("missing-server");
        client.setSpanKind("CLIENT");
        TraceSpan server = span("sca-order", "t-y", "POST /order/create", true, now - 199, 670);
        server.setSpanId("server-1");
        server.setParentSpanId("remote-from-gateway");
        server.setSpanKind("SERVER");

        TraceSpanPersistenceService persistence = persistence(client, server);
        List<Map<String, Object>> rows = persistence.getRecentTraceSummaries(
                24, 10, null, "all", null, 0, null);
        assertEquals(1, rows.size());
        assertEquals("POST /order/create", rows.get(0).get("operationName"));
    }

    @Test
    void serviceDetailSummaryAggregatesKpisAndSlowOps() {
        long now = System.currentTimeMillis();
        TraceSpan fast = span("sca-order", "t1", "GET /order/ping", true, now - 1_000, 20);
        TraceSpan slow = span("sca-order", "t2", "GET /order/create", true, now - 2_000, 500);
        TraceSpan err = span("sca-order", "t3", "GET /order/create", false, now - 3_000, 800);
        err.setRemoteService("sca-product");
        TraceSpan other = span("sca-user", "t4", "GET /user/score/1", true, now - 500, 40);

        TraceSpanPersistenceService persistence = persistence(fast, slow, err, other);
        Map<String, Object> summary = persistence.getServiceDetailSummary("sca-order", 24, 10, 5);

        assertEquals(true, summary.get("found"));
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) summary.get("kpis");
        assertEquals(3, ((Number) kpis.get("span_count")).intValue());
        assertEquals(1, ((Number) kpis.get("error_count")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> slowOps = (List<Map<String, Object>>) summary.get("slowOperations");
        assertFalse(slowOps.isEmpty());
        assertEquals("GET /order/create", slowOps.get(0).get("operationName"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> outbound = (List<Map<String, Object>>) summary.get("outbound");
        assertEquals(1, outbound.size());
        assertEquals("sca-product", outbound.get(0).get("target_service"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) summary.get("recentTraces");
        assertEquals(3, recent.size());
        assertNotEquals(Boolean.TRUE, summary.get("aggregated"));
    }

    @Test
    void serviceDetailSummary_overBudgetStillShowsKpisSlowOpsAndDeps() {
        long now = System.currentTimeMillis();
        TraceSpan fast = span("sca-order", "t1", "GET /order/ping", true, now - 1_000, 20);
        TraceSpan slow = span("sca-order", "t2", "GET /order/create", true, now - 2_000, 500);
        TraceSpan err = span("sca-order", "t3", "GET /order/create", false, now - 3_000, 800);
        err.setRemoteService("sca-product");
        TraceSpan other = span("sca-user", "t4", "GET /user/score/1", true, now - 500, 40);
        TraceSpan jdbc = span("sca-user", "t-jdbc", "DB CALL", true, now - 400, 30);
        jdbc.setSpanId("t-jdbc-client");
        jdbc.setComponent("JDBC");
        jdbc.setRemoteService("h2:mem:sca_user_demo");

        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        storage.setSnapshotQueryMaxSpans(1);
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, storage);
        persistence.saveTraceSpans(List.of(fast, slow, err, other, jdbc));

        Map<String, Object> summary = persistence.getServiceDetailSummary("sca-order", 24, 10, 5);
        assertEquals(Boolean.TRUE, summary.get("aggregated"));
        assertEquals(true, summary.get("found"));
        assertEquals(false, summary.get("external"));
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) summary.get("kpis");
        assertEquals(3, ((Number) kpis.get("span_count")).intValue());
        assertEquals(1, ((Number) kpis.get("error_count")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> slowOps = (List<Map<String, Object>>) summary.get("slowOperations");
        assertFalse(slowOps.isEmpty());
        assertEquals("GET /order/create", slowOps.get(0).get("operationName"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> outbound = (List<Map<String, Object>>) summary.get("outbound");
        assertEquals(1, outbound.size());
        assertEquals("sca-product", outbound.get(0).get("target_service"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) summary.get("recentTraces");
        assertEquals(3, recent.size());

        Map<String, Object> external = persistence.getServiceDetailSummary("h2:mem:sca_user_demo", 24, 10, 5);
        assertEquals(Boolean.TRUE, external.get("aggregated"));
        assertEquals(true, external.get("found"));
        assertEquals(true, external.get("external"));
        @SuppressWarnings("unchecked")
        Map<String, Object> externalKpis = (Map<String, Object>) external.get("kpis");
        assertEquals(1, ((Number) externalKpis.get("span_count")).intValue());
    }

    @Test
    void lastActivity_overBudgetKeepsNewestStartPerService() {
        long now = System.currentTimeMillis();
        TraceSpan older = span("sca-order", "t-old", "GET /order/1", true, now - 5_000, 20);
        TraceSpan newer = span("sca-order", "t-new", "GET /order/2", true, now - 800, 30);
        TraceSpan user = span("sca-user", "t-user", "GET /user/1", true, now - 2_000, 15);
        TraceSpan blank = span("  ", "t-blank", "GET /x", true, now - 100, 10);
        TraceSpan noStart = span("sca-gateway", "t-zero", "GET /", true, 0, 10);

        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        storage.setSnapshotQueryMaxSpans(1);
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, storage);
        persistence.saveTraceSpans(List.of(older, newer, user, blank, noStart));

        Map<String, Long> last = persistence.getLastActivityEpochMsByService();
        assertEquals(now - 800, last.get("sca-order"));
        assertEquals(now - 2_000, last.get("sca-user"));
        assertFalse(last.containsKey("sca-gateway"));
        assertFalse(last.containsKey("  "));
    }

    @Test
    void filterByRemoteService_includesJdbcCalleeTraces() {
        long now = System.currentTimeMillis();
        TraceSpan server = span("sca-user", "t-jdbc", "GET /user/jdbc/slow", true, now - 1_000, 700);
        server.setSpanKind("SERVER");
        TraceSpan jdbc = span("sca-user", "t-jdbc", "DB CALL", true, now - 900, 600);
        jdbc.setSpanId("t-jdbc-client");
        jdbc.setParentSpanId(server.getSpanId());
        jdbc.setSpanKind("CLIENT");
        jdbc.setComponent("JDBC");
        jdbc.setRemoteService("h2:mem:sca_user_demo");

        TraceSpanPersistenceService persistence = persistence(server, jdbc);
        List<Map<String, Object>> byRemote = persistence.getRecentTraceSummaries(
                24, 10, "h2:mem:sca_user_demo", "all", null, 0, null);
        assertEquals(1, byRemote.size());
        assertEquals("t-jdbc", byRemote.get(0).get("traceId"));

        Map<String, Object> summary = persistence.getServiceDetailSummary("h2:mem:sca_user_demo", 24, 10, 5);
        assertEquals(true, summary.get("found"));
        assertEquals(true, summary.get("external"));
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) summary.get("kpis");
        assertEquals(1, ((Number) kpis.get("span_count")).intValue());
    }

    @Test
    void jdbcSummary_aggregatesByRemoteAndRecent() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("provider", "t-http", "GET /api/jdbc/slow", true, now - 2_000, 100);
        http.setComponent("Servlet");

        TraceSpan slow = span("provider", "t-jdbc", "DB CALL", true, now - 1_000, 600);
        slow.setComponent("JDBC");
        slow.setRemoteService("h2:mem:boot2_provider_demo");
        slow.setTags(Map.of("db.slow", "true", "db.sql_type", "CALL", "db.sql", "CALL SLEEP_MS(600)"));

        TraceSpan err = span("provider", "t-jdbc-err", "DB SELECT", false, now - 500, 20);
        err.setComponent("JDBC");
        err.setRemoteService("h2:mem:boot2_provider_demo");
        err.setTags(Map.of("db.sql_type", "SELECT", "db.sql", "SELECT * FROM missing"));

        TraceSpan otherSvc = span("other", "t-other", "DB SELECT", true, now - 300, 50);
        otherSvc.setComponent("JDBC");
        otherSvc.setRemoteService("mysql:app");

        TraceSpanPersistenceService persistence = persistence(http, slow, err, otherSvc);
        Map<String, Object> all = persistence.getJdbcSummary(24, null, 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(3, ((Number) kpis.get("spanCount")).intValue());
        assertEquals(1, ((Number) kpis.get("errorCount")).intValue());
        assertEquals(1, ((Number) kpis.get("slowCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byRemote = (List<Map<String, Object>>) all.get("byRemote");
        assertEquals(2, byRemote.size());
        assertEquals("h2:mem:boot2_provider_demo", byRemote.get(0).get("remoteService"));
        assertEquals(2, ((Number) byRemote.get(0).get("callCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) all.get("recent");
        assertEquals(3, recent.size());
        assertTrue(recent.stream().noneMatch(r -> "GET /api/jdbc/slow".equals(r.get("operationName"))));
        assertEquals("CALL SLEEP_MS(600)", recent.stream()
                .filter(r -> Boolean.TRUE.equals(r.get("slow")))
                .findFirst()
                .orElseThrow()
                .get("sql"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byFingerprint = (List<Map<String, Object>>) all.get("byFingerprint");
        assertTrue(byFingerprint.size() >= 2);
        assertTrue(byFingerprint.stream().anyMatch(r ->
                String.valueOf(r.get("fingerprint")).contains("SLEEP_MS")
                        || String.valueOf(r.get("sampleSql")).contains("SLEEP_MS")));

        Map<String, Object> filtered = persistence.getJdbcSummary(24, "provider", 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> fk = (Map<String, Object>) filtered.get("kpis");
        assertEquals(2, ((Number) fk.get("spanCount")).intValue());
        assertNotEquals(Boolean.TRUE, all.get("aggregated"));
    }

    @Test
    void jdbcSummary_overBudgetStillAggregatesByFingerprint() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("provider", "t-http", "GET /api/jdbc/slow", true, now - 2_000, 100);
        http.setComponent("Servlet");

        TraceSpan slow = span("provider", "t-jdbc", "DB CALL", true, now - 1_000, 600);
        slow.setComponent("JDBC");
        slow.setRemoteService("h2:mem:boot2_provider_demo");
        slow.setTags(Map.of("db.slow", "true", "db.sql_type", "CALL", "db.sql", "CALL SLEEP_MS(600)"));

        TraceSpan err = span("provider", "t-jdbc-err", "DB SELECT", false, now - 500, 20);
        err.setComponent("JDBC");
        err.setRemoteService("h2:mem:boot2_provider_demo");
        err.setTags(Map.of("db.sql_type", "SELECT", "db.sql", "SELECT * FROM missing"));

        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        storage.setSnapshotQueryMaxSpans(1);
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, storage);
        persistence.saveTraceSpans(List.of(http, slow, err));

        Map<String, Object> all = persistence.getJdbcSummary(24, null, 1);
        assertEquals(Boolean.TRUE, all.get("aggregated"));
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(2, ((Number) kpis.get("spanCount")).intValue());
        assertEquals(1, ((Number) kpis.get("errorCount")).intValue());
        assertEquals(1, ((Number) kpis.get("slowCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) all.get("recent");
        assertEquals(1, recent.size());
        assertEquals("SELECT * FROM missing", recent.get(0).get("sql"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byFingerprint = (List<Map<String, Object>>) all.get("byFingerprint");
        assertTrue(byFingerprint.stream().anyMatch(row ->
                String.valueOf(row.get("fingerprint")).contains("SLEEP_MS")));

        Map<String, Object> filtered = persistence.getJdbcSummary(24, "other", 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> filteredKpis = (Map<String, Object>) filtered.get("kpis");
        assertEquals(0, ((Number) filteredKpis.get("spanCount")).intValue());
    }

    @Test
    void mongoSummary_aggregatesByCollectionAndOperation() {
        long now = System.currentTimeMillis();
        TraceSpan jdbc = span("provider", "t-jdbc", "DB SELECT", true, now - 2_000, 20);
        jdbc.setComponent("JDBC");
        jdbc.setTags(Map.of("db.sql", "SELECT 1"));

        TraceSpan find = span("sca-user", "t-mongo-find", "MONGODB find sca_demo_notes", true, now - 1_000, 40);
        find.setComponent("MONGODB");
        find.setRemoteService("sca-demo-mongo:27017");
        find.setTags(Map.of("db.collection", "sca_demo_notes", "db.operation", "find"));

        TraceSpan insert = span("sca-user", "t-mongo-insert", "MONGODB insertOne sca_demo_notes", true, now - 800, 90);
        insert.setComponent("MONGODB");
        insert.setRemoteService("sca-demo-mongo:27017");
        insert.setTags(Map.of(
                "db.collection", "sca_demo_notes",
                "db.operation", "insertOne",
                "db.slow", "true"));

        TraceSpan err = span("sca-user", "t-mongo-err", "MONGODB find sca_demo_notes", false, now - 400, 15);
        err.setComponent("MONGODB");
        err.setRemoteService("sca-demo-mongo:27017");
        err.setTags(Map.of("db.collection", "sca_demo_notes", "db.operation", "find"));

        TraceSpanPersistenceService persistence = persistence(jdbc, find, insert, err);
        Map<String, Object> all = persistence.getMongoSummary(QueryWindow.ofHours(24), null, null);
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(3, ((Number) kpis.get("spanCount")).intValue());
        assertEquals(1, ((Number) kpis.get("errorCount")).intValue());
        assertEquals(1, ((Number) kpis.get("slowCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byCollection = (List<Map<String, Object>>) all.get("byCollection");
        assertEquals(2, byCollection.size());
        assertTrue(byCollection.stream().anyMatch(row ->
                "sca_demo_notes".equals(row.get("collection"))
                        && "find".equals(row.get("operation"))
                        && ((Number) row.get("callCount")).intValue() == 2
                        && ((Number) row.get("errorCount")).intValue() == 1));
        assertTrue(byCollection.stream().anyMatch(row ->
                "insertOne".equals(row.get("operation"))
                        && ((Number) row.get("slowCount")).intValue() == 1));

        Map<String, Object> jdbcOnly = persistence.getJdbcSummary(24, null, 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> jdbcKpis = (Map<String, Object>) jdbcOnly.get("kpis");
        assertEquals(1, ((Number) jdbcKpis.get("spanCount")).intValue());
    }

    @Test
    void mongoSummary_overBudgetStillAggregatesByCollection() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("sca-user", "t-http", "GET /user/mongo", true, now - 2_000, 30);
        http.setComponent("Servlet");

        TraceSpan find = span("sca-user", "t-mongo-find", "MONGODB find notes", true, now - 1_000, 40);
        find.setComponent("MONGODB");
        find.setRemoteService("mongo:27017");
        find.setTags(Map.of("db.collection", "notes", "db.operation", "find"));

        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        storage.setSnapshotQueryMaxSpans(1);
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, storage);
        persistence.saveTraceSpans(List.of(http, find));

        Map<String, Object> all = persistence.getMongoSummary(QueryWindow.ofHours(24), null, null);
        assertEquals(Boolean.TRUE, all.get("aggregated"));
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(1, ((Number) kpis.get("spanCount")).intValue());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byCollection = (List<Map<String, Object>>) all.get("byCollection");
        assertEquals(1, byCollection.size());
        assertEquals("notes", byCollection.get(0).get("collection"));
        assertEquals("find", byCollection.get(0).get("operation"));
    }

    @Test
    void redisSummary_aggregatesByRemoteAndRecent() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("order", "t-http", "GET /order/1", true, now - 2_000, 40);
        http.setComponent("Servlet");

        TraceSpan slow = span("order", "t-redis", "REDIS GET", true, now - 1_000, 80);
        slow.setComponent("REDIS");
        slow.setRemoteService("redis:6379");
        slow.setTags(Map.of("redis.slow", "true", "redis.command", "GET", "redis.key", "order:1"));

        TraceSpan err = span("order", "t-redis-err", "REDIS SET", false, now - 500, 5);
        err.setComponent("REDIS");
        err.setRemoteService("redis:6379");
        err.setTags(Map.of("redis.command", "SET", "redis.key", "order:1"));

        TraceSpan otherSvc = span("cart", "t-other", "REDIS GET", true, now - 300, 3);
        otherSvc.setComponent("REDIS");
        otherSvc.setRemoteService("redis-cache");

        TraceSpanPersistenceService persistence = persistence(http, slow, err, otherSvc);
        Map<String, Object> all = persistence.getRedisSummary(24, null, 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(3, ((Number) kpis.get("spanCount")).intValue());
        assertEquals(1, ((Number) kpis.get("errorCount")).intValue());
        assertEquals(1, ((Number) kpis.get("slowCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byRemote = (List<Map<String, Object>>) all.get("byRemote");
        assertEquals(2, byRemote.size());
        assertEquals("redis:6379", byRemote.get(0).get("remoteService"));
        assertEquals(2, ((Number) byRemote.get(0).get("callCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byCommand = (List<Map<String, Object>>) all.get("byCommand");
        assertTrue(byCommand.size() >= 2);
        assertTrue(byCommand.stream().anyMatch(r -> "GET".equals(r.get("command"))));
        assertTrue(byCommand.stream().anyMatch(r -> "SET".equals(r.get("command"))));
        Map<String, Object> getRow = byCommand.stream()
                .filter(r -> "GET".equals(r.get("command")))
                .findFirst()
                .orElseThrow();
        assertEquals(2, ((Number) getRow.get("callCount")).intValue());
        assertEquals(1, ((Number) getRow.get("slowCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) all.get("recent");
        assertEquals(3, recent.size());
        assertTrue(recent.stream().noneMatch(r -> "GET /order/1".equals(r.get("operationName"))));
        assertEquals("order:1", recent.stream()
                .filter(r -> Boolean.TRUE.equals(r.get("slow")))
                .findFirst()
                .orElseThrow()
                .get("key"));

        Map<String, Object> filtered = persistence.getRedisSummary(24, "order", 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> fk = (Map<String, Object>) filtered.get("kpis");
        assertEquals(2, ((Number) fk.get("spanCount")).intValue());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> filteredCmds = (List<Map<String, Object>>) filtered.get("byCommand");
        assertEquals(2, filteredCmds.size());
        assertNotEquals(Boolean.TRUE, all.get("aggregated"));
    }

    @Test
    void redisSummary_overBudgetStillAggregatesByCommand() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("order", "t-http", "GET /order/1", true, now - 2_000, 40);
        http.setComponent("Servlet");

        TraceSpan slow = span("order", "t-redis", "REDIS GET", true, now - 1_000, 80);
        slow.setComponent("REDIS");
        slow.setRemoteService("redis:6379");
        slow.setTags(Map.of("redis.slow", "true", "redis.command", "GET", "redis.key", "order:1"));

        TraceSpan err = span("order", "t-redis-err", "REDIS SET", false, now - 500, 5);
        err.setComponent("REDIS");
        err.setRemoteService("redis:6379");
        err.setTags(Map.of("redis.command", "SET", "redis.key", "cart:1"));

        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        storage.setSnapshotQueryMaxSpans(1);
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, storage);
        persistence.saveTraceSpans(List.of(http, slow, err));

        Map<String, Object> all = persistence.getRedisSummary(24, null, 1);
        assertEquals(Boolean.TRUE, all.get("aggregated"));
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(2, ((Number) kpis.get("spanCount")).intValue());
        assertEquals(1, ((Number) kpis.get("errorCount")).intValue());
        assertEquals(1, ((Number) kpis.get("slowCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) all.get("recent");
        assertEquals(1, recent.size());
        assertEquals("SET", recent.get(0).get("command"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byCommand = (List<Map<String, Object>>) all.get("byCommand");
        assertTrue(byCommand.stream().anyMatch(row -> "GET".equals(row.get("command"))));
        assertTrue(byCommand.stream().anyMatch(row -> "SET".equals(row.get("command"))));

        Map<String, Object> filtered = persistence.getRedisSummary(24, "other", 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> filteredKpis = (Map<String, Object>) filtered.get("kpis");
        assertEquals(0, ((Number) filteredKpis.get("spanCount")).intValue());
    }

    @Test
    void redisSummary_countsReactiveCommandsWithSyncCommands() {
        long now = System.currentTimeMillis();
        TraceSpan syncGet = span("order", "t-sync", "REDIS GET", true, now - 1_000, 4);
        syncGet.setComponent("REDIS");
        syncGet.setRemoteService("redis:6379");
        syncGet.setTags(Map.of("redis.command", "GET", "redis.key", "order:1"));

        TraceSpan reactiveGet = span("order", "t-reactive", "REDIS GET", true, now - 400, 6);
        reactiveGet.setComponent("REDIS");
        reactiveGet.setRemoteService("redis:6379");
        reactiveGet.setTags(Map.of("redis.command", "GET", "redis.key", "order:1:reactive"));

        TraceSpanPersistenceService persistence = persistence(syncGet, reactiveGet);
        Map<String, Object> all = persistence.getRedisSummary(24, null, 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(2, ((Number) kpis.get("spanCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byCommand = (List<Map<String, Object>>) all.get("byCommand");
        assertEquals(1, byCommand.size());
        assertEquals("GET", byCommand.get(0).get("command"));
        assertEquals(2, ((Number) byCommand.get(0).get("callCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) all.get("recent");
        assertEquals(2, recent.size());
        assertTrue(recent.stream().anyMatch(row -> "order:1".equals(row.get("key"))));
        assertTrue(recent.stream().anyMatch(row -> "order:1:reactive".equals(row.get("key"))));
        assertNotEquals(Boolean.TRUE, all.get("aggregated"));
    }

    @Test
    void redisSummary_overBudgetStillCountsReactiveWithSync() {
        long now = System.currentTimeMillis();
        TraceSpan syncGet = span("order", "t-sync", "REDIS GET", true, now - 1_000, 4);
        syncGet.setComponent("REDIS");
        syncGet.setRemoteService("redis:6379");
        syncGet.setTags(Map.of("redis.command", "GET", "redis.key", "order:1"));

        TraceSpan reactiveSet = span("order", "t-reactive", "REDIS SET", true, now - 400, 8);
        reactiveSet.setComponent("REDIS");
        reactiveSet.setRemoteService("redis:6379");
        reactiveSet.setTags(Map.of("redis.command", "SET", "redis.key", "order:1:reactive"));

        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        storage.setSnapshotQueryMaxSpans(1);
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, storage);
        persistence.saveTraceSpans(List.of(syncGet, reactiveSet));

        Map<String, Object> all = persistence.getRedisSummary(24, null, 10);
        assertEquals(Boolean.TRUE, all.get("aggregated"));
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(2, ((Number) kpis.get("spanCount")).intValue());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byCommand = (List<Map<String, Object>>) all.get("byCommand");
        assertTrue(byCommand.stream().anyMatch(row -> "GET".equals(row.get("command"))));
        assertTrue(byCommand.stream().anyMatch(row -> "SET".equals(row.get("command"))));
    }

    @Test
    void messagingSummary_aggregatesByDestinationAndOperation() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("sca-order", "t-http", "GET /order/1", true, now - 2_000, 40);
        http.setComponent("Servlet");

        TraceSpan slowPublish = span("sca-order", "t-rabbit-pub", "RABBIT PRODUCE sca.demo.orders", true, now - 1_000, 80);
        slowPublish.setComponent("RABBITMQ");
        slowPublish.setRemoteService("sca.demo.orders");
        slowPublish.setTags(Map.of(
                "messaging.operation", "publish",
                "messaging.destination", "sca.demo.orders",
                "messaging.rabbitmq.slow", "true",
                "messaging.rabbitmq.routing_key", "order.created"));

        TraceSpan errConsume = span("sca-user", "t-rabbit-con", "RABBIT CONSUME sca.demo.orders.created", false, now - 500, 12);
        errConsume.setComponent("RABBITMQ");
        errConsume.setRemoteService("sca.demo.orders.created");
        errConsume.setTags(Map.of(
                "messaging.operation", "process",
                "messaging.destination", "sca.demo.orders.created"));

        TraceSpan otherSvc = span("sca-gateway", "t-other", "RABBIT PRODUCE other.ex", true, now - 300, 3);
        otherSvc.setComponent("RABBITMQ");
        otherSvc.setRemoteService("other.ex");
        otherSvc.setTags(Map.of("messaging.operation", "publish", "messaging.destination", "other.ex"));

        TraceSpanPersistenceService persistence = persistence(http, slowPublish, errConsume, otherSvc);
        Map<String, Object> all = persistence.getMessagingSummary(24, null, 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(3, ((Number) kpis.get("spanCount")).intValue());
        assertEquals(1, ((Number) kpis.get("errorCount")).intValue());
        assertEquals(1, ((Number) kpis.get("slowCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byDestination = (List<Map<String, Object>>) all.get("byDestination");
        assertEquals(3, byDestination.size());
        assertTrue(byDestination.stream().anyMatch(r -> "sca.demo.orders".equals(r.get("destination"))));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byOperation = (List<Map<String, Object>>) all.get("byOperation");
        assertTrue(byOperation.size() >= 2);
        Map<String, Object> publishRow = byOperation.stream()
                .filter(r -> "publish".equals(r.get("operation")))
                .findFirst()
                .orElseThrow();
        assertEquals(2, ((Number) publishRow.get("callCount")).intValue());
        assertEquals(1, ((Number) publishRow.get("slowCount")).intValue());
        assertEquals("rabbitmq", publishRow.get("system"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) all.get("recent");
        assertEquals(3, recent.size());
        assertTrue(recent.stream().noneMatch(r -> "GET /order/1".equals(r.get("operationName"))));
        assertEquals("order.created", recent.stream()
                .filter(r -> Boolean.TRUE.equals(r.get("slow")))
                .findFirst()
                .orElseThrow()
                .get("routingKey"));

        Map<String, Object> filtered = persistence.getMessagingSummary(24, "sca-order", 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> fk = (Map<String, Object>) filtered.get("kpis");
        assertEquals(1, ((Number) fk.get("spanCount")).intValue());
        assertNotEquals(Boolean.TRUE, all.get("aggregated"));
    }

    @Test
    void messagingSummary_keepsKafkaTopicsApartFromRabbit() {
        long now = System.currentTimeMillis();
        TraceSpan rabbit = span("sca-order", "t-rabbit", "RABBIT PRODUCE orders", true, now - 1_000, 20);
        rabbit.setComponent("RABBITMQ");
        rabbit.setRemoteService("orders");
        rabbit.setTags(Map.of(
                "messaging.operation", "publish",
                "messaging.destination", "orders"));

        TraceSpan kafkaPublish = span("sca-order", "t-kafka", "KAFKA PRODUCE orders", true, now - 800, 30);
        kafkaPublish.setComponent("KAFKA");
        kafkaPublish.setRemoteService("orders");
        kafkaPublish.setTags(Map.of(
                "messaging.operation", "publish",
                "messaging.destination", "orders",
                "messaging.kafka.slow", "true"));

        TraceSpan kafkaConsume = span("sca-user", "t-kafka-c", "KAFKA CONSUME orders", false, now - 600, 15);
        kafkaConsume.setComponent("KAFKA");
        kafkaConsume.setRemoteService("orders");
        kafkaConsume.setTags(Map.of(
                "messaging.operation", "process",
                "messaging.destination", "orders"));

        TraceSpanPersistenceService persistence = persistence(rabbit, kafkaPublish, kafkaConsume);
        Map<String, Object> all = persistence.getMessagingSummary(24, null, 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(3, ((Number) kpis.get("spanCount")).intValue());
        assertEquals(1, ((Number) kpis.get("errorCount")).intValue());
        assertEquals(1, ((Number) kpis.get("slowCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byDestination = (List<Map<String, Object>>) all.get("byDestination");
        Map<String, Object> rabbitDest = byDestination.stream()
                .filter(r -> "rabbitmq".equals(r.get("system")) && "orders".equals(r.get("destination")))
                .findFirst()
                .orElseThrow();
        assertEquals(1, ((Number) rabbitDest.get("callCount")).intValue());
        Map<String, Object> kafkaDest = byDestination.stream()
                .filter(r -> "kafka".equals(r.get("system")) && "orders".equals(r.get("destination")))
                .findFirst()
                .orElseThrow();
        assertEquals(2, ((Number) kafkaDest.get("callCount")).intValue());
        assertEquals(1, ((Number) kafkaDest.get("errorCount")).intValue());
        assertEquals(1, ((Number) kafkaDest.get("slowCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byOperation = (List<Map<String, Object>>) all.get("byOperation");
        assertEquals(1, byOperation.stream()
                .filter(r -> "kafka".equals(r.get("system")) && "publish".equals(r.get("operation")))
                .map(r -> ((Number) r.get("callCount")).intValue())
                .findFirst()
                .orElseThrow()
                .intValue());
        assertEquals(1, byOperation.stream()
                .filter(r -> "rabbitmq".equals(r.get("system")) && "publish".equals(r.get("operation")))
                .map(r -> ((Number) r.get("callCount")).intValue())
                .findFirst()
                .orElseThrow()
                .intValue());
    }

    @Test
    void messagingSummary_overBudgetStillSeparatesRabbitAndKafka() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("sca-order", "t-http", "GET /order/1", true, now - 2_000, 40);
        http.setComponent("Servlet");

        TraceSpan rabbit = span("sca-order", "t-rabbit", "RABBIT PRODUCE orders", true, now - 1_000, 20);
        rabbit.setComponent("RABBITMQ");
        rabbit.setRemoteService("orders");
        rabbit.setTags(Map.of(
                "messaging.operation", "publish",
                "messaging.destination", "orders",
                "messaging.rabbitmq.slow", "true",
                "messaging.rabbitmq.routing_key", "order.created"));

        TraceSpan kafka = span("sca-user", "t-kafka", "KAFKA CONSUME orders", false, now - 400, 15);
        kafka.setComponent("KAFKA");
        kafka.setRemoteService("orders");
        kafka.setTags(Map.of(
                "messaging.operation", "process",
                "messaging.destination", "orders"));

        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        storage.setSnapshotQueryMaxSpans(1);
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, storage);
        persistence.saveTraceSpans(List.of(http, rabbit, kafka));

        Map<String, Object> all = persistence.getMessagingSummary(24, null, 1);
        assertEquals(Boolean.TRUE, all.get("aggregated"));
        @SuppressWarnings("unchecked")
        Map<String, Object> kpis = (Map<String, Object>) all.get("kpis");
        assertEquals(2, ((Number) kpis.get("spanCount")).intValue());
        assertEquals(1, ((Number) kpis.get("errorCount")).intValue());
        assertEquals(1, ((Number) kpis.get("slowCount")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> byDestination = (List<Map<String, Object>>) all.get("byDestination");
        assertEquals(1, byDestination.stream()
                .filter(row -> "rabbitmq".equals(row.get("system")) && "orders".equals(row.get("destination")))
                .count());
        assertEquals(1, byDestination.stream()
                .filter(row -> "kafka".equals(row.get("system")) && "orders".equals(row.get("destination")))
                .count());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> recent = (List<Map<String, Object>>) all.get("recent");
        assertEquals(1, recent.size());
        assertEquals("kafka", recent.get(0).get("system"));
        assertEquals("process", recent.get(0).get("operation"));

        Map<String, Object> filtered = persistence.getMessagingSummary(24, "other", 10);
        @SuppressWarnings("unchecked")
        Map<String, Object> filteredKpis = (Map<String, Object>) filtered.get("kpis");
        assertEquals(0, ((Number) filteredKpis.get("spanCount")).intValue());
    }

    @Test
    void serviceDependencies_excludesJdbcRemoteEdges() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("boot2-demo-consumer", "t1", "GET /call-jdbc-slow", true, now - 1_000, 800);
        http.setSpanKind("CLIENT");
        http.setComponent("OpenFeign");
        http.setRemoteService("boot2-demo-provider");

        TraceSpan jdbc = span("boot2-demo-provider", "t1", "DB CALL", true, now - 900, 600);
        jdbc.setSpanKind("CLIENT");
        jdbc.setComponent("JDBC");
        jdbc.setRemoteService("h2:mem:boot2_provider_demo");

        TraceSpanPersistenceService persistence = persistence(http, jdbc);
        List<Map<String, Object>> deps = persistence.getServiceDependencies(24);
        assertEquals(1, deps.size());
        assertEquals("boot2-demo-consumer", deps.get(0).get("source_service"));
        assertEquals("boot2-demo-provider", deps.get(0).get("target_service"));

        Map<String, Object> window = persistence.summarizeWindow(now - 3_600_000L, now + 1_000L, 10);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hotEdges = (List<Map<String, Object>>) window.get("hotEdges");
        assertEquals(1, hotEdges.size());
        assertEquals("boot2-demo-provider", hotEdges.get(0).get("targetService"));
    }

    @Test
    void serviceDependencies_excludesRedisRemoteEdges() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("order", "t-redis", "GET /order/1", true, now - 1_000, 80);
        http.setSpanKind("CLIENT");
        http.setComponent("OpenFeign");
        http.setRemoteService("user");

        TraceSpan redis = span("order", "t-redis", "REDIS GET", true, now - 900, 12);
        redis.setSpanKind("CLIENT");
        redis.setComponent("REDIS");
        redis.setRemoteService("cache.internal:6379");

        TraceSpanPersistenceService persistence = persistence(http, redis);
        List<Map<String, Object>> deps = persistence.getServiceDependencies(24);
        assertEquals(1, deps.size());
        assertEquals("user", deps.get(0).get("target_service"));

        Map<String, Object> window = persistence.summarizeWindow(now - 3_600_000L, now + 1_000L, 10);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hotEdges = (List<Map<String, Object>>) window.get("hotEdges");
        assertEquals(1, hotEdges.size());
        assertEquals("user", hotEdges.get(0).get("targetService"));
    }

    @Test
    void serviceDependencies_excludesRabbitDestinationEdges() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("sca-gateway", "t-rabbit", "GET /call-rabbit-roundtrip", true, now - 1_000, 200);
        http.setSpanKind("CLIENT");
        http.setComponent("SpringCloudGateway");
        http.setRemoteService("sca-order");

        TraceSpan produce = span("sca-order", "t-rabbit", "RABBIT PRODUCE sca.demo.orders", true, now - 900, 5);
        produce.setSpanKind("CLIENT");
        produce.setComponent("RABBITMQ");
        produce.setRemoteService("sca.demo.orders");
        produce.setTags(Map.of("messaging.operation", "publish"));

        TraceSpan consume = span("sca-user", "t-rabbit", "RABBIT CONSUME sca.demo.orders.created", true, now - 800, 8);
        consume.setSpanKind("CONSUMER");
        consume.setComponent("RABBITMQ");
        consume.setRemoteService("sca.demo.orders.created");
        consume.setTags(Map.of("messaging.operation", "process"));

        TraceSpanPersistenceService persistence = persistence(http, produce, consume);
        List<Map<String, Object>> deps = persistence.getServiceDependencies(24);
        assertEquals(1, deps.size());
        assertEquals("sca-gateway", deps.get(0).get("source_service"));
        assertEquals("sca-order", deps.get(0).get("target_service"));
        assertNull(deps.get(0).get("edge_kind"));

        Map<String, Object> window = persistence.summarizeWindow(now - 3_600_000L, now + 1_000L, 10);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hotEdges = (List<Map<String, Object>>) window.get("hotEdges");
        assertEquals(1, hotEdges.size());
        assertEquals("sca-order", hotEdges.get(0).get("targetService"));
    }

    @Test
    void serviceDependencies_showsKafkaTopicsAsMessagingNodesAndSkipsHotEdges() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("sca-gateway", "t-kafka", "GET /call-kafka-roundtrip", true, now - 1_000, 200);
        http.setSpanKind("CLIENT");
        http.setComponent("SpringCloudGateway");
        http.setRemoteService("sca-order");

        TraceSpan produce = span("sca-order", "t-kafka", "KAFKA PRODUCE sca.demo.orders", true, now - 900, 5);
        produce.setSpanKind("CLIENT");
        produce.setComponent("KAFKA");
        produce.setRemoteService("sca.demo.orders");
        produce.setTags(Map.of("messaging.operation", "publish", "messaging.destination", "sca.demo.orders"));

        TraceSpan consume = span("sca-user", "t-kafka", "KAFKA CONSUME sca.demo.orders", true, now - 800, 8);
        consume.setSpanKind("CONSUMER");
        consume.setComponent("KAFKA");
        consume.setRemoteService("sca.demo.orders");
        consume.setTags(Map.of("messaging.operation", "process", "messaging.destination", "sca.demo.orders"));

        TraceSpanPersistenceService persistence = persistence(http, produce, consume);
        List<Map<String, Object>> deps = persistence.getServiceDependencies(24);
        assertEquals(3, deps.size());
        Map<String, Object> httpEdge = deps.stream()
                .filter(d -> "sca-order".equals(d.get("target_service")))
                .findFirst()
                .orElseThrow();
        assertNull(httpEdge.get("edge_kind"));

        Map<String, Object> publish = deps.stream()
                .filter(d -> "sca-order".equals(d.get("source_service")))
                .findFirst()
                .orElseThrow();
        assertEquals("sca.demo.orders", publish.get("target_service"));
        assertEquals("messaging", publish.get("edge_kind"));
        assertEquals("messaging", publish.get("target_node_kind"));
        assertEquals("KAFKA", publish.get("component"));
        assertEquals("publish", publish.get("messaging_operation"));

        Map<String, Object> process = deps.stream()
                .filter(d -> "sca-user".equals(d.get("source_service")))
                .findFirst()
                .orElseThrow();
        assertEquals("process", process.get("messaging_operation"));

        Map<String, Object> window = persistence.summarizeWindow(now - 3_600_000L, now + 1_000L, 10);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hotEdges = (List<Map<String, Object>>) window.get("hotEdges");
        assertEquals(1, hotEdges.size());
        assertEquals("sca-order", hotEdges.get(0).get("targetService"));
    }

    @Test
    void serviceDependencies_showsMongoAsDatastoreAndSkipsHotEdges() {
        long now = System.currentTimeMillis();
        TraceSpan http = span("sca-gateway", "t-mongo", "GET /call-mongo-note", true, now - 1_000, 200);
        http.setSpanKind("CLIENT");
        http.setComponent("SpringCloudGateway");
        http.setRemoteService("sca-order");

        TraceSpan feign = span("sca-order", "t-mongo", "GET /user/mongo", true, now - 900, 40);
        feign.setSpanKind("CLIENT");
        feign.setComponent("OpenFeign");
        feign.setRemoteService("sca-user");

        TraceSpan insert = span("sca-user", "t-mongo", "MONGODB insert sca_demo_notes", true, now - 800, 6);
        insert.setSpanId("t-mongo-insert");
        insert.setSpanKind("CLIENT");
        insert.setComponent("MONGODB");
        insert.setRemoteService("sca-demo-mongo:27017");

        TraceSpan find = span("sca-user", "t-mongo", "MONGODB find sca_demo_notes", false, now - 700, 4);
        find.setSpanId("t-mongo-find");
        find.setSpanKind("CLIENT");
        find.setComponent("MONGODB");
        find.setRemoteService("sca-demo-mongo:27017");
        find.setStatusCode("ERROR");

        TraceSpanPersistenceService persistence = persistence(http, feign, insert, find);
        List<Map<String, Object>> deps = persistence.getServiceDependencies(24);
        Map<String, Object> mongo = deps.stream()
                .filter(d -> "sca-demo-mongo:27017".equals(d.get("target_service")))
                .findFirst()
                .orElseThrow();
        assertEquals("sca-user", mongo.get("source_service"));
        assertEquals("datastore", mongo.get("edge_kind"));
        assertEquals("datastore", mongo.get("target_node_kind"));
        assertEquals("MONGODB", mongo.get("component"));
        assertEquals(2L, ((Number) mongo.get("call_count")).longValue());
        assertEquals(1L, ((Number) mongo.get("error_count")).longValue());

        Map<String, Object> window = persistence.summarizeWindow(now - 3_600_000L, now + 1_000L, 10);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> hotEdges = (List<Map<String, Object>>) window.get("hotEdges");
        assertTrue(hotEdges.stream().noneMatch(edge ->
                "sca-demo-mongo:27017".equals(String.valueOf(edge.get("targetService")))));
    }

    @Test
    void envFilterAlignsTopologyTracesAndCounts() {
        long now = System.currentTimeMillis();
        TraceSpan dev = span("order", "t-dev", "GET /dev", true, now - 1_000, 40);
        dev.addTag("insight.env", "dev");
        dev.setRemoteService("user");
        TraceSpan prod = span("order", "t-prod", "GET /prod", true, now - 1_000, 80);
        prod.addTag("insight.env", "prod");
        prod.setRemoteService("pay");
        TraceSpan bare = span("order", "t-bare", "GET /bare", true, now - 500, 10);
        bare.setRemoteService("stock");

        TraceSpanPersistenceService persistence = persistence(dev, prod, bare);
        assertEquals(List.of("dev", "prod"), persistence.listEnvironments());
        assertEquals(List.of("dev", "prod"), persistence.environmentsByService().get("order"));

        List<Map<String, Object>> edges = persistence.getServiceDependencies(QueryWindow.ofHours(24), "dev");
        assertEquals(1, edges.size());
        assertEquals("user", edges.get(0).get("target_service"));

        List<Map<String, Object>> traces = persistence.getRecentTraceSummaries(
                QueryWindow.ofHours(24), 20, null, "all", null, 0, null, "dev");
        assertEquals(1, traces.size());
        assertEquals("t-dev", traces.get(0).get("traceId"));

        long devSpans = persistence.getSpanCountByService(QueryWindow.ofHours(24), "dev").stream()
                .mapToLong(row -> ((Number) row.get("span_count")).longValue())
                .sum();
        assertEquals(1L, devSpans);

        assertEquals(3, persistence.getRecentTraceSummaries(24, 20, null, "all", null, 0, null).size());
        assertEquals(3, persistence.getServiceDependencies(QueryWindow.ofHours(24)).size());
    }

    @Test
    void pathPrefixFiltersRecentSummaries() {
        long now = System.currentTimeMillis();
        TraceSpanPersistenceService persistence = persistence(
                span("order", "t-order", "GET /api/orders/9", true, now - 1_000, 120),
                span("user", "t-user", "GET /api/users/1", true, now - 2_000, 80),
                span("order", "t-err", "POST /api/orders", false, now - 3_000, 900)
        );

        List<Map<String, Object>> byPath = persistence.getRecentTraceSummaries(
                24, 50, null, "all", null, 0, "/api/orders");
        assertEquals(2, byPath.size());
        assertTrue(byPath.stream().allMatch(r ->
                String.valueOf(r.get("operationName")).contains("/api/orders")));

        List<Map<String, Object>> combo = persistence.getRecentTraceSummaries(
                24, 50, "order", "error", null, 500, "/api/orders");
        assertEquals(1, combo.size());
        assertEquals("t-err", combo.get(0).get("traceId"));
    }

    private static TraceSpanPersistenceService persistence(TraceSpan... spans) {
        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store);
        persistence.saveTraceSpans(List.of(spans));
        return persistence;
    }

    private static TraceSpan span(
            String service, String traceId, String op, boolean ok, long startMs, long durationMs) {
        TraceSpan s = new TraceSpan();
        s.setServiceName(service);
        s.setTraceId(traceId);
        s.setSpanId(traceId + "-root");
        s.setParentSpanId(null);
        s.setSuccess(ok);
        s.setStatusCode(ok ? "OK" : "ERROR");
        s.setStartTime(startMs);
        s.setEndTime(startMs + durationMs);
        s.setDurationMs(durationMs);
        s.setOperationName(op);
        return s;
    }
}
