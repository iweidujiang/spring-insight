package io.github.iweidujiang.springinsight.agent.boot2.context;

import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 本地新链路过多时，按比例降低成功采样。默认关闭。
 * <p>
 * 只统计本进程新建的根链路，不改上游 {@code traceparent} 带来的决定。
 * 错误是否仍上报由原有的错误优先规则处理，这里不丢错误。
 * 成功采样最低保留 1%（配置本身低于 1% 时不再抬高）。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
public final class AdaptiveSampler {

    /** 被自动降采样的链路上的标记名 */
    public static final String TAG = "insight.sampling";

    /** 标记值：当时处于自动降采样 */
    public static final String ADAPTIVE = "adaptive";

    private static final double FLOOR = 0.01d;

    private static volatile boolean enabled;
    private static volatile double targetPerSecond = 50d;
    private static final AtomicLong windowSecond = new AtomicLong(-1L);
    private static final AtomicInteger currentCount = new AtomicInteger();
    private static final AtomicInteger previousCount = new AtomicInteger();

    private AdaptiveSampler() {
    }

    /**
     * 用当前配置替换进程内状态，并清掉计数。
     *
     * @param adaptiveEnabled 是否开启
     * @param target          每秒新建本地根链路的目标；≤0 表示不限制
     */
    public static void configure(boolean adaptiveEnabled, double target) {
        enabled = adaptiveEnabled;
        if (Double.isNaN(target) || target < 0d) {
            targetPerSecond = 0d;
        } else {
            targetPerSecond = target;
        }
        windowSecond.set(-1L);
        currentCount.set(0);
        previousCount.set(0);
    }

    /**
     * @return 是否开启
     */
    public static boolean isEnabled() {
        return enabled;
    }

    /**
     * 给一条新建的本地根 Span 做采样决定。压力升高时打上标记。
     *
     * @param span            尚无父 Span 的新 Span
     * @param configuredRate  配置的采样率
     */
    public static void applyLocalRoot(TraceSpan span, double configuredRate) {
        if (span == null) {
            return;
        }
        double effective = effectiveRate(configuredRate);
        span.setSampled(TraceSampler.decide(effective));
        if (isThrottled(configuredRate, effective)) {
            span.addTag(TAG, ADAPTIVE);
        }
    }

    /**
     * 记一次新建根链路，并给出当前应使用的成功采样率。
     *
     * @param configuredRate 配置采样率
     * @return 实际采样率
     */
    public static double effectiveRate(double configuredRate) {
        double configured = TraceSampler.clamp(configuredRate);
        if (!enabled) {
            return configured;
        }
        double target = targetPerSecond;
        int seen = record();
        if (target <= 0d || seen <= target) {
            return configured;
        }
        double scaled = configured * (target / seen);
        if (configured > FLOOR && scaled < FLOOR) {
            scaled = FLOOR;
        }
        return TraceSampler.clamp(scaled);
    }

    private static boolean isThrottled(double configuredRate, double effective) {
        return enabled && effective + 1.0e-9 < TraceSampler.clamp(configuredRate);
    }

    private static int record() {
        long second = System.currentTimeMillis() / 1000L;
        long marked = windowSecond.get();
        if (marked != second && windowSecond.compareAndSet(marked, second)) {
            previousCount.set(currentCount.getAndSet(0));
        }
        int now = currentCount.incrementAndGet();
        return Math.max(now, previousCount.get());
    }
}
