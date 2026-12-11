package io.github.iweidujiang.springinsight.storage;

/**
 * 某一分钟、某个服务、某个环境上的累计次数与耗时直方图。
 *
 * @param minuteEpochMs 分钟起点（毫秒）
 * @param serviceName    服务名
 * @param env            环境名；没有则为空串
 * @param spanCount      次数
 * @param errorCount     错误次数
 * @param durationSum    耗时合计（毫秒）
 * @param maxDuration    最大耗时（毫秒）
 * @param histogram      耗时直方图
 * @author 苏渡苇
 * @since 2026-12-11
 */
public record MinuteRollupPoint(
        long minuteEpochMs,
        String serviceName,
        String env,
        long spanCount,
        long errorCount,
        long durationSum,
        long maxDuration,
        long[] histogram
) {
}
