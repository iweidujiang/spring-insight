package io.github.iweidujiang.springinsight.storage;

import io.github.iweidujiang.springinsight.agent.model.TraceSpan;

/**
 * 链路上报的环境名，存在 Span 标签 {@code insight.env}。空字符串表示不按环境过滤。
 *
 * @author 苏渡苇
 * @since 2026-12-10
 */
public final class SpanEnv {

    /** 上报写入的标签名。 */
    public static final String TAG = "insight.env";

    private static final int MAX_LEN = 64;

    private SpanEnv() {
    }

    /**
     * 去掉首尾空白；超长截断。空白视为未指定。
     *
     * @param raw 原始环境名
     * @return 规范化后的环境名，可能为空串
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        return trimmed.length() <= MAX_LEN ? trimmed : trimmed.substring(0, MAX_LEN);
    }

    /**
     * @param span Span；可为 null
     * @return 该 Span 的环境名；没有则为空串
     */
    public static String of(TraceSpan span) {
        if (span == null || span.getTags() == null) {
            return "";
        }
        return normalize(span.getTags().get(TAG));
    }

    /**
     * @param span Span
     * @param env  要匹配的环境；空白表示全部放行
     * @return 是否计入这次查询
     */
    public static boolean matches(TraceSpan span, String env) {
        String wanted = normalize(env);
        if (wanted.isEmpty()) {
            return true;
        }
        return wanted.equals(of(span));
    }
}
