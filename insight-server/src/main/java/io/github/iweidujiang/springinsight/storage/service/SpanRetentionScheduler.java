package io.github.iweidujiang.springinsight.storage.service;

import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.storage.spi.SpanStore;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 周期扫描过期 Span。保留小时数为 0 时跳过删除，套用档位后下一轮才会按新时间裁剪。
 *
 * @since 2026-09-13
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SpanRetentionScheduler {

    private final SpanStore spanStore;
    private final InsightServerStorageProperties properties;
    private final ServiceMinuteRollup minuteRollup;

    private ScheduledExecutorService scheduler;

    /**
     * 启动周期裁剪任务。
     */
    @PostConstruct
    void start() {
        long interval = properties.getRetention() != null
                ? properties.getRetention().getVacuumIntervalMs()
                : 60_000L;
        if (interval < 5_000L) {
            interval = 5_000L;
        }
        int hours = properties.getRetention() != null ? properties.getRetention().getMaxAgeHours() : 0;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "insight-span-retention");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::vacuumSafe, interval, interval, TimeUnit.MILLISECONDS);
        if (hours <= 0) {
            log.info("[存储] 时间保留暂未开启（可在设置里套用档位）；扫描间隔 {} ms", interval);
            return;
        }
        log.info("[存储] 已启用按时间保留：maxAgeHours={}，intervalMs={}", hours, interval);
    }

    /**
     * 停止调度。
     */
    @PreDestroy
    void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    private void vacuumSafe() {
        try {
            int droppedMinutes = minuteRollup.purgeExpired();
            if (droppedMinutes > 0) {
                log.info("[存储] 分钟汇总已删掉 {} 格过期数据", droppedMinutes);
            }
            int hours = properties.getRetention().getMaxAgeHours();
            if (hours <= 0) {
                return;
            }
            long cutoff = Instant.now().minus(hours, ChronoUnit.HOURS).toEpochMilli();
            int removed = spanStore.purgeOlderThan(cutoff);
            if (removed > 0) {
                log.info("[存储] 时间裁剪删除 {} 条（早于 {} 小时），当前持有={}",
                        removed, hours, spanStore.size());
            }
        } catch (Exception e) {
            log.warn("[存储] 时间裁剪失败: {}", e.getMessage());
        }
    }
}
