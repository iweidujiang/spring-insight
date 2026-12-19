package io.github.iweidujiang.springinsight.storage.spi;

/**
 * 数据库页汇总文档库时用的一行，只带集合、动作、次数和耗时需要的字段。
 *
 * @param traceId       链路编号
 * @param spanId        调用编号
 * @param serviceName   执行文档库操作的服务
 * @param operationName 操作名
 * @param remoteService 文档库实例；可能为空
 * @param startTime     开始时间（毫秒）
 * @param durationMs    耗时（毫秒）
 * @param error         是否失败
 * @param slow          是否慢查询
 * @param success       成功标记；未知时为 null
 * @param statusCode    状态码
 * @param errorCode     错误码
 * @param collection    集合名；没有则为空
 * @param operation     动作，例如 find、insertOne
 * @author 苏渡苇
 * @since 2026-12-19
 */
public record MongoSpanSlice(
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
        String collection,
        String operation
) {
}
