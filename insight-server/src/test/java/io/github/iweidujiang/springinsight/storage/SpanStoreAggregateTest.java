package io.github.iweidujiang.springinsight.storage;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.storage.impl.InMemorySpanStore;
import io.github.iweidujiang.springinsight.storage.impl.SqliteSpanStore;
import io.github.iweidujiang.springinsight.storage.service.TraceSpanPersistenceService;
import io.github.iweidujiang.springinsight.storage.spi.ServiceAggregate;
import io.github.iweidujiang.springinsight.storage.spi.SpanStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SQL / 内存聚合应与基于 snapshot 的结果一致，且大批量时不必把 Span 快照留在堆上。
 */
class SpanStoreAggregateTest {

    @TempDir
    Path tempDir;

    @Test
    void memoryAggregateMatchesSnapshotWalk() {
        InMemorySpanStore store = new InMemorySpanStore(props(100), "memory");
        store.saveAll(sample());
        assertSameAggregates(store, 0L, null);
        List<ServiceAggregate> onlyDemo = store.aggregateSnapshot(0L, "demo");
        assertEquals(1, onlyDemo.size());
        assertEquals("demo", onlyDemo.get(0).serviceName());
        assertEquals(2, onlyDemo.get(0).spanCount());
        assertEquals(1, onlyDemo.get(0).errorCount());
    }

    @Test
    void sqliteAggregateMatchesSnapshotWalk() {
        SqliteSpanStore store = sqlite(100);
        try {
            store.saveAll(sample());
            assertSameAggregates(store, 0L, null);
            ServiceAggregate demo = store.aggregateSnapshot(0L, "demo").get(0);
            assertEquals(100L, demo.maxDuration());
            assertEquals(1, demo.errorCount());
            assertTrue(demo.p95Duration() >= demo.p50Duration());
        } finally {
            store.close();
        }
    }

    @Test
    void sqliteJdbcSummaryOverBudgetKeepsFingerprint() {
        SqliteSpanStore store = sqlite(100);
        try {
            long now = System.currentTimeMillis();
            TraceSpan http = new TraceSpan();
            http.setServiceName("provider");
            http.setTraceId("t-http");
            http.setSpanId("t-http-root");
            http.setComponent("Servlet");
            http.setOperationName("GET /api");
            http.setSuccess(true);
            http.setStartTime(now - 2_000L);
            http.setDurationMs(30L);

            TraceSpan jdbc = new TraceSpan();
            jdbc.setServiceName("provider");
            jdbc.setTraceId("t-jdbc");
            jdbc.setSpanId("t-jdbc-root");
            jdbc.setComponent("JDBC");
            jdbc.setRemoteService("h2:mem:demo");
            jdbc.setOperationName("DB SELECT");
            jdbc.setSuccess(true);
            jdbc.setStartTime(now - 1_000L);
            jdbc.setDurationMs(40L);
            jdbc.setTags(Map.of("db.sql", "select 1 from orders", "db.sql_type", "SELECT"));
            store.saveAll(List.of(http, jdbc));

            InsightServerStorageProperties budget = props(100);
            budget.setSnapshotQueryMaxSpans(1);
            TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, budget);
            Map<String, Object> body = persistence.getJdbcSummary(24, null, 10);
            assertEquals(Boolean.TRUE, body.get("aggregated"));
            @SuppressWarnings("unchecked")
            Map<String, Object> kpis = (Map<String, Object>) body.get("kpis");
            assertEquals(1, ((Number) kpis.get("spanCount")).intValue());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> fingerprints = (List<Map<String, Object>>) body.get("byFingerprint");
            assertTrue(fingerprints.stream().anyMatch(row ->
                    String.valueOf(row.get("fingerprint")).toLowerCase().contains("select")));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> recent = (List<Map<String, Object>>) body.get("recent");
            assertEquals(1, recent.size());
            assertEquals("DB SELECT", recent.get(0).get("operationName"));
        } finally {
            store.close();
        }
    }

    @Test
    void sqliteMongoSummaryOverBudgetKeepsCollection() {
        SqliteSpanStore store = sqlite(100);
        try {
            long now = System.currentTimeMillis();
            TraceSpan http = new TraceSpan();
            http.setServiceName("sca-user");
            http.setTraceId("t-http");
            http.setSpanId("t-http-root");
            http.setComponent("Servlet");
            http.setOperationName("GET /user/mongo");
            http.setSuccess(true);
            http.setStartTime(now - 2_000L);
            http.setDurationMs(30L);

            TraceSpan mongo = new TraceSpan();
            mongo.setServiceName("sca-user");
            mongo.setTraceId("t-mongo");
            mongo.setSpanId("t-mongo-root");
            mongo.setComponent("MONGODB");
            mongo.setRemoteService("mongo:27017");
            mongo.setOperationName("MONGODB find notes");
            mongo.setSuccess(true);
            mongo.setStartTime(now - 1_000L);
            mongo.setDurationMs(40L);
            mongo.setTags(Map.of("db.collection", "notes", "db.operation", "find"));
            store.saveAll(List.of(http, mongo));

            InsightServerStorageProperties budget = props(100);
            budget.setSnapshotQueryMaxSpans(1);
            TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, budget);
            Map<String, Object> body = persistence.getMongoSummary(
                    io.github.iweidujiang.springinsight.storage.QueryWindow.ofHours(24), null, null);
            assertEquals(Boolean.TRUE, body.get("aggregated"));
            @SuppressWarnings("unchecked")
            Map<String, Object> kpis = (Map<String, Object>) body.get("kpis");
            assertEquals(1, ((Number) kpis.get("spanCount")).intValue());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rows = (List<Map<String, Object>>) body.get("byCollection");
            assertEquals(1, rows.size());
            assertEquals("notes", rows.get(0).get("collection"));
            assertEquals("find", rows.get(0).get("operation"));
        } finally {
            store.close();
        }
    }

    @Test
    void sqliteRedisSummaryOverBudgetKeepsCommand() {
        SqliteSpanStore store = sqlite(100);
        try {
            long now = System.currentTimeMillis();
            TraceSpan http = new TraceSpan();
            http.setServiceName("order");
            http.setTraceId("t-http");
            http.setSpanId("t-http-root");
            http.setComponent("Servlet");
            http.setOperationName("GET /order/1");
            http.setSuccess(true);
            http.setStartTime(now - 2_000L);
            http.setDurationMs(30L);

            TraceSpan redis = new TraceSpan();
            redis.setServiceName("order");
            redis.setTraceId("t-redis");
            redis.setSpanId("t-redis-root");
            redis.setComponent("REDIS");
            redis.setRemoteService("redis:6379");
            redis.setOperationName("REDIS GET");
            redis.setSuccess(true);
            redis.setStartTime(now - 1_000L);
            redis.setDurationMs(12L);
            redis.setTags(Map.of("redis.command", "GET", "redis.key", "order:1"));
            store.saveAll(List.of(http, redis));

            InsightServerStorageProperties budget = props(100);
            budget.setSnapshotQueryMaxSpans(1);
            TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, budget);
            Map<String, Object> body = persistence.getRedisSummary(24, null, 10);
            assertEquals(Boolean.TRUE, body.get("aggregated"));
            @SuppressWarnings("unchecked")
            Map<String, Object> kpis = (Map<String, Object>) body.get("kpis");
            assertEquals(1, ((Number) kpis.get("spanCount")).intValue());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> commands = (List<Map<String, Object>>) body.get("byCommand");
            assertTrue(commands.stream().anyMatch(row -> "GET".equals(row.get("command"))));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> recent = (List<Map<String, Object>>) body.get("recent");
            assertEquals(1, recent.size());
            assertEquals("order:1", recent.get(0).get("key"));
        } finally {
            store.close();
        }
    }

    @Test
    void sqliteRedisSummaryOverBudgetKeepsReactiveWithSync() {
        SqliteSpanStore store = sqlite(100);
        try {
            long now = System.currentTimeMillis();
            TraceSpan syncGet = new TraceSpan();
            syncGet.setServiceName("order");
            syncGet.setTraceId("t-sync");
            syncGet.setSpanId("t-sync-root");
            syncGet.setComponent("REDIS");
            syncGet.setRemoteService("redis:6379");
            syncGet.setOperationName("REDIS GET");
            syncGet.setSuccess(true);
            syncGet.setStartTime(now - 1_000L);
            syncGet.setDurationMs(4L);
            syncGet.setTags(Map.of("redis.command", "GET", "redis.key", "order:1"));

            TraceSpan reactiveGet = new TraceSpan();
            reactiveGet.setServiceName("order");
            reactiveGet.setTraceId("t-reactive");
            reactiveGet.setSpanId("t-reactive-root");
            reactiveGet.setComponent("REDIS");
            reactiveGet.setRemoteService("redis:6379");
            reactiveGet.setOperationName("REDIS GET");
            reactiveGet.setSuccess(true);
            reactiveGet.setStartTime(now - 400L);
            reactiveGet.setDurationMs(6L);
            reactiveGet.setTags(Map.of("redis.command", "GET", "redis.key", "order:1:reactive"));
            store.saveAll(List.of(syncGet, reactiveGet));

            InsightServerStorageProperties budget = props(100);
            budget.setSnapshotQueryMaxSpans(1);
            TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, budget);
            Map<String, Object> body = persistence.getRedisSummary(24, null, 10);
            assertEquals(Boolean.TRUE, body.get("aggregated"));
            @SuppressWarnings("unchecked")
            Map<String, Object> kpis = (Map<String, Object>) body.get("kpis");
            assertEquals(2, ((Number) kpis.get("spanCount")).intValue());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> commands = (List<Map<String, Object>>) body.get("byCommand");
            assertEquals(1, commands.size());
            assertEquals("GET", commands.get(0).get("command"));
            assertEquals(2, ((Number) commands.get(0).get("callCount")).intValue());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> recent = (List<Map<String, Object>>) body.get("recent");
            assertEquals(2, recent.size());
            assertTrue(recent.stream().anyMatch(row -> "order:1".equals(row.get("key"))));
            assertTrue(recent.stream().anyMatch(row -> "order:1:reactive".equals(row.get("key"))));
        } finally {
            store.close();
        }
    }

    @Test
    void sqliteMessagingSummaryOverBudgetKeepsRabbitAndKafkaApart() {
        SqliteSpanStore store = sqlite(100);
        try {
            long now = System.currentTimeMillis();
            TraceSpan http = new TraceSpan();
            http.setServiceName("order");
            http.setTraceId("t-http");
            http.setSpanId("t-http-root");
            http.setComponent("Servlet");
            http.setOperationName("GET /order/1");
            http.setSuccess(true);
            http.setStartTime(now - 2_000L);
            http.setDurationMs(30L);

            TraceSpan rabbit = new TraceSpan();
            rabbit.setServiceName("order");
            rabbit.setTraceId("t-rabbit");
            rabbit.setSpanId("t-rabbit-root");
            rabbit.setComponent("RABBITMQ");
            rabbit.setRemoteService("orders");
            rabbit.setOperationName("RABBIT PRODUCE orders");
            rabbit.setSuccess(true);
            rabbit.setStartTime(now - 1_000L);
            rabbit.setDurationMs(20L);
            rabbit.setTags(Map.of(
                    "messaging.operation", "publish",
                    "messaging.destination", "orders",
                    "messaging.rabbitmq.routing_key", "order.created"));

            TraceSpan kafka = new TraceSpan();
            kafka.setServiceName("user");
            kafka.setTraceId("t-kafka");
            kafka.setSpanId("t-kafka-root");
            kafka.setComponent("KAFKA");
            kafka.setRemoteService("orders");
            kafka.setOperationName("KAFKA CONSUME orders");
            kafka.setSuccess(false);
            kafka.setStartTime(now - 400L);
            kafka.setDurationMs(15L);
            kafka.setTags(Map.of(
                    "messaging.operation", "process",
                    "messaging.destination", "orders"));
            store.saveAll(List.of(http, rabbit, kafka));

            InsightServerStorageProperties budget = props(100);
            budget.setSnapshotQueryMaxSpans(1);
            TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, budget);
            Map<String, Object> body = persistence.getMessagingSummary(24, null, 10);
            assertEquals(Boolean.TRUE, body.get("aggregated"));
            @SuppressWarnings("unchecked")
            Map<String, Object> kpis = (Map<String, Object>) body.get("kpis");
            assertEquals(2, ((Number) kpis.get("spanCount")).intValue());
            assertEquals(1, ((Number) kpis.get("errorCount")).intValue());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> destinations = (List<Map<String, Object>>) body.get("byDestination");
            assertTrue(destinations.stream().anyMatch(row ->
                    "rabbitmq".equals(row.get("system")) && "orders".equals(row.get("destination"))));
            assertTrue(destinations.stream().anyMatch(row ->
                    "kafka".equals(row.get("system")) && "orders".equals(row.get("destination"))));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> recent = (List<Map<String, Object>>) body.get("recent");
            assertEquals(2, recent.size());
            assertEquals("order.created", recent.stream()
                    .filter(row -> "rabbitmq".equals(row.get("system")))
                    .findFirst()
                    .orElseThrow()
                    .get("routingKey"));
        } finally {
            store.close();
        }
    }

    @Test
    void sqliteServiceDetailOverBudgetKeepsKpisAndDependency() {
        SqliteSpanStore store = sqlite(100);
        try {
            long now = System.currentTimeMillis();
            TraceSpan fast = new TraceSpan();
            fast.setServiceName("sca-order");
            fast.setTraceId("t1");
            fast.setSpanId("t1-root");
            fast.setOperationName("GET /order/ping");
            fast.setSuccess(true);
            fast.setStartTime(now - 1_000L);
            fast.setDurationMs(20L);

            TraceSpan err = new TraceSpan();
            err.setServiceName("sca-order");
            err.setTraceId("t3");
            err.setSpanId("t3-root");
            err.setOperationName("GET /order/create");
            err.setSuccess(false);
            err.setStatusCode("ERROR");
            err.setRemoteService("sca-product");
            err.setStartTime(now - 3_000L);
            err.setDurationMs(800L);

            TraceSpan other = new TraceSpan();
            other.setServiceName("sca-user");
            other.setTraceId("t4");
            other.setSpanId("t4-root");
            other.setOperationName("GET /user/score/1");
            other.setSuccess(true);
            other.setStartTime(now - 500L);
            other.setDurationMs(40L);

            TraceSpan jdbc = new TraceSpan();
            jdbc.setServiceName("sca-user");
            jdbc.setTraceId("t-jdbc");
            jdbc.setSpanId("t-jdbc-client");
            jdbc.setComponent("JDBC");
            jdbc.setOperationName("DB CALL");
            jdbc.setRemoteService("h2:mem:sca_user_demo");
            jdbc.setSuccess(true);
            jdbc.setStartTime(now - 400L);
            jdbc.setDurationMs(30L);
            store.saveAll(List.of(fast, err, other, jdbc));

            InsightServerStorageProperties budget = props(100);
            budget.setSnapshotQueryMaxSpans(1);
            TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, budget);
            Map<String, Object> body = persistence.getServiceDetailSummary("sca-order", 24, 10, 5);
            assertEquals(Boolean.TRUE, body.get("aggregated"));
            assertEquals(false, body.get("external"));
            @SuppressWarnings("unchecked")
            Map<String, Object> kpis = (Map<String, Object>) body.get("kpis");
            assertEquals(2, ((Number) kpis.get("span_count")).intValue());
            assertEquals(1, ((Number) kpis.get("error_count")).intValue());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> slowOps = (List<Map<String, Object>>) body.get("slowOperations");
            assertEquals("GET /order/create", slowOps.get(0).get("operationName"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> outbound = (List<Map<String, Object>>) body.get("outbound");
            assertEquals(1, outbound.size());
            assertEquals("sca-product", outbound.get(0).get("target_service"));

            Map<String, Object> external = persistence.getServiceDetailSummary("h2:mem:sca_user_demo", 24, 10, 5);
            assertEquals(true, external.get("external"));
            @SuppressWarnings("unchecked")
            Map<String, Object> externalKpis = (Map<String, Object>) external.get("kpis");
            assertEquals(1, ((Number) externalKpis.get("span_count")).intValue());
        } finally {
            store.close();
        }
    }

    @Test
    void sqliteLastActivityOverBudgetKeepsNewestStart() {
        SqliteSpanStore store = sqlite(100);
        try {
            long now = System.currentTimeMillis();
            TraceSpan older = new TraceSpan();
            older.setServiceName("sca-order");
            older.setTraceId("t-old");
            older.setSpanId("t-old-root");
            older.setOperationName("GET /order/1");
            older.setSuccess(true);
            older.setStartTime(now - 5_000L);
            older.setDurationMs(20L);

            TraceSpan newer = new TraceSpan();
            newer.setServiceName("sca-order");
            newer.setTraceId("t-new");
            newer.setSpanId("t-new-root");
            newer.setOperationName("GET /order/2");
            newer.setSuccess(true);
            newer.setStartTime(now - 800L);
            newer.setDurationMs(30L);

            TraceSpan user = new TraceSpan();
            user.setServiceName("sca-user");
            user.setTraceId("t-user");
            user.setSpanId("t-user-root");
            user.setOperationName("GET /user/1");
            user.setSuccess(true);
            user.setStartTime(now - 2_000L);
            user.setDurationMs(15L);
            store.saveAll(List.of(older, newer, user));

            InsightServerStorageProperties budget = props(100);
            budget.setSnapshotQueryMaxSpans(1);
            TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store, budget);
            Map<String, Long> last = persistence.getLastActivityEpochMsByService();
            assertEquals(now - 800L, last.get("sca-order"));
            assertEquals(now - 2_000L, last.get("sca-user"));
        } finally {
            store.close();
        }
    }

    @Test
    void sqliteAggregateRetainsFarLessThanSnapshot() {
        int count = 50_000;
        SqliteSpanStore store = sqlite(count + 10);
        try {
            List<TraceSpan> batch = new ArrayList<>(count);
            long start = System.currentTimeMillis() - 60_000;
            for (int i = 0; i < count; i++) {
                TraceSpan span = new TraceSpan();
                span.setTraceId("t" + (i % 1000));
                span.setSpanId("s" + i);
                span.setServiceName("svc-" + (i % 8));
                span.setStartTime(start + i);
                span.setDurationMs(10L + (i % 400));
                span.setSuccess(i % 17 != 0);
                batch.add(span);
            }
            store.saveAll(batch);

            long baseline = heapAfterGc();
            List<TraceSpan> snapshot = store.snapshot();
            assertEquals(count, snapshot.size());
            long snapshotExtra = heapAfterGc() - baseline;
            snapshot = null;
            heapAfterGc();

            List<ServiceAggregate> aggregated = store.aggregateSnapshot(0L, null);
            long aggregateExtra = Math.max(0L, heapAfterGc() - baseline);
            assertEquals(8, aggregated.size());
            long total = aggregated.stream().mapToLong(ServiceAggregate::spanCount).sum();
            assertEquals(count, total);
            assertTrue(snapshotExtra > 8L * 1024 * 1024,
                    "snapshot should retain a large copy, extra=" + snapshotExtra);
            assertTrue(aggregateExtra * 5 < snapshotExtra,
                    "aggregate extra " + aggregateExtra + " should stay well below snapshot extra " + snapshotExtra);
        } finally {
            store.close();
        }
    }

    private static void assertSameAggregates(SpanStore store, long since, String service) {
        List<ServiceAggregate> fromStore = store.aggregateSnapshot(since, service);
        List<ServiceAggregate> fromSnapshot = walk(store.snapshot(), since, service);
        assertEquals(fromSnapshot.size(), fromStore.size());
        for (int i = 0; i < fromStore.size(); i++) {
            ServiceAggregate expected = fromSnapshot.get(i);
            ServiceAggregate actual = fromStore.get(i);
            assertEquals(expected.serviceName(), actual.serviceName());
            assertEquals(expected.spanCount(), actual.spanCount());
            assertEquals(expected.errorCount(), actual.errorCount());
            assertEquals(expected.avgDuration(), actual.avgDuration(), 0.01);
            assertEquals(expected.maxDuration(), actual.maxDuration());
            assertEquals(expected.p50Duration(), actual.p50Duration());
            assertEquals(expected.p95Duration(), actual.p95Duration());
        }
    }

    /**
     * 对照：先 snapshot 再在内存里按服务汇总。分位数算法与存储实现相同。
     */
    private static List<ServiceAggregate> walk(List<TraceSpan> spans, long since, String service) {
        return io.github.iweidujiang.springinsight.storage.impl.ServiceAggregateCalculator.fromSpans(spans, since, service);
    }

    private static List<TraceSpan> sample() {
        TraceSpan slow = span("demo", "a", 100, false);
        TraceSpan fast = span("demo", "b", 40, true);
        TraceSpan other = span("pay", "c", 20, true);
        return List.of(slow, fast, other);
    }

    private static TraceSpan span(String service, String spanId, long duration, boolean success) {
        TraceSpan span = new TraceSpan();
        span.setTraceId("trace-1");
        span.setSpanId(spanId);
        span.setServiceName(service);
        span.setStartTime(System.currentTimeMillis());
        span.setDurationMs(duration);
        span.setSuccess(success);
        if (!success) {
            span.setStatusCode("ERROR");
        }
        return span;
    }

    private SqliteSpanStore sqlite(int maxSpans) {
        InsightServerStorageProperties properties = props(maxSpans);
        properties.setMode("sqlite");
        properties.getSqlite().setPath(tempDir.resolve("agg-" + maxSpans + ".db").toString());
        return new SqliteSpanStore(properties, new ObjectMapper());
    }

    private static InsightServerStorageProperties props(int maxSpans) {
        InsightServerStorageProperties properties = new InsightServerStorageProperties();
        properties.setMaxSpans(maxSpans);
        return properties;
    }

    private static long heapAfterGc() {
        for (int i = 0; i < 4; i++) {
            System.gc();
        }
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }
}
