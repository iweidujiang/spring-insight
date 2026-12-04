package io.github.iweidujiang.springinsight.storage.service;

import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettings;

import java.util.regex.Pattern;

/**
 * 控制台预览与导出共用的 SQL / Redis key / 消息目的地打码。
 *
 * @author 苏渡苇
 * @since 2026-12-04
 */
public final class SpanPreviewRedactor {

    private static final Pattern SQL_QUOTED = Pattern.compile("'(?:''|[^'])*'|\"(?:\\\\\"|[^\"])*\"");
    private static final Pattern SQL_NUMBER = Pattern.compile("\\b\\d+(?:\\.\\d+)?\\b");

    private SpanPreviewRedactor() {
    }

    /**
     * 按设置打码；设置为空时用默认（SQL 与 Redis 打码，目的地保留）。
     *
     * @param settings 可空
     * @return 非空策略
     */
    public static InsightRuntimeSettings.RedactionSettings policyOrDefault(
            InsightRuntimeSettings.RedactionSettings settings) {
        if (settings != null) {
            return settings;
        }
        return new InsightRuntimeSettings.RedactionSettings();
    }

    /**
     * SQL 预览：引号字面量与数字换成 {@code ?}。
     *
     * @param sql  原文
     * @param mask 是否打码
     * @return 预览文本
     */
    public static String sql(String sql, boolean mask) {
        if (sql == null || sql.isBlank() || !mask) {
            return sql == null ? "" : sql;
        }
        String quoted = SQL_QUOTED.matcher(sql).replaceAll("?");
        return SQL_NUMBER.matcher(quoted).replaceAll("?");
    }

    /**
     * Redis key：保留首尾各 1 个字符。
     *
     * @param key  原文
     * @param mask 是否打码
     * @return 预览文本
     */
    public static String redisKey(String key, boolean mask) {
        if (key == null || key.isEmpty() || !mask) {
            return key == null ? "" : key;
        }
        if (key.length() <= 2) {
            return "**";
        }
        return key.charAt(0) + "***" + key.charAt(key.length() - 1);
    }

    /**
     * 消息目的地：只保留第一段，其余换成 {@code ***}。
     *
     * @param destination 原文
     * @param mask        是否打码
     * @return 预览文本
     */
    public static String destination(String destination, boolean mask) {
        if (destination == null || destination.isEmpty() || !mask) {
            return destination == null ? "" : destination;
        }
        int dot = destination.indexOf('.');
        if (dot <= 0) {
            return destination.length() <= 2 ? "**" : destination.charAt(0) + "***";
        }
        return destination.substring(0, dot) + ".***";
    }
}
