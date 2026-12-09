package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import com.example.insight.SampleScheduledJob;
import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.DelegatingErrorHandlingRunnable;
import org.springframework.scheduling.support.ScheduledMethodRunnable;

import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 定时任务：失败可见、成功按慢阈值、外层错误处理与再次调度仍走原任务。
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
@ExtendWith(MockitoExtension.class)
class InsightScheduledSupportTest {

    @Mock
    private SpanReportingListener listener;

    private InsightBoot2Properties properties;

    @BeforeEach
    void setUp() {
        properties = new InsightBoot2Properties();
        properties.setEnabled(true);
        properties.setScheduledTracingEnabled(true);
        properties.setScheduledSlowThresholdMs(0L);
        TraceContext.clear();
    }

    @AfterEach
    void tearDown() {
        TraceContext.clear();
    }

    @Test
    void shouldReport_errorAlways_successByThreshold() {
        assertTrue(InsightScheduledSupport.shouldReport(properties, 1L, true));
        assertTrue(InsightScheduledSupport.shouldReport(properties, 1L, false));
        properties.setScheduledSlowThresholdMs(500L);
        assertTrue(InsightScheduledSupport.shouldReport(properties, 1L, true));
        assertFalse(InsightScheduledSupport.shouldReport(properties, 100L, false));
        assertTrue(InsightScheduledSupport.shouldReport(properties, 500L, false));
    }

    @Test
    void failure_reportsRootSpan_andErrorHandlerStillRuns() throws Exception {
        AtomicReference<Throwable> handled = new AtomicReference<>();
        ScheduledMethodRunnable leaf = new ScheduledMethodRunnable(new SampleScheduledJob(), "boom");
        DelegatingErrorHandlingRunnable outer = new DelegatingErrorHandlingRunnable(leaf, handled::set);

        Runnable prepared = InsightScheduledSupport.prepare(outer, properties, listener);
        assertSame(outer, prepared);

        prepared.run();

        assertNotNull(handled.get());
        assertEquals("boom", handled.get().getMessage());
        assertEquals(0, TraceContext.getStackDepth());

        Runnable again = InsightScheduledSupport.prepare(prepared, properties, listener);
        assertSame(outer, again);

        TraceSpan span = reported();
        assertEquals("SCHEDULED", span.getComponent());
        assertEquals("INTERNAL", span.getSpanKind());
        assertEquals("SCHEDULED SampleScheduledJob.boom", span.getOperationName());
        assertEquals("SCHEDULED_ERROR", span.getErrorCode());
        assertEquals(Boolean.FALSE, span.getSuccess());
        assertNull(span.getParentSpanId());
        verify(listener, times(1)).reportSpan(any());
    }

    @Test
    void success_reportedWhenThresholdZero_droppedWhenFast() throws Exception {
        ScheduledMethodRunnable leaf = new ScheduledMethodRunnable(new SampleScheduledJob(), "ok");
        InsightScheduledSupport.prepare(leaf, properties, listener).run();
        TraceSpan span = reported();
        assertEquals("SCHEDULED SampleScheduledJob.ok", span.getOperationName());
        assertEquals(Boolean.TRUE, span.getSuccess());
        assertEquals(0, TraceContext.getStackDepth());

        properties.setScheduledSlowThresholdMs(60_000L);
        InsightScheduledSupport.prepare(leaf, properties, listener).run();
        verify(listener, times(1)).reportSpan(any());
        assertEquals(0, TraceContext.getStackDepth());
    }

    @Test
    void disabled_doesNotReport_butTaskStillRuns() throws Exception {
        properties.setScheduledTracingEnabled(false);
        AtomicReference<Throwable> handled = new AtomicReference<>();
        ScheduledMethodRunnable leaf = new ScheduledMethodRunnable(new SampleScheduledJob(), "boom");
        DelegatingErrorHandlingRunnable outer = new DelegatingErrorHandlingRunnable(leaf, handled::set);

        InsightScheduledSupport.prepare(outer, properties, listener).run();

        assertEquals("boom", handled.get().getMessage());
        verify(listener, never()).reportSpan(any());
        assertEquals(0, TraceContext.getStackDepth());
    }

    @Test
    void childSpan_inheritsParentTrace() throws Exception {
        TraceSpan parent = TraceContext.startSpan("GET /orders");
        ScheduledMethodRunnable leaf = new ScheduledMethodRunnable(new SampleScheduledJob(), "ok");
        InsightScheduledSupport.prepare(leaf, properties, listener).run();
        TraceContext.endSpan();

        TraceSpan span = reported();
        assertEquals(parent.getTraceId(), span.getTraceId());
        assertEquals(parent.getSpanId(), span.getParentSpanId());
        assertEquals(0, TraceContext.getStackDepth());
    }

    @Test
    void insightInternalTask_isNotWrapped() throws Exception {
        ScheduledMethodRunnable internal = new ScheduledMethodRunnable(new InternalTick(), "tick");
        assertSame(internal, InsightScheduledSupport.prepare(internal, properties, listener));
        internal.run();
        verify(listener, never()).reportSpan(any());
    }

    @Test
    void taskScheduler_failureIsVisible_andNotWrappedTwice() throws Exception {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);
        scheduler.setThreadNamePrefix("insight-scheduled-test-");
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Integer> depthAfter = new AtomicReference<>();
        scheduler.setErrorHandler(error -> {
            depthAfter.set(TraceContext.getStackDepth());
            latch.countDown();
        });
        scheduler.initialize();
        try {
            Object wrapped = InsightScheduledSupport.wrapScheduler(scheduler, properties, listener);
            assertTrue(wrapped instanceof TaskScheduler);
            assertTrue(InsightScheduledSupport.isWrappedScheduler(wrapped));
            assertSame(wrapped, InsightScheduledSupport.wrapScheduler(wrapped, properties, listener));

            ((TaskScheduler) wrapped).schedule(new SampleScheduledJob.ThrowingTask(), Instant.now());
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } finally {
            scheduler.shutdown();
        }

        TraceSpan span = reported();
        assertEquals("SCHEDULED", span.getComponent());
        assertEquals("SCHEDULED_ERROR", span.getErrorCode());
        assertTrue(span.getOperationName().startsWith("SCHEDULED "));
        assertEquals(0, depthAfter.get());
    }

    private TraceSpan reported() {
        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        return captor.getValue();
    }

    /** 声明类落在 Agent 包内，应被跳过。 */
    public static class InternalTick {
        public void tick() {
        }
    }
}
