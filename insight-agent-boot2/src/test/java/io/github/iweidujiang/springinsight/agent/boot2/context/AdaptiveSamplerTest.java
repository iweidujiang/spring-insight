package io.github.iweidujiang.springinsight.agent.boot2.context;

import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自适应采样：默认不改变采样；压力下成功变稀，错误仍可上报。
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
class AdaptiveSamplerTest {

    /**
     * 每个用例结束后关掉，避免影响其它测试。
     */
    @AfterEach
    void reset() {
        AdaptiveSampler.configure(false, 50d);
        TraceContext.clear();
    }

    /**
     * 关闭时无论调用多少次，采样率都保持配置值。
     */
    @Test
    void disabled_keepsConfiguredRate() {
        AdaptiveSampler.configure(false, 1d);
        for (int i = 0; i < 30; i++) {
            assertEquals(1.0d, AdaptiveSampler.effectiveRate(1.0d));
        }
    }

    /**
     * 同一秒内超过目标后，成功采样率下降，但不低于 1%。
     */
    @Test
    void pressure_lowersSuccessRate_andKeepsFloor() {
        AdaptiveSampler.configure(true, 5d);
        double last = 1d;
        for (int i = 0; i < 80; i++) {
            last = AdaptiveSampler.effectiveRate(1.0d);
        }
        assertTrue(last < 0.2d);
        assertTrue(last >= 0.01d);
    }

    /**
     * 未超过目标时不降。
     */
    @Test
    void underTarget_staysAtConfiguredRate() {
        AdaptiveSampler.configure(true, 100d);
        assertEquals(1.0d, AdaptiveSampler.effectiveRate(1.0d));
    }

    /**
     * 降采样后的根链路带标记；未采样的错误仍会上报。
     */
    @Test
    void throttledRoot_isTagged_andErrorStillExports() {
        AdaptiveSampler.configure(true, 1d);
        for (int i = 0; i < 40; i++) {
            AdaptiveSampler.effectiveRate(1.0d);
        }
        TraceSpan span = TraceContext.startSpan("GET /orders");
        assertEquals(AdaptiveSampler.ADAPTIVE, span.getTags().get(AdaptiveSampler.TAG));
        span.finish("HTTP_ERROR", "boom");
        span.setSampled(false);
        assertFalse(span.isSampled());
        assertTrue(TraceSampler.shouldExport(span, true));
        assertFalse(TraceSampler.shouldExport(span, false));
    }
}
