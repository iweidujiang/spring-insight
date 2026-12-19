package io.github.iweidujiang.springinsight.storage.spi;

import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.storage.MinuteRollupPoint;
import org.springframework.lang.Nullable;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Span 存储 SPI：写入与原始读取；聚合查询由 {@code TraceSpanPersistenceService} 基于 snapshot 完成。
 *
 * @since 2026-09-13
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
public interface SpanStore {

    /**
     * @return 存储模式名：memory / file / sqlite
     */
    String mode();

    /**
     * 批量写入（内部应 snapshot，并做条数上限裁剪）。
     *
     * @param spans 待写入；空或 null 时忽略
     * @return 实际写入条数
     */
    int saveAll(List<TraceSpan> spans);

    /**
     * @param traceId Trace ID
     * @return 该 Trace 下 Span 快照列表（按开始时间升序）
     */
    List<TraceSpan> findByTraceId(String traceId);

    /**
     * @param lastHours 时间窗口小时；{@code <=0} 不限
     * @param limit     条数上限
     * @return 最近 Span 快照（按开始时间降序）
     */
    List<TraceSpan> findRecent(int lastHours, int limit);

    /**
     * @param serviceName 服务名
     * @param limit       条数上限
     * @return 该服务最近 Span
     */
    List<TraceSpan> findByService(String serviceName, int limit);

    /**
     * 当前全部 Span 的快照副本，供聚合查询使用。
     *
     * @return 不可与内部缓冲共享的列表
     */
    List<TraceSpan> snapshot();

    /**
     * 按服务聚合时间窗内的 Span。不返回原始 Span。
     *
     * @param sinceEpoch 开始时间下界（毫秒，含）；{@code <=0} 表示不限
     * @param service    服务名；空则全部服务
     * @return 按服务名排序的聚合行
     */
    List<ServiceAggregate> aggregateSnapshot(long sinceEpoch, @Nullable String service);

    /**
     * 按服务聚合半开区间 {@code [fromInclusiveMs, toExclusiveMs)} 内的 Span。
     *
     * @param fromInclusiveMs 起始（含）；{@code <=0} 不限
     * @param toExclusiveMs   结束（不含）；{@code <=0} 不限
     * @param service         服务名；空则全部
     * @return 按服务名排序的聚合行
     */
    default List<ServiceAggregate> aggregateSnapshot(long fromInclusiveMs, long toExclusiveMs,
                                                     @Nullable String service) {
        return aggregateSnapshot(fromInclusiveMs, toExclusiveMs, service, null);
    }

    /**
     * 与 {@link #aggregateSnapshot(long, long, String)} 相同，可再按环境名过滤。
     *
     * @param env 环境名；空白表示不限
     * @return 按服务名排序的聚合行
     */
    List<ServiceAggregate> aggregateSnapshot(long fromInclusiveMs, long toExclusiveMs,
                                             @Nullable String service, @Nullable String env);

    /**
     * 依赖边聚合（含库 / 缓存 / 消息目的地；由上层过滤）。不返回原始 Span。
     *
     * @param fromInclusiveMs 起始（含）；{@code <=0} 不限
     * @param toExclusiveMs   结束（不含）；{@code <=0} 不限
     * @return 边聚合行
     */
    default List<DependencyEdgeAggregate> aggregateDependencies(long fromInclusiveMs, long toExclusiveMs) {
        return aggregateDependencies(fromInclusiveMs, toExclusiveMs, null);
    }

    /**
     * 依赖边聚合，可按环境名过滤。
     *
     * @param env 环境名；空白表示不限
     * @return 边聚合行
     */
    List<DependencyEdgeAggregate> aggregateDependencies(long fromInclusiveMs, long toExclusiveMs,
                                                        @Nullable String env);

    /**
     * 仅错误 Span 快照（供错误拆解，避免全表 payload 加载）。
     *
     * @param fromInclusiveMs 起始（含）；{@code <=0} 不限
     * @param toExclusiveMs   结束（不含）；{@code <=0} 不限
     * @return 错误 Span 列表
     */
    default List<TraceSpan> snapshotErrors(long fromInclusiveMs, long toExclusiveMs) {
        return snapshotErrors(fromInclusiveMs, toExclusiveMs, null);
    }

    /**
     * 错误 Span 快照，可按环境名过滤。
     *
     * @param env 环境名；空白表示不限
     * @return 错误 Span 列表
     */
    List<TraceSpan> snapshotErrors(long fromInclusiveMs, long toExclusiveMs, @Nullable String env);

    /**
     * 只扫 JDBC 调用，逐条交给 {@code consumer}。不复制整表快照。
     *
     * @param fromInclusiveMs 起始（含）；{@code <=0} 不限
     * @param toExclusiveMs   结束（不含）；{@code <=0} 不限
     * @param service         执行 SQL 的服务；空白表示不限
     * @param env             环境名；空白表示不限
     * @param consumer        每条 JDBC 调用一次；为空则忽略
     */
    void visitJdbcSpans(long fromInclusiveMs, long toExclusiveMs,
                        @Nullable String service, @Nullable String env,
                        @Nullable Consumer<JdbcSpanSlice> consumer);

    /**
     * 只扫文档库调用，逐条交给 {@code consumer}。不复制整表快照。
     *
     * @param fromInclusiveMs 起始（含）；{@code <=0} 不限
     * @param toExclusiveMs   结束（不含）；{@code <=0} 不限
     * @param service         执行文档库操作的服务；空白表示不限
     * @param env             环境名；空白表示不限
     * @param consumer        每条文档库调用一次；为空则忽略
     */
    void visitMongoSpans(long fromInclusiveMs, long toExclusiveMs,
                         @Nullable String service, @Nullable String env,
                         @Nullable Consumer<MongoSpanSlice> consumer);

    /**
     * 只扫 Redis 调用，逐条交给 {@code consumer}。不复制整表快照。
     *
     * @param fromInclusiveMs 起始（含）；{@code <=0} 不限
     * @param toExclusiveMs   结束（不含）；{@code <=0} 不限
     * @param service         执行命令的服务；空白表示不限
     * @param env             环境名；空白表示不限
     * @param consumer        每条 Redis 调用一次；为空则忽略
     */
    void visitRedisSpans(long fromInclusiveMs, long toExclusiveMs,
                         @Nullable String service, @Nullable String env,
                         @Nullable Consumer<RedisSpanSlice> consumer);

    /**
     * 只扫 Rabbit 与 Kafka 调用，逐条交给 {@code consumer}。不复制整表快照。
     *
     * @param fromInclusiveMs 起始（含）；{@code <=0} 不限
     * @param toExclusiveMs   结束（不含）；{@code <=0} 不限
     * @param service         执行消息操作的服务；空白表示不限
     * @param env             环境名；空白表示不限
     * @param consumer        每条消息调用一次；为空则忽略
     */
    void visitMessagingSpans(long fromInclusiveMs, long toExclusiveMs,
                             @Nullable String service, @Nullable String env,
                             @Nullable Consumer<MessagingSpanSlice> consumer);

    /**
     * 只扫某一个服务自己的调用，或指向它的调用。不复制整表快照。
     *
     * @param fromInclusiveMs 起始（含）；{@code <=0} 不限
     * @param toExclusiveMs   结束（不含）；{@code <=0} 不限
     * @param serviceName     服务名或外部依赖名；空白则忽略
     * @param matchRemote     {@code false} 按执行方；{@code true} 按远端
     * @param consumer        每条调用一次；为空则忽略
     */
    void visitServiceOps(long fromInclusiveMs, long toExclusiveMs,
                         @Nullable String serviceName, boolean matchRemote,
                         @Nullable Consumer<ServiceOpSlice> consumer);

    /**
     * 各服务最近一次 Span 开始时间。不复制整表快照。
     *
     * @return 服务名 → 最晚开始时间（毫秒）；没有服务名或开始时间的不计入
     */
    Map<String, Long> lastActivityEpochMsByService();

    /**
     * 已上报过的环境名（去重、排序）。没有环境名的 Span 不计入。
     *
     * @return 环境名列表
     */
    List<String> listEnvironments();

    /**
     * 各服务出现过的环境名（去重、排序）。没有环境名的 Span 不计入。
     *
     * @return 服务名 → 环境名
     */
    Map<String, List<String>> environmentsByService();

    /**
     * 按 Trace 聚合后分页。排序取值 {@code time_desc}、{@code time_asc}、{@code duration_desc}、{@code duration_asc}。
     *
     * @param sinceEpoch    开始时间下界（毫秒，含）；{@code <=0} 表示不限
     * @param service       服务名；空则全部
     * @param status        {@code all}、{@code error} 或 {@code ok}
     * @param query         模糊匹配 Trace ID、服务名或根操作名
     * @param minDurationMs 链路耗时下限
     * @param pathPrefix    根操作路径前缀
     * @param offset        跳过的链路数
     * @param limit         本页条数，最大 2000
     * @param sort          排序；无法识别时按开始时间降序
     * @return 当前页
     */
    default List<TraceSummary> listTraces(long sinceEpoch, @Nullable String service, @Nullable String status,
                                          @Nullable String query, long minDurationMs, @Nullable String pathPrefix,
                                          int offset, int limit, @Nullable String sort) {
        return listTraces(sinceEpoch, service, status, query, minDurationMs, pathPrefix, offset, limit, sort, null);
    }

    /**
     * 与 {@link #listTraces} 相同，可再按环境名过滤：链路里至少有一条该环境的 Span 才入选。
     *
     * @param env 环境名；空白表示不限
     * @return 当前页
     */
    List<TraceSummary> listTraces(long sinceEpoch, @Nullable String service, @Nullable String status,
                                  @Nullable String query, long minDurationMs, @Nullable String pathPrefix,
                                  int offset, int limit, @Nullable String sort, @Nullable String env);

    /**
     * 与 {@link #listTraces} 使用同一组筛选条件的链路总数。
     */
    default long countTraces(long sinceEpoch, @Nullable String service, @Nullable String status,
                             @Nullable String query, long minDurationMs, @Nullable String pathPrefix) {
        return countTraces(sinceEpoch, service, status, query, minDurationMs, pathPrefix, null);
    }

    /**
     * 链路总数，可按环境名过滤。
     *
     * @param env 环境名；空白表示不限
     * @return 条数
     */
    long countTraces(long sinceEpoch, @Nullable String service, @Nullable String status,
                     @Nullable String query, long minDurationMs, @Nullable String pathPrefix,
                     @Nullable String env);

    /**
     * @return 当前持有条数
     */
    int size();

    /**
     * 因条数上限或时间保留策略被裁剪的累计条数（进程内计数，重启清零）。
     *
     * @return 累计驱逐条数
     */
    default long evictedCount() {
        return 0L;
    }

    /**
     * 按当前条数上限丢掉最旧的 Span。
     *
     * @return 本次删除条数
     */
    default int enforceMaxCount() {
        return 0;
    }

    /**
     * 删除开始时间早于 cutoff 的 Span。
     *
     * @param cutoffEpochMs 截止时间戳（毫秒）
     * @return 删除条数
     */
    int purgeOlderThan(long cutoffEpochMs);

    /**
     * 清空全部 Span（file 应刷盘；sqlite 仅 DELETE，可不 VACUUM）。
     *
     * @return 删除条数
     */
    int clearAll();

    /**
     * 删除 serviceName 精确匹配的 Span（非整 Trace 级联）。
     *
     * @param serviceName 服务名；空则不删
     * @return 删除条数
     */
    int purgeByService(String serviceName);

    /**
     * 用这一格的完整计数盖过已有分钟汇总。memory / file 默认不落盘。
     *
     * @param point 一分钟的累计；空则忽略
     */
    default void saveMinuteRollup(MinuteRollupPoint point) {
    }

    /**
     * @return 已落盘的分钟汇总；默认没有
     */
    default List<MinuteRollupPoint> loadMinuteRollups() {
        return List.of();
    }

    /**
     * 删除早于截止时间的分钟汇总。
     *
     * @param cutoffEpochMs 分钟起点早于该时刻则删除
     * @return 删除格数
     */
    default int purgeMinuteRollupsOlderThan(long cutoffEpochMs) {
        return 0;
    }

    /**
     * 清空全部分钟汇总。
     */
    default void clearMinuteRollups() {
    }

    /**
     * 删除某个服务的分钟汇总。
     *
     * @param serviceName 服务名；空则不删
     * @return 删除格数
     */
    default int purgeMinuteRollupsByService(String serviceName) {
        return 0;
    }

    /**
     * 释放资源（文件刷盘、关闭 JDBC 等）。
     */
    default void close() {
        // 默认无操作
    }
}
