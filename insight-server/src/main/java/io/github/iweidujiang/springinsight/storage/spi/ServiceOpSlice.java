package io.github.iweidujiang.springinsight.storage.spi;

/**
 * 服务详情汇总时用的一行，只带操作名、耗时和是否失败。
 *
 * @param operationName 操作名；可空
 * @param durationMs    耗时（毫秒）
 * @param error         是否失败
 * @author 苏渡苇
 * @since 2026-12-14
 */
public record ServiceOpSlice(
        String operationName,
        long durationMs,
        boolean error
) {
}
