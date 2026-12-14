package io.github.iweidujiang.springinsight.storage.spi;

/**
 * 消息页汇总时用的一行，只带次数、耗时和样例需要的字段。
 *
 * @param traceId        链路编号
 * @param spanId         调用编号
 * @param serviceName    执行消息操作的服务
 * @param operationName  操作名
 * @param remoteService  远端；可能为空
 * @param component      组件名，用来区分 Rabbit 与 Kafka
 * @param startTime      开始时间（毫秒）
 * @param durationMs     耗时（毫秒）
 * @param error          是否失败
 * @param slow           是否慢调用
 * @param success        成功标记；未知时为 null
 * @param statusCode     状态码
 * @param errorCode      错误码
 * @param operationTag   上报的操作；没有则从操作名推断
 * @param destinationTag 上报的目的地；没有则用远端
 * @param routingKey     Rabbit 路由键
 * @author 苏渡苇
 * @since 2026-12-14
 */
public record MessagingSpanSlice(
        String traceId,
        String spanId,
        String serviceName,
        String operationName,
        String remoteService,
        String component,
        long startTime,
        long durationMs,
        boolean error,
        boolean slow,
        Boolean success,
        String statusCode,
        String errorCode,
        String operationTag,
        String destinationTag,
        String routingKey
) {
}
