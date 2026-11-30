package io.github.iweidujiang.springinsight.agent.boot2.listener;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.collector.AsyncSpanReporter;
import io.github.iweidujiang.springinsight.agent.boot2.micrometer.InsightMicrometerBridge;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.ObjectProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link SpanReportingListener} 采样丢弃单测（Boot2）。
 *
 * @since 2026-09-30
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
public class SpanReportingListenerTest {

    @Mock
    private AsyncSpanReporter asyncSpanReporter;
    @Mock
    private ObjectProvider<InsightMicrometerBridge> micrometerBridge;

    private SpanReportingListener listener;

    /**
     * 初始化。
     */
    @BeforeEach
    public void setUp() {
        when(micrometerBridge.getIfAvailable()).thenReturn(null);
        listener = new SpanReportingListener(asyncSpanReporter, micrometerBridge, new InsightBoot2Properties());
    }

    /**
     * 已采样会上报。
     */
    @Test
    public void reportSpan_forwardsWhenSampled() {
        when(asyncSpanReporter.report(any(TraceSpan.class))).thenReturn(true);
        TraceSpan span = new TraceSpan();
        span.setSampled(true);
        span.finish();
        listener.reportSpan(span);
        verify(asyncSpanReporter).report(span);
        assertEquals(1L, listener.getStats().getTotalReportedSpans());
        assertEquals(0L, listener.getStats().getTotalDroppedUnsampled());
    }

    /**
     * 未采样丢弃。
     */
    @Test
    public void reportSpan_dropsWhenUnsampled() {
        TraceSpan span = new TraceSpan();
        span.setSampled(false);
        span.finish();
        listener.reportSpan(span);
        verify(asyncSpanReporter, never()).report(any(TraceSpan.class));
        assertEquals(0L, listener.getStats().getTotalReportedSpans());
        assertEquals(1L, listener.getStats().getTotalDroppedUnsampled());
    }

    /**
     * 采样率未命中时，错误 Span 默认仍上报。
     */
    @Test
    public void reportSpan_exportsUnsampledErrorByDefault() {
        when(asyncSpanReporter.report(any(TraceSpan.class))).thenReturn(true);
        TraceSpan span = new TraceSpan();
        span.setSampled(false);
        span.finish("HTTP_500", "HTTP Status: 500");
        listener.reportSpan(span);
        verify(asyncSpanReporter).report(span);
        assertFalse(span.isSampled());
        assertEquals(1L, listener.getStats().getTotalReportedSpans());
        assertEquals(0L, listener.getStats().getTotalDroppedUnsampled());
    }

    /**
     * 关闭错误强制上报后，未采样的错误也丢弃。
     */
    @Test
    public void reportSpan_dropsUnsampledErrorWhenDisabled() {
        InsightBoot2Properties properties = new InsightBoot2Properties();
        properties.setAlwaysSampleErrors(false);
        listener = new SpanReportingListener(asyncSpanReporter, micrometerBridge, properties);
        TraceSpan span = new TraceSpan();
        span.setSampled(false);
        span.finish("HTTP_500", "HTTP Status: 500");
        listener.reportSpan(span);
        verify(asyncSpanReporter, never()).report(any(TraceSpan.class));
        assertEquals(0L, listener.getStats().getTotalReportedSpans());
        assertEquals(1L, listener.getStats().getTotalDroppedUnsampled());
    }

    /**
     * 丢弃名单命中后，已采样的成功调用也不上报。
     */
    @Test
    public void reportSpan_dropsWhenDropPatternMatches() {
        InsightBoot2Properties properties = new InsightBoot2Properties();
        properties.setSampleDropPatterns(new String[]{"/internal/**"});
        listener = new SpanReportingListener(asyncSpanReporter, micrometerBridge, properties);
        TraceSpan span = new TraceSpan();
        span.setSampled(true);
        span.setOperationName("GET /internal/ping");
        span.addTag("http.path", "/internal/ping");
        span.finish();
        listener.reportSpan(span);
        verify(asyncSpanReporter, never()).report(any(TraceSpan.class));
        assertEquals(1L, listener.getStats().getTotalDroppedUnsampled());
    }

    /**
     * 强制名单命中后，未采样的成功调用仍上报。
     */
    @Test
    public void reportSpan_exportsUnsampledSuccessWhenForcePatternMatches() {
        when(asyncSpanReporter.report(any(TraceSpan.class))).thenReturn(true);
        InsightBoot2Properties properties = new InsightBoot2Properties();
        properties.setSampleForcePatterns(new String[]{"GET /billing/**"});
        listener = new SpanReportingListener(asyncSpanReporter, micrometerBridge, properties);
        TraceSpan span = new TraceSpan();
        span.setSampled(false);
        span.setOperationName("GET /billing/charge");
        span.finish();
        listener.reportSpan(span);
        verify(asyncSpanReporter).report(span);
        assertEquals(1L, listener.getStats().getTotalReportedSpans());
    }
}