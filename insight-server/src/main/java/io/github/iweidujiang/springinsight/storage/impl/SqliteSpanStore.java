package io.github.iweidujiang.springinsight.storage.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.storage.MinuteLatencyHistogram;
import io.github.iweidujiang.springinsight.storage.MinuteRollupPoint;
import io.github.iweidujiang.springinsight.storage.SpanEnv;
import io.github.iweidujiang.springinsight.storage.spi.DependencyEdgeAggregate;
import io.github.iweidujiang.springinsight.storage.spi.JdbcSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.MongoSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.MessagingSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.ServiceOpSlice;
import io.github.iweidujiang.springinsight.storage.spi.RedisSpanSlice;
import io.github.iweidujiang.springinsight.storage.spi.ServiceAggregate;
import io.github.iweidujiang.springinsight.storage.spi.SpanStore;
import io.github.iweidujiang.springinsight.storage.spi.TraceSummary;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * sqlite 模式：JSON 行存 + 索引，重启可恢复。
 *
 * @since 2026-09-13
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
@Slf4j
public class SqliteSpanStore implements SpanStore {

    private final InsightServerStorageProperties properties;
    private final ObjectMapper objectMapper;
    private final Connection connection;
    private final Object lock = new Object();
    /** 因上限/时间裁剪累计丢弃条数 */
    private final AtomicLong evictedTotal = new AtomicLong();

    /**
     * @param properties   存储配置
     * @param objectMapper 序列化 Span
     */
    public SqliteSpanStore(InsightServerStorageProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        try {
            Path dbPath = Path.of(properties.getSqlite().getPath()).toAbsolutePath().normalize();
            Path parent = dbPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            // 确保驱动已加载
            Class.forName("org.sqlite.JDBC");
            this.connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
            initSchema();
            log.info("[存储] 模式=sqlite，路径={}，maxSpans={}，当前 {} 条",
                    dbPath, properties.getMaxSpans(), size());
        } catch (Exception e) {
            throw new IllegalStateException("初始化 SQLite 存储失败: " + e.getMessage(), e);
        }
    }

    private void initSchema() throws SQLException {
        try (Statement st = connection.createStatement()) {
            st.execute("""
                    CREATE TABLE IF NOT EXISTS spans (
                      id INTEGER PRIMARY KEY AUTOINCREMENT,
                      trace_id TEXT NOT NULL,
                      span_id TEXT NOT NULL,
                      service_name TEXT,
                      start_time INTEGER NOT NULL DEFAULT 0,
                      payload TEXT NOT NULL,
                      error INTEGER NOT NULL DEFAULT 0,
                      component TEXT,
                      duration_ms INTEGER NOT NULL DEFAULT 0,
                      remote_service TEXT,
                      messaging_operation TEXT,
                      env TEXT
                    )
                    """);
            addColumnIfMissing(st, "ALTER TABLE spans ADD COLUMN error INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(st, "ALTER TABLE spans ADD COLUMN component TEXT");
            addColumnIfMissing(st, "ALTER TABLE spans ADD COLUMN duration_ms INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(st, "ALTER TABLE spans ADD COLUMN remote_service TEXT");
            addColumnIfMissing(st, "ALTER TABLE spans ADD COLUMN messaging_operation TEXT");
            addColumnIfMissing(st, "ALTER TABLE spans ADD COLUMN env TEXT");
            st.execute("CREATE INDEX IF NOT EXISTS idx_spans_trace ON spans(trace_id)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_spans_start ON spans(start_time)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_spans_service ON spans(service_name)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_span_start_service ON spans(start_time, service_name)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_span_start_error ON spans(start_time, error)");
            st.execute("CREATE INDEX IF NOT EXISTS idx_span_start_component ON spans(start_time, component)");
            st.execute("""
                    CREATE TABLE IF NOT EXISTS service_minute_rollup (
                      minute_ms INTEGER NOT NULL,
                      service_name TEXT NOT NULL,
                      env TEXT NOT NULL DEFAULT '',
                      span_count INTEGER NOT NULL,
                      error_count INTEGER NOT NULL,
                      duration_sum INTEGER NOT NULL,
                      max_duration INTEGER NOT NULL,
                      hist TEXT NOT NULL,
                      PRIMARY KEY (minute_ms, service_name, env)
                    )
                    """);
            st.execute("CREATE INDEX IF NOT EXISTS idx_span_remote ON spans(remote_service)");
            // 旧行补齐远端列，便于聚合下推覆盖历史数据
            try {
                st.execute("""
                        UPDATE spans
                        SET remote_service = json_extract(payload, '$.remoteService')
                        WHERE (remote_service IS NULL OR remote_service = '')
                          AND json_extract(payload, '$.remoteService') IS NOT NULL
                        """);
            } catch (SQLException e) {
                log.debug("[存储] sqlite 回填 remote_service 跳过: {}", e.getMessage());
            }
            try {
                st.execute("""
                        UPDATE spans
                        SET env = json_extract(payload, '$.tags."insight.env"')
                        WHERE (env IS NULL OR env = '')
                          AND json_extract(payload, '$.tags."insight.env"') IS NOT NULL
                        """);
            } catch (SQLException e) {
                log.debug("[存储] sqlite 回填 env 跳过: {}", e.getMessage());
            }
            try {
                st.execute("""
                        UPDATE spans
                        SET component = json_extract(payload, '$.component')
                        WHERE (component IS NULL OR component = '')
                          AND json_extract(payload, '$.component') IS NOT NULL
                        """);
            } catch (SQLException e) {
                log.debug("[存储] sqlite 回填 component 跳过: {}", e.getMessage());
            }
        }
    }

    /**
     * 已有库的建表语句不会补列；重复添加时忽略。
     */
    private static void addColumnIfMissing(Statement st, String ddl) throws SQLException {
        try {
            st.execute(ddl);
        } catch (SQLException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
            if (!msg.contains("duplicate column")) {
                throw e;
            }
        }
    }

    @Override
    public String mode() {
        return "sqlite";
    }

    @Override
    public int saveAll(List<TraceSpan> spans) {
        if (spans == null || spans.isEmpty()) {
            return 0;
        }
        synchronized (lock) {
            int added = 0;
            try {
                connection.setAutoCommit(false);
                String sql = """
                        INSERT INTO spans(trace_id, span_id, service_name, start_time, payload, error, component,
                                          duration_ms, remote_service, messaging_operation, env)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?)
                        """;
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    for (TraceSpan span : spans) {
                        if (span == null || span.getTraceId() == null || span.getSpanId() == null) {
                            continue;
                        }
                        TraceSpan copy = TraceSpan.snapshot(span);
                        ps.setString(1, copy.getTraceId());
                        ps.setString(2, copy.getSpanId());
                        ps.setString(3, copy.getServiceName());
                        ps.setLong(4, n(copy.getStartTime()));
                        ps.setString(5, objectMapper.writeValueAsString(copy));
                        ps.setInt(6, ServiceAggregateCalculator.isError(copy) ? 1 : 0);
                        ps.setString(7, copy.getComponent());
                        ps.setLong(8, ServiceAggregateCalculator.durationOf(copy));
                        ps.setString(9, blankToNull(copy.getRemoteService()));
                        String msgOp = DependencyEdgeCalculator.messagingOperation(copy);
                        ps.setString(10, msgOp.isEmpty() ? null : msgOp);
                        String env = SpanEnv.of(copy);
                        ps.setString(11, env.isEmpty() ? null : env);
                        ps.addBatch();
                        added++;
                    }
                    ps.executeBatch();
                }
                connection.commit();
                evictByCount();
                return added;
            } catch (Exception e) {
                try {
                    connection.rollback();
                } catch (SQLException ignored) {
                    // ignore
                }
                throw new IllegalStateException("SQLite 写入失败: " + e.getMessage(), e);
            } finally {
                try {
                    connection.setAutoCommit(true);
                } catch (SQLException ignored) {
                    // ignore
                }
            }
        }
    }

    @Override
    public int enforceMaxCount() {
        synchronized (lock) {
            try {
                return evictByCount();
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 按条数裁剪失败: " + e.getMessage(), e);
            }
        }
    }

    private int evictByCount() throws SQLException {
        int max = Math.max(1, properties.getMaxSpans());
        int current = sizeUnlocked();
        if (current <= max) {
            return 0;
        }
        int overflow = current - max;
        try (PreparedStatement ps = connection.prepareStatement(
                "DELETE FROM spans WHERE id IN (SELECT id FROM spans ORDER BY start_time ASC, id ASC LIMIT ?)")) {
            ps.setInt(1, overflow);
            int deleted = ps.executeUpdate();
            if (deleted > 0) {
                evictedTotal.addAndGet(deleted);
            }
            return deleted;
        }
    }

    @Override
    public List<TraceSpan> findByTraceId(String traceId) {
        synchronized (lock) {
            List<TraceSpan> out = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT payload FROM spans WHERE trace_id = ? ORDER BY start_time ASC")) {
                ps.setString(1, traceId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(readPayload(rs.getString(1)));
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException("SQLite 查询失败: " + e.getMessage(), e);
            }
            return out;
        }
    }

    @Override
    public List<TraceSpan> findRecent(int lastHours, int limit) {
        long since = sinceEpochMillis(lastHours);
        int max = Math.max(1, limit);
        synchronized (lock) {
            List<TraceSpan> out = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT payload FROM spans WHERE start_time >= ? ORDER BY start_time DESC LIMIT ?")) {
                ps.setLong(1, since);
                ps.setInt(2, max);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(readPayload(rs.getString(1)));
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException("SQLite 查询失败: " + e.getMessage(), e);
            }
            return out;
        }
    }

    @Override
    public List<TraceSpan> findByService(String serviceName, int limit) {
        int max = Math.max(1, limit);
        synchronized (lock) {
            List<TraceSpan> out = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT payload FROM spans WHERE service_name = ? ORDER BY start_time DESC LIMIT ?")) {
                ps.setString(1, serviceName);
                ps.setInt(2, max);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(readPayload(rs.getString(1)));
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException("SQLite 查询失败: " + e.getMessage(), e);
            }
            return out;
        }
    }

    @Override
    public List<TraceSpan> snapshot() {
        synchronized (lock) {
            List<TraceSpan> out = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery("SELECT payload FROM spans ORDER BY start_time ASC, id ASC")) {
                while (rs.next()) {
                    out.add(readPayload(rs.getString(1)));
                }
            } catch (Exception e) {
                throw new IllegalStateException("SQLite snapshot 失败: " + e.getMessage(), e);
            }
            return out;
        }
    }

    /**
     * 只读 JDBC 行上的汇总字段，不把整行 JSON 反序列化成 Span。
     */
    @Override
    public void visitJdbcSpans(long fromInclusiveMs, long toExclusiveMs, String service, String env,
                               Consumer<JdbcSpanSlice> consumer) {
        if (consumer == null) {
            return;
        }
        String filter = service == null ? "" : service.trim();
        String wanted = SpanEnv.normalize(env);
        long sinceEpoch = Math.max(0L, fromInclusiveMs);
        String upperBound = toExclusiveMs > 0L ? " AND start_time < ? " : "";
        String serviceClause = filter.isEmpty() ? "" : " AND service_name = ? ";
        String envClause = wanted.isEmpty() ? "" : " AND env = ? ";
        String sql = """
                SELECT trace_id, span_id, service_name,
                       json_extract(payload, '$.operationName'),
                       remote_service, start_time, duration_ms, error,
                       json_extract(payload, '$.success'),
                       json_extract(payload, '$.statusCode'),
                       json_extract(payload, '$.errorCode'),
                       json_extract(payload, '$.tags."db.sql"'),
                       json_extract(payload, '$.tags."db.sql_type"'),
                       json_extract(payload, '$.tags."db.slow"')
                FROM spans
                WHERE UPPER(TRIM(COALESCE(component, ''))) = 'JDBC'
                  AND start_time >= ?
                """ + upperBound + serviceClause + envClause;
        synchronized (lock) {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                int idx = 1;
                ps.setLong(idx++, sinceEpoch);
                if (toExclusiveMs > 0L) {
                    ps.setLong(idx++, toExclusiveMs);
                }
                if (!filter.isEmpty()) {
                    ps.setString(idx++, filter);
                }
                if (!wanted.isEmpty()) {
                    ps.setString(idx, wanted);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        consumer.accept(new JdbcSpanSlice(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getString(5),
                                rs.getLong(6),
                                rs.getLong(7),
                                rs.getInt(8) != 0,
                                "true".equalsIgnoreCase(rs.getString(14)),
                                readJsonBoolean(rs.getString(9)),
                                rs.getString(10),
                                rs.getString(11),
                                rs.getString(12),
                                rs.getString(13)));
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite JDBC 汇总失败: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 只读文档库行上的汇总字段，不把整行 JSON 反序列化成 Span。
     */
    @Override
    public void visitMongoSpans(long fromInclusiveMs, long toExclusiveMs, String service, String env,
                                Consumer<MongoSpanSlice> consumer) {
        if (consumer == null) {
            return;
        }
        String filter = service == null ? "" : service.trim();
        String wanted = SpanEnv.normalize(env);
        long sinceEpoch = Math.max(0L, fromInclusiveMs);
        String upperBound = toExclusiveMs > 0L ? " AND start_time < ? " : "";
        String serviceClause = filter.isEmpty() ? "" : " AND service_name = ? ";
        String envClause = wanted.isEmpty() ? "" : " AND env = ? ";
        String sql = """
                SELECT trace_id, span_id, service_name,
                       json_extract(payload, '$.operationName'),
                       remote_service, start_time, duration_ms, error,
                       json_extract(payload, '$.success'),
                       json_extract(payload, '$.statusCode'),
                       json_extract(payload, '$.errorCode'),
                       json_extract(payload, '$.tags."db.collection"'),
                       json_extract(payload, '$.tags."db.operation"'),
                       json_extract(payload, '$.tags."db.slow"')
                FROM spans
                WHERE UPPER(TRIM(COALESCE(component, ''))) = 'MONGODB'
                  AND start_time >= ?
                """ + upperBound + serviceClause + envClause;
        synchronized (lock) {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                int idx = 1;
                ps.setLong(idx++, sinceEpoch);
                if (toExclusiveMs > 0L) {
                    ps.setLong(idx++, toExclusiveMs);
                }
                if (!filter.isEmpty()) {
                    ps.setString(idx++, filter);
                }
                if (!wanted.isEmpty()) {
                    ps.setString(idx, wanted);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        consumer.accept(new MongoSpanSlice(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getString(5),
                                rs.getLong(6),
                                rs.getLong(7),
                                rs.getInt(8) != 0,
                                "true".equalsIgnoreCase(rs.getString(14)),
                                readJsonBoolean(rs.getString(9)),
                                rs.getString(10),
                                rs.getString(11),
                                rs.getString(12),
                                rs.getString(13)));
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 文档库汇总失败: " + e.getMessage(), e);
            }
        }
    }

    /**
     * SQLite 取出的 JSON 布尔：true/1 为真，false/0 为假，空为未知。
     *
     * @param raw json_extract 的文本
     * @return 成功标记
     */
    private static Boolean readJsonBoolean(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if ("1".equals(raw) || "true".equalsIgnoreCase(raw)) {
            return Boolean.TRUE;
        }
        if ("0".equals(raw) || "false".equalsIgnoreCase(raw)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * 只读 Redis 行上的汇总字段，不把整行 JSON 反序列化成 Span。
     */
    @Override
    public void visitRedisSpans(long fromInclusiveMs, long toExclusiveMs, String service, String env,
                                Consumer<RedisSpanSlice> consumer) {
        if (consumer == null) {
            return;
        }
        String filter = service == null ? "" : service.trim();
        String wanted = SpanEnv.normalize(env);
        long sinceEpoch = Math.max(0L, fromInclusiveMs);
        String upperBound = toExclusiveMs > 0L ? " AND start_time < ? " : "";
        String serviceClause = filter.isEmpty() ? "" : " AND service_name = ? ";
        String envClause = wanted.isEmpty() ? "" : " AND env = ? ";
        String sql = """
                SELECT trace_id, span_id, service_name,
                       json_extract(payload, '$.operationName'),
                       remote_service, start_time, duration_ms, error,
                       json_extract(payload, '$.success'),
                       json_extract(payload, '$.statusCode'),
                       json_extract(payload, '$.errorCode'),
                       json_extract(payload, '$.tags."redis.command"'),
                       json_extract(payload, '$.tags."redis.key"'),
                       json_extract(payload, '$.tags."redis.slow"')
                FROM spans
                WHERE UPPER(TRIM(COALESCE(component, ''))) = 'REDIS'
                  AND start_time >= ?
                """ + upperBound + serviceClause + envClause;
        synchronized (lock) {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                int idx = 1;
                ps.setLong(idx++, sinceEpoch);
                if (toExclusiveMs > 0L) {
                    ps.setLong(idx++, toExclusiveMs);
                }
                if (!filter.isEmpty()) {
                    ps.setString(idx++, filter);
                }
                if (!wanted.isEmpty()) {
                    ps.setString(idx, wanted);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        consumer.accept(new RedisSpanSlice(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getString(5),
                                rs.getLong(6),
                                rs.getLong(7),
                                rs.getInt(8) != 0,
                                "true".equalsIgnoreCase(rs.getString(14)),
                                readJsonBoolean(rs.getString(9)),
                                rs.getString(10),
                                rs.getString(11),
                                rs.getString(12),
                                rs.getString(13)));
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite Redis 汇总失败: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 只读 Rabbit 与 Kafka 行上的汇总字段，不把整行 JSON 反序列化成 Span。
     */
    @Override
    public void visitMessagingSpans(long fromInclusiveMs, long toExclusiveMs, String service, String env,
                                    Consumer<MessagingSpanSlice> consumer) {
        if (consumer == null) {
            return;
        }
        String filter = service == null ? "" : service.trim();
        String wanted = SpanEnv.normalize(env);
        long sinceEpoch = Math.max(0L, fromInclusiveMs);
        String upperBound = toExclusiveMs > 0L ? " AND start_time < ? " : "";
        String serviceClause = filter.isEmpty() ? "" : " AND service_name = ? ";
        String envClause = wanted.isEmpty() ? "" : " AND env = ? ";
        String sql = """
                SELECT trace_id, span_id, service_name,
                       json_extract(payload, '$.operationName'),
                       remote_service, component, start_time, duration_ms, error,
                       json_extract(payload, '$.success'),
                       json_extract(payload, '$.statusCode'),
                       json_extract(payload, '$.errorCode'),
                       json_extract(payload, '$.tags."messaging.operation"'),
                       json_extract(payload, '$.tags."messaging.destination"'),
                       json_extract(payload, '$.tags."messaging.rabbitmq.routing_key"'),
                       json_extract(payload, '$.tags."messaging.rabbitmq.slow"'),
                       json_extract(payload, '$.tags."messaging.kafka.slow"')
                FROM spans
                WHERE UPPER(TRIM(COALESCE(component, ''))) IN ('RABBITMQ', 'KAFKA')
                  AND start_time >= ?
                """ + upperBound + serviceClause + envClause;
        synchronized (lock) {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                int idx = 1;
                ps.setLong(idx++, sinceEpoch);
                if (toExclusiveMs > 0L) {
                    ps.setLong(idx++, toExclusiveMs);
                }
                if (!filter.isEmpty()) {
                    ps.setString(idx++, filter);
                }
                if (!wanted.isEmpty()) {
                    ps.setString(idx, wanted);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        boolean slow = "true".equalsIgnoreCase(rs.getString(16))
                                || "true".equalsIgnoreCase(rs.getString(17));
                        consumer.accept(new MessagingSpanSlice(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getString(4),
                                rs.getString(5),
                                rs.getString(6),
                                rs.getLong(7),
                                rs.getLong(8),
                                rs.getInt(9) != 0,
                                slow,
                                readJsonBoolean(rs.getString(10)),
                                rs.getString(11),
                                rs.getString(12),
                                rs.getString(13),
                                rs.getString(14),
                                rs.getString(15)));
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 消息汇总失败: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 只读某个服务（或指向它的调用）上的操作名、耗时和是否失败，不把整行 JSON 反序列化成 Span。
     */
    @Override
    public void visitServiceOps(long fromInclusiveMs, long toExclusiveMs, String serviceName,
                                boolean matchRemote, Consumer<ServiceOpSlice> consumer) {
        if (consumer == null) {
            return;
        }
        String filter = serviceName == null ? "" : serviceName.trim();
        if (filter.isEmpty()) {
            return;
        }
        long sinceEpoch = Math.max(0L, fromInclusiveMs);
        String upperBound = toExclusiveMs > 0L ? " AND start_time < ? " : "";
        String nameColumn = matchRemote ? "remote_service" : "service_name";
        String sql = """
                SELECT json_extract(payload, '$.operationName'), duration_ms, error
                FROM spans
                WHERE start_time >= ?
                """ + upperBound + " AND " + nameColumn + " = ? ";
        synchronized (lock) {
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                int idx = 1;
                ps.setLong(idx++, sinceEpoch);
                if (toExclusiveMs > 0L) {
                    ps.setLong(idx++, toExclusiveMs);
                }
                ps.setString(idx, filter);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        consumer.accept(new ServiceOpSlice(
                                rs.getString(1),
                                rs.getLong(2),
                                rs.getInt(3) != 0));
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 服务详情汇总失败: " + e.getMessage(), e);
            }
        }
    }

    /**
     * 按服务取最晚开始时间，只读分组结果，不把整行 JSON 反序列化成 Span。
     */
    @Override
    public Map<String, Long> lastActivityEpochMsByService() {
        String sql = """
                SELECT service_name, MAX(start_time)
                FROM spans
                WHERE service_name IS NOT NULL AND TRIM(service_name) != ''
                  AND start_time > 0
                GROUP BY service_name
                """;
        Map<String, Long> last = new LinkedHashMap<>();
        synchronized (lock) {
            try (PreparedStatement ps = connection.prepareStatement(sql);
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    long start = rs.getLong(2);
                    if (name == null || name.isBlank() || start <= 0L) {
                        continue;
                    }
                    last.put(name, start);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 最近上报汇总失败: " + e.getMessage(), e);
            }
        }
        return last;
    }

    @Override
    public List<ServiceAggregate> aggregateSnapshot(long sinceEpoch, String service) {
        return aggregateSnapshot(Math.max(0L, sinceEpoch), 0L, service, null);
    }

    @Override
    public List<ServiceAggregate> aggregateSnapshot(long fromInclusiveMs, long toExclusiveMs,
                                                    String service, String env) {
        String filter = service == null ? "" : service.trim();
        String wanted = SpanEnv.normalize(env);
        long sinceEpoch = Math.max(0L, fromInclusiveMs);
        String upperBound = toExclusiveMs > 0L ? " AND start_time < ? " : "";
        String envClause = wanted.isEmpty() ? "" : " AND env = ? ";
        synchronized (lock) {
            Map<String, long[]> stats = new LinkedHashMap<>();
            String summarySql = """
                    SELECT COALESCE(service_name, ''),
                           COUNT(*),
                           SUM(CASE WHEN error != 0 THEN 1 ELSE 0 END),
                           COALESCE(SUM(duration_ms), 0),
                           COALESCE(MAX(duration_ms), 0)
                    FROM spans
                    WHERE start_time >= ?
                    """ + upperBound + (filter.isEmpty() ? "" : " AND service_name = ? ") + envClause + """
                    GROUP BY COALESCE(service_name, '')
                    """;
            try (PreparedStatement ps = connection.prepareStatement(summarySql)) {
                int idx = 1;
                ps.setLong(idx++, sinceEpoch);
                if (toExclusiveMs > 0L) {
                    ps.setLong(idx++, toExclusiveMs);
                }
                if (!filter.isEmpty()) {
                    ps.setString(idx++, filter);
                }
                if (!wanted.isEmpty()) {
                    ps.setString(idx, wanted);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        stats.put(rs.getString(1), new long[]{
                                rs.getLong(2),
                                rs.getLong(3),
                                rs.getLong(4),
                                rs.getLong(5)
                        });
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 聚合失败: " + e.getMessage(), e);
            }

            Map<String, List<Long>> durations = new LinkedHashMap<>();
            String durationSql = """
                    SELECT COALESCE(service_name, ''), duration_ms
                    FROM spans
                    WHERE start_time >= ?
                    """ + upperBound + (filter.isEmpty() ? "" : " AND service_name = ? ") + envClause + """
                    ORDER BY 1, duration_ms
                    """;
            try (PreparedStatement ps = connection.prepareStatement(durationSql)) {
                int idx = 1;
                ps.setLong(idx++, sinceEpoch);
                if (toExclusiveMs > 0L) {
                    ps.setLong(idx++, toExclusiveMs);
                }
                if (!filter.isEmpty()) {
                    ps.setString(idx++, filter);
                }
                if (!wanted.isEmpty()) {
                    ps.setString(idx, wanted);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        durations.computeIfAbsent(rs.getString(1), key -> new ArrayList<>()).add(rs.getLong(2));
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 分位数查询失败: " + e.getMessage(), e);
            }

            List<ServiceAggregate> rows = new ArrayList<>();
            for (Map.Entry<String, long[]> entry : stats.entrySet()) {
                long[] row = entry.getValue();
                long count = row[0];
                double avg = count == 0 ? 0.0 : Math.round((row[2] / (double) count) * 100.0) / 100.0;
                List<Long> sorted = durations.getOrDefault(entry.getKey(), List.of());
                rows.add(new ServiceAggregate(
                        entry.getKey(),
                        count,
                        row[1],
                        avg,
                        row[3],
                        ServiceAggregateCalculator.percentile(sorted, 0.50),
                        ServiceAggregateCalculator.percentile(sorted, 0.95)));
            }
            rows.sort(java.util.Comparator.comparing(ServiceAggregate::serviceName));
            return rows;
        }
    }

    @Override
    public List<DependencyEdgeAggregate> aggregateDependencies(long fromInclusiveMs, long toExclusiveMs, String env) {
        long sinceEpoch = Math.max(0L, fromInclusiveMs);
        String wanted = SpanEnv.normalize(env);
        String upperBound = toExclusiveMs > 0L ? " AND start_time < ? " : "";
        String envClause = wanted.isEmpty() ? "" : " AND env = ? ";
        synchronized (lock) {
            String sql = """
                    SELECT COALESCE(service_name, ''),
                           COALESCE(remote_service, ''),
                           COUNT(*),
                           COALESCE(SUM(duration_ms), 0),
                           COALESCE(MAX(start_time), 0),
                           MAX(component),
                           MAX(messaging_operation),
                           COALESCE(SUM(error), 0)
                    FROM spans
                    WHERE remote_service IS NOT NULL AND remote_service != ''
                      AND start_time >= ?
                    """ + upperBound + envClause + """
                    GROUP BY COALESCE(service_name, ''), COALESCE(remote_service, '')
                    """;
            List<DependencyEdgeAggregate> out = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                int idx = 1;
                ps.setLong(idx++, sinceEpoch);
                if (toExclusiveMs > 0L) {
                    ps.setLong(idx++, toExclusiveMs);
                }
                if (!wanted.isEmpty()) {
                    ps.setString(idx, wanted);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long cnt = rs.getLong(3);
                        if (cnt <= 0) {
                            continue;
                        }
                        out.add(new DependencyEdgeAggregate(
                                rs.getString(1),
                                rs.getString(2),
                                cnt,
                                rs.getLong(4),
                                rs.getLong(5),
                                rs.getString(6),
                                rs.getString(7),
                                rs.getLong(8)));
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 依赖边聚合失败: " + e.getMessage(), e);
            }
            return out;
        }
    }

    @Override
    public List<TraceSpan> snapshotErrors(long fromInclusiveMs, long toExclusiveMs, String env) {
        long sinceEpoch = Math.max(0L, fromInclusiveMs);
        String wanted = SpanEnv.normalize(env);
        String upperBound = toExclusiveMs > 0L ? " AND start_time < ? " : "";
        String envClause = wanted.isEmpty() ? "" : " AND env = ? ";
        synchronized (lock) {
            String sql = """
                    SELECT payload FROM spans
                    WHERE error != 0 AND start_time >= ?
                    """ + upperBound + envClause + """
                    ORDER BY start_time ASC, id ASC
                    """;
            List<TraceSpan> out = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                int idx = 1;
                ps.setLong(idx++, sinceEpoch);
                if (toExclusiveMs > 0L) {
                    ps.setLong(idx++, toExclusiveMs);
                }
                if (!wanted.isEmpty()) {
                    ps.setString(idx, wanted);
                }
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        out.add(readPayload(rs.getString(1)));
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException("SQLite 错误 Span 快照失败: " + e.getMessage(), e);
            }
            return out;
        }
    }

    @Override
    public Map<String, List<String>> environmentsByService() {
        synchronized (lock) {
            Map<String, List<String>> out = new LinkedHashMap<>();
            String sql = """
                    SELECT COALESCE(service_name, ''), env
                    FROM spans
                    WHERE service_name IS NOT NULL AND service_name != ''
                      AND env IS NOT NULL AND env != ''
                    GROUP BY COALESCE(service_name, ''), env
                    ORDER BY 1, 2
                    """;
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    String service = rs.getString(1);
                    String env = rs.getString(2);
                    if (service == null || service.isBlank() || env == null || env.isBlank()) {
                        continue;
                    }
                    out.computeIfAbsent(service, key -> new ArrayList<>()).add(env);
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 读取服务环境失败: " + e.getMessage(), e);
            }
            return out;
        }
    }

    @Override
    public List<String> listEnvironments() {
        synchronized (lock) {
            List<String> out = new ArrayList<>();
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(
                         "SELECT DISTINCT env FROM spans WHERE env IS NOT NULL AND env != '' ORDER BY env")) {
                while (rs.next()) {
                    String env = rs.getString(1);
                    if (env != null && !env.isBlank()) {
                        out.add(env);
                    }
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 读取环境名失败: " + e.getMessage(), e);
            }
            return out;
        }
    }

    @Override
    public List<TraceSummary> listTraces(long sinceEpoch, String service, String status, String query,
                                          long minDurationMs, String pathPrefix, int offset, int limit,
                                          String sort, String env) {
        String wanted = SpanEnv.normalize(env);
        if (needsPayloadFilter(query, pathPrefix)) {
            List<TraceSpan> all = snapshot();
            List<TraceSummary> collected = TraceSummaryCalculator.collect(
                    all, sinceEpoch, service, status, query, minDurationMs, pathPrefix);
            return TraceSummaryCalculator.page(
                    keepTracesInEnv(collected, all, sinceEpoch, wanted), offset, limit, sort);
        }
        synchronized (lock) {
            List<TraceSummary> page = queryTracePage(
                    sinceEpoch, service, status, minDurationMs, offset, limit, sort, wanted);
            return enrichRoots(page);
        }
    }

    @Override
    public long countTraces(long sinceEpoch, String service, String status, String query,
                            long minDurationMs, String pathPrefix, String env) {
        String wanted = SpanEnv.normalize(env);
        if (needsPayloadFilter(query, pathPrefix)) {
            List<TraceSpan> all = snapshot();
            List<TraceSummary> collected = TraceSummaryCalculator.collect(
                    all, sinceEpoch, service, status, query, minDurationMs, pathPrefix);
            return keepTracesInEnv(collected, all, sinceEpoch, wanted).size();
        }
        synchronized (lock) {
            String filter = service == null ? "" : service.trim();
            String sql = "SELECT COUNT(*) FROM (" + groupedTraceSql(filter, status, wanted) + ") grouped";
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                bindTraceFilter(ps, sinceEpoch, minDurationMs, filter, wanted);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong(1) : 0L;
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 链路计数失败: " + e.getMessage(), e);
            }
        }
    }

    private List<TraceSummary> queryTracePage(long sinceEpoch, String service, String status,
                                               long minDurationMs, int offset, int limit, String sort, String env) {
        String filter = service == null ? "" : service.trim();
        String wanted = SpanEnv.normalize(env);
        int off = Math.max(0, offset);
        int lim = Math.min(2000, Math.max(1, limit));
        String sql = "SELECT trace_id, start_time, duration_ms, span_count, service_count, has_error FROM ("
                + groupedTraceSql(filter, status, wanted) + ") grouped ORDER BY " + orderBy(sort) + " LIMIT ? OFFSET ?";
        List<TraceSummary> rows = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            int next = bindTraceFilter(ps, sinceEpoch, minDurationMs, filter, wanted);
            ps.setInt(next, lim);
            ps.setInt(next + 1, off);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    boolean error = rs.getInt(6) != 0;
                    rows.add(new TraceSummary(
                            rs.getString(1),
                            "",
                            "(unknown)",
                            rs.getLong(2),
                            Math.max(0L, rs.getLong(3)),
                            rs.getInt(4),
                            rs.getInt(5),
                            error,
                            error ? "ERROR" : "OK"));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite 链路分页失败: " + e.getMessage(), e);
        }
        return rows;
    }

    /**
     * 分组子查询。外层可再套排序、分页或计数。
     */
    private static String groupedTraceSql(String service, String status, String env) {
        String serviceClause = service == null || service.isEmpty()
                ? ""
                : " AND SUM(CASE WHEN service_name = ? OR json_extract(payload, '$.remoteService') = ? THEN 1 ELSE 0 END) > 0 ";
        String statusClause = switch (status == null ? "all" : status.trim().toLowerCase()) {
            case "error" -> " AND MAX(error) != 0 ";
            case "ok" -> " AND MAX(error) = 0 ";
            default -> "";
        };
        String envClause = env == null || env.isEmpty()
                ? ""
                : " AND SUM(CASE WHEN env = ? THEN 1 ELSE 0 END) > 0 ";
        return """
                SELECT trace_id,
                       MIN(start_time) AS start_time,
                       MAX(start_time + duration_ms) - MIN(start_time) AS duration_ms,
                       COUNT(*) AS span_count,
                       COUNT(DISTINCT CASE WHEN service_name IS NOT NULL AND service_name != '' THEN service_name END) AS service_count,
                       MAX(error) AS has_error
                FROM spans
                WHERE start_time >= ?
                GROUP BY trace_id
                HAVING (MAX(start_time + duration_ms) - MIN(start_time)) >= ?
                """ + serviceClause + statusClause + envClause;
    }

    private static int bindTraceFilter(PreparedStatement ps, long sinceEpoch, long minDurationMs,
                                       String service, String env) throws SQLException {
        ps.setLong(1, Math.max(0L, sinceEpoch));
        ps.setLong(2, Math.max(0L, minDurationMs));
        int next = 3;
        if (service != null && !service.isEmpty()) {
            ps.setString(next++, service);
            ps.setString(next++, service);
        }
        if (env != null && !env.isEmpty()) {
            ps.setString(next++, env);
        }
        return next;
    }

    /**
     * 指定环境时只保留该环境出现过的链路；摘要数字仍是整条链路。
     */
    private static List<TraceSummary> keepTracesInEnv(List<TraceSummary> rows, List<TraceSpan> spans,
                                                      long sinceEpoch, String env) {
        if (env == null || env.isEmpty() || rows == null || rows.isEmpty()) {
            return rows;
        }
        long since = Math.max(0L, sinceEpoch);
        Set<String> ids = new HashSet<>();
        if (spans != null) {
            for (TraceSpan span : spans) {
                if (span == null || span.getTraceId() == null || span.getStartTime() == null) {
                    continue;
                }
                if (span.getStartTime() < since) {
                    continue;
                }
                if (env.equals(SpanEnv.of(span))) {
                    ids.add(span.getTraceId());
                }
            }
        }
        List<TraceSummary> out = new ArrayList<>();
        for (TraceSummary row : rows) {
            if (row != null && ids.contains(row.traceId())) {
                out.add(row);
            }
        }
        return out;
    }

    private static String orderBy(String sort) {
        return switch (TraceSummaryCalculator.normalizeSort(sort)) {
            case "time_asc" -> "start_time ASC, trace_id ASC";
            case "duration_desc" -> "duration_ms DESC, trace_id ASC";
            case "duration_asc" -> "duration_ms ASC, trace_id ASC";
            default -> "start_time DESC, trace_id ASC";
        };
    }

    private List<TraceSummary> enrichRoots(List<TraceSummary> page) {
        if (page.isEmpty()) {
            return page;
        }
        Map<String, List<TraceSpan>> spansByTrace = new LinkedHashMap<>();
        StringBuilder sql = new StringBuilder("SELECT payload FROM spans WHERE trace_id IN (");
        for (int i = 0; i < page.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append('?');
        }
        sql.append(')');
        try (PreparedStatement ps = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < page.size(); i++) {
                ps.setString(i + 1, page.get(i).traceId());
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    TraceSpan span = readPayload(rs.getString(1));
                    spansByTrace.computeIfAbsent(span.getTraceId(), key -> new ArrayList<>()).add(span);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("SQLite 读取链路根 Span 失败: " + e.getMessage(), e);
        }
        List<TraceSummary> enriched = new ArrayList<>(page.size());
        for (TraceSummary row : page) {
            TraceSpan root = TraceSummaryCalculator.pickRoot(spansByTrace.get(row.traceId()));
            String operation = root != null && root.getOperationName() != null && !root.getOperationName().isBlank()
                    ? root.getOperationName() : "(unknown)";
            String serviceName = root != null && root.getServiceName() != null ? root.getServiceName() : "";
            enriched.add(new TraceSummary(
                    row.traceId(),
                    serviceName,
                    operation,
                    row.startTime(),
                    row.durationMs(),
                    row.spanCount(),
                    row.serviceCount(),
                    row.hasError(),
                    row.statusCode()));
        }
        return enriched;
    }

    private static boolean needsPayloadFilter(String query, String pathPrefix) {
        return (query != null && !query.isBlank()) || (pathPrefix != null && !pathPrefix.isBlank());
    }

    @Override
    public int size() {
        synchronized (lock) {
            return sizeUnlocked();
        }
    }

    @Override
    public long evictedCount() {
        return evictedTotal.get();
    }

    private int sizeUnlocked() {
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM spans")) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite count 失败: " + e.getMessage(), e);
        }
    }

    @Override
    public int purgeOlderThan(long cutoffEpochMs) {
        synchronized (lock) {
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM spans WHERE start_time < ?")) {
                ps.setLong(1, cutoffEpochMs);
                int deleted = ps.executeUpdate();
                if (deleted > 0) {
                    evictedTotal.addAndGet(deleted);
                }
                return deleted;
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite purge 失败: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public int clearAll() {
        synchronized (lock) {
            try (Statement st = connection.createStatement()) {
                int deleted = st.executeUpdate("DELETE FROM spans");
                if (deleted > 0) {
                    evictedTotal.addAndGet(deleted);
                }
                return deleted;
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite clearAll 失败: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public void saveMinuteRollup(MinuteRollupPoint point) {
        if (point == null || point.serviceName() == null || point.serviceName().isBlank()) {
            return;
        }
        synchronized (lock) {
            String sql = """
                    INSERT INTO service_minute_rollup (
                      minute_ms, service_name, env, span_count, error_count, duration_sum, max_duration, hist
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(minute_ms, service_name, env) DO UPDATE SET
                      span_count = excluded.span_count,
                      error_count = excluded.error_count,
                      duration_sum = excluded.duration_sum,
                      max_duration = excluded.max_duration,
                      hist = excluded.hist
                    """;
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setLong(1, point.minuteEpochMs());
                ps.setString(2, point.serviceName());
                ps.setString(3, point.env() == null ? "" : point.env());
                ps.setLong(4, point.spanCount());
                ps.setLong(5, point.errorCount());
                ps.setLong(6, point.durationSum());
                ps.setLong(7, point.maxDuration());
                ps.setString(8, MinuteLatencyHistogram.encode(point.histogram()));
                ps.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 写入分钟汇总失败: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public List<MinuteRollupPoint> loadMinuteRollups() {
        synchronized (lock) {
            List<MinuteRollupPoint> out = new ArrayList<>();
            String sql = """
                    SELECT minute_ms, service_name, env, span_count, error_count, duration_sum, max_duration, hist
                    FROM service_minute_rollup
                    """;
            try (Statement st = connection.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    String service = rs.getString(2);
                    if (service == null || service.isBlank()) {
                        continue;
                    }
                    out.add(new MinuteRollupPoint(
                            rs.getLong(1),
                            service,
                            rs.getString(3) == null ? "" : rs.getString(3),
                            rs.getLong(4),
                            rs.getLong(5),
                            rs.getLong(6),
                            rs.getLong(7),
                            MinuteLatencyHistogram.decode(rs.getString(8))));
                }
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 读取分钟汇总失败: " + e.getMessage(), e);
            }
            return out;
        }
    }

    @Override
    public int purgeMinuteRollupsOlderThan(long cutoffEpochMs) {
        synchronized (lock) {
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM service_minute_rollup WHERE minute_ms < ?")) {
                ps.setLong(1, cutoffEpochMs);
                return ps.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 清理分钟汇总失败: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public void clearMinuteRollups() {
        synchronized (lock) {
            try (Statement st = connection.createStatement()) {
                st.executeUpdate("DELETE FROM service_minute_rollup");
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 清空分钟汇总失败: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public int purgeMinuteRollupsByService(String serviceName) {
        if (serviceName == null || serviceName.isBlank()) {
            return 0;
        }
        synchronized (lock) {
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM service_minute_rollup WHERE service_name = ?")) {
                ps.setString(1, serviceName);
                return ps.executeUpdate();
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite 按服务清理分钟汇总失败: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public int purgeByService(String serviceName) {
        if (serviceName == null || serviceName.isBlank()) {
            return 0;
        }
        synchronized (lock) {
            try (PreparedStatement ps = connection.prepareStatement(
                    "DELETE FROM spans WHERE service_name = ?")) {
                ps.setString(1, serviceName);
                int deleted = ps.executeUpdate();
                if (deleted > 0) {
                    evictedTotal.addAndGet(deleted);
                }
                return deleted;
            } catch (SQLException e) {
                throw new IllegalStateException("SQLite purgeByService 失败: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            try {
                if (!connection.isClosed()) {
                    connection.close();
                }
            } catch (SQLException e) {
                log.warn("[存储] 关闭 SQLite 连接失败: {}", e.getMessage());
            }
        }
    }

    private TraceSpan readPayload(String json) throws Exception {
        TraceSpan span = objectMapper.readValue(json, TraceSpan.class);
        return TraceSpan.snapshot(span);
    }

    private static long sinceEpochMillis(int lastHours) {
        if (lastHours <= 0) {
            return 0L;
        }
        return Instant.now().minus(lastHours, ChronoUnit.HOURS).toEpochMilli();
    }

    private static String blankToNull(String v) {
        if (v == null) {
            return null;
        }
        String t = v.trim();
        return t.isEmpty() ? null : t;
    }

    private static long n(Long v) {
        return v != null ? v : 0L;
    }

}
