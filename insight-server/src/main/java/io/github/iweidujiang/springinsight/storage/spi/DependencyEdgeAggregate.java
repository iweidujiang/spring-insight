package io.github.iweidujiang.springinsight.storage.spi;

/**
 * 服务依赖边聚合（拓扑 / 热边）。耗时单位为毫秒。
 *
 * @param sourceService       调用方服务名；空串表示未填
 * @param targetService       远端服务 / 消息目的地
 * @param callCount           调用次数
 * @param durationSumMs       耗时合计
 * @param lastStartMs         最近一次 Span 开始时间（毫秒）；无则 0
 * @param component           代表性组件（如 RABBITMQ）；可空
 * @param messagingOperation  消息操作（publish / process）；可空
 * @author 苏渡苇
 * @since 2026-11-30
 */
public record DependencyEdgeAggregate(
        String sourceService,
        String targetService,
        long callCount,
        long durationSumMs,
        long lastStartMs,
        String component,
        String messagingOperation
) {
}
