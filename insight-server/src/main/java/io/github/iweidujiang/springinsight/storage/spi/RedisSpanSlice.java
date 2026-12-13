package io.github.iweidujiang.springinsight.storage.spi;

/**
 * 缓存页汇总时用的一行，只带次数、耗时和样例需要的字段。
 *
 * @param traceId       链路编号
 * @param spanId        调用编号
 * @param serviceName   执行命令的服务
 * @param operationName 操作名
 * @param remoteService 实例；可能为空
 * @param startTime     开始时间（毫秒）
 * @param durationMs    耗时（毫秒）
 * @param error         是否失败
 * @param slow          是否慢命令
 * @param success       成功标记；未知时为 null
 * @param statusCode    状态码
 * @param errorCode     错误码
 * @param commandTag    上报的命令名；没有则从操作名推断
 * @param redisKey      键预览
 * @author 苏渡苇
 * @since 2026-12-13
 */
public record RedisSpanSlice(
        String traceId,
        String spanId,
        String serviceName,
        String operationName,
        String remoteService,
        long startTime,
        long durationMs,
        boolean error,
        boolean slow,
        Boolean success,
        String statusCode,
        String errorCode,
        String commandTag,
        String redisKey
) {
}
