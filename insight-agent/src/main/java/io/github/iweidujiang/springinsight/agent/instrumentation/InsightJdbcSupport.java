package io.github.iweidujiang.springinsight.agent.instrumentation;

import io.github.iweidujiang.springinsight.agent.autoconfigure.InsightProperties;
import io.github.iweidujiang.springinsight.agent.context.RemoteServiceResolver;
import io.github.iweidujiang.springinsight.agent.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import org.springframework.util.StringUtils;

import java.sql.SQLException;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * JDBC CLIENT Span 辅助：SQL 类型、截断、慢阈值、上报（不压入 Trace 栈）。
 *
 * @since 2026-10-11
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
public final class InsightJdbcSupport {

    private static final int SQL_MAX_LEN = 512;
    private static final Pattern SQL_TYPE_PATTERN = Pattern.compile(
            "^(SELECT|INSERT|UPDATE|DELETE|EXECUTE|CALL|MERGE|CREATE|ALTER|DROP|TRUNCATE|"
                    + "GRANT|REVOKE|COMMIT|ROLLBACK|SAVEPOINT|LOCK|UNLOCK)\\b",
            Pattern.CASE_INSENSITIVE);

    private InsightJdbcSupport() {
    }

    /**
     * @param sql 原始 SQL
     * @return 大写语句类型；无法识别时为 {@code UNKNOWN}
     */
    public static String sqlType(String sql) {
        if (!StringUtils.hasText(sql)) {
            return "UNKNOWN";
        }
        Matcher matcher = SQL_TYPE_PATTERN.matcher(sql.trim());
        if (matcher.find()) {
            return matcher.group(1).toUpperCase();
        }
        return "UNKNOWN";
    }

    /**
     * @param sql 原始 SQL
     * @return 截断后的 SQL（空白折叠为单空格）
     */
    public static String truncateSql(String sql) {
        if (sql == null) {
            return "";
        }
        String compact = sql.replaceAll("\\s+", " ").trim();
        if (compact.length() <= SQL_MAX_LEN) {
            return compact;
        }
        return compact.substring(0, SQL_MAX_LEN) + "…";
    }

    /**
     * @param properties 配置
     * @param durationMs 耗时
     * @param error      是否异常结束
     * @return 是否应上报
     */
    public static boolean shouldReport(InsightProperties properties, long durationMs, boolean error) {
        if (error) {
            return true;
        }
        long threshold = properties.getJdbcSlowThresholdMs();
        if (threshold <= 0L) {
            return true;
        }
        return durationMs >= threshold;
    }

    /**
     * 从 JDBC URL 解析拓扑用 {@code remoteService}（短逻辑名，避免整段 URL / 本机 IP 落成节点）。
     * <ul>
     *   <li>{@code jdbc:h2:mem:demo;…} → {@code h2:mem:demo}</li>
     *   <li>{@code jdbc:mysql://orders-db:3306/app} → {@code orders-db:3306}</li>
     *   <li>{@code jdbc:mysql://127.0.0.1:3306/app} → {@code mysql:app}</li>
     * </ul>
     *
     * @param jdbcUrl 连接 URL，可为 null
     * @return remoteService；无法识别时为空串
     */
    public static String resolveRemoteFromUrl(String jdbcUrl) {
        if (!StringUtils.hasText(jdbcUrl)) {
            return "";
        }
        String url = jdbcUrl.trim();
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("jdbc:")) {
            return shorten(url, 64);
        }

        // jdbc:h2:mem:name[;…]
        if (lower.startsWith("jdbc:h2:mem:")) {
            String name = firstSegment(url.substring("jdbc:h2:mem:".length()), ";?");
            return StringUtils.hasText(name) ? "h2:mem:" + name : "h2:mem";
        }
        // jdbc:h2:file:path 或 jdbc:h2:~/test
        if (lower.startsWith("jdbc:h2:")) {
            String rest = url.substring("jdbc:h2:".length());
            String path = firstSegment(rest, ";?");
            String leaf = lastPathLeaf(path);
            return StringUtils.hasText(leaf) ? "h2:" + leaf : "h2";
        }
        if (lower.startsWith("jdbc:sqlite:")) {
            String path = firstSegment(url.substring("jdbc:sqlite:".length()), ";?");
            String leaf = lastPathLeaf(path);
            return StringUtils.hasText(leaf) ? "sqlite:" + leaf : "sqlite";
        }

        int scheme = url.indexOf("://");
        if (scheme < 0) {
            // jdbc:subprotocol:… 无 authority
            String afterJdbc = url.substring(5);
            int colon = afterJdbc.indexOf(':');
            String sub = colon > 0 ? afterJdbc.substring(0, colon) : afterJdbc;
            return StringUtils.hasText(sub) ? sub.toLowerCase(Locale.ROOT) : "";
        }

        String subProtocol = url.substring(5, scheme).toLowerCase(Locale.ROOT);
        String authorityAndPath = url.substring(scheme + 3);
        int at = authorityAndPath.lastIndexOf('@');
        if (at >= 0) {
            authorityAndPath = authorityAndPath.substring(at + 1);
        }
        String hostPort = firstSegment(authorityAndPath, "/?");
        String dbName = "";
        int slash = authorityAndPath.indexOf('/');
        if (slash >= 0) {
            dbName = firstSegment(authorityAndPath.substring(slash + 1), "?;");
        }
        String host = hostPort;
        int colon = hostPort.indexOf(':');
        if (colon > 0 && hostPort.indexOf(':', colon + 1) < 0 && !hostPort.startsWith("[")) {
            host = hostPort.substring(0, colon);
        }
        if (RemoteServiceResolver.isIpOrLocalhost(host)) {
            if (StringUtils.hasText(dbName)) {
                return subProtocol + ":" + dbName;
            }
            return subProtocol;
        }
        if (StringUtils.hasText(hostPort)) {
            return hostPort;
        }
        if (StringUtils.hasText(dbName)) {
            return subProtocol + ":" + dbName;
        }
        return subProtocol;
    }

    private static String firstSegment(String raw, String delimiters) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        for (int i = 0; i < s.length(); i++) {
            if (delimiters.indexOf(s.charAt(i)) >= 0) {
                return s.substring(0, i).trim();
            }
        }
        return s;
    }

    private static String lastPathLeaf(String path) {
        if (!StringUtils.hasText(path)) {
            return "";
        }
        String p = path.replace('\\', '/');
        int slash = p.lastIndexOf('/');
        String leaf = slash >= 0 ? p.substring(slash + 1) : p;
        if (leaf.startsWith("~")) {
            leaf = leaf.substring(1);
        }
        return leaf;
    }

    private static String shorten(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /**
     * 执行 JDBC 调用并按需上报 CLIENT Span（无父 Span 时直接执行、不上报）。
     *
     * @param sql      SQL 文本（可空）
     * @param remote   可选 remoteService（逻辑库名 / host，勿传整段 JDBC URL）
     * @param props    配置
     * @param listener 上报
     * @param action   实际 JDBC 调用
     * @param <T>      返回类型
     * @return 调用结果
     * @throws Exception 透传 SQLException 等
     */
    public static <T> T traceExecute(String sql,
                                     String remote,
                                     InsightProperties props,
                                     SpanReportingListener listener,
                                     SqlCallable<T> action) throws Exception {
        if (props == null || !props.isEnabled() || !props.isJdbcTracingEnabled()) {
            return action.call();
        }
        Optional<TraceSpan> parentOpt = TraceContext.currentSpan();
        if (parentOpt.isEmpty()) {
            return action.call();
        }

        TraceSpan parent = parentOpt.get();
        String type = sqlType(sql);
        String truncated = truncateSql(sql);
        TraceSpan span = new TraceSpan(parent.getTraceId(), parent.getSpanId());
        span.setSampled(parent.isSampled());
        span.setSpanKind("CLIENT");
        span.setComponent("JDBC");
        span.setOperationName("DB " + type);
        if (StringUtils.hasText(remote)) {
            span.setRemoteService(remote);
            int colon = remote.indexOf(':');
            if (colon > 0) {
                span.addTag("db.system", remote.substring(0, colon));
            }
        }
        if (StringUtils.hasText(truncated)) {
            span.setRemoteEndpoint(truncated.length() > 120 ? truncated.substring(0, 120) + "…" : truncated);
            span.addTag("db.sql", truncated);
        }
        span.addTag("db.sql_type", type);
        String mapperId = InsightStatementNames.currentId();
        if (StringUtils.hasText(mapperId)) {
            String mapper = InsightStatementNames.shortName(mapperId);
            if (StringUtils.hasText(mapper)) {
                span.addTag("db.mapper", mapper);
            }
            if (!mapperId.equals(mapper)) {
                span.addTag("db.mapper.id", mapperId);
            }
        }

        long start = System.currentTimeMillis();
        try {
            T result = action.call();
            long duration = Math.max(0L, System.currentTimeMillis() - start);
            if (!shouldReport(props, duration, false)) {
                return result;
            }
            if (duration >= props.getJdbcSlowThresholdMs() && props.getJdbcSlowThresholdMs() > 0L) {
                span.addTag("db.slow", "true");
            }
            span.finish();
            // finish() 用自身 startTime；此处手动对齐耗时（new TraceSpan 已设 start）
            report(listener, span);
            return result;
        } catch (SQLException e) {
            span.finish("SQL_ERROR", e.getMessage());
            report(listener, span);
            throw e;
        } catch (Exception e) {
            span.finish("DB_ERROR", e.getMessage());
            report(listener, span);
            throw e;
        }
    }

    private static void report(SpanReportingListener listener, TraceSpan span) {
        if (listener != null && span != null) {
            // 未采样的成功 Span 由监听器丢弃；错误是否仍上报也在监听器按配置决定。
            listener.reportSpan(TraceSpan.snapshot(span));
        }
    }

    /**
     * 可抛受检异常的 JDBC 调用。
     *
     * @param <T> 返回类型
     */
    @FunctionalInterface
    public interface SqlCallable<T> {
        /**
         * @return 调用结果
         * @throws Exception JDBC 或业务异常
         */
        T call() throws Exception;
    }
}
