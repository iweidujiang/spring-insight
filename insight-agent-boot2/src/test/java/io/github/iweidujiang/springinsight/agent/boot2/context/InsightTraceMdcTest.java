package io.github.iweidujiang.springinsight.agent.boot2.context;

import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 链路编号写入日志上下文：跟随当前 Span，结束后清掉。
 *
 * @author 苏渡苇
 * @since 2026-12-08
 */
class InsightTraceMdcTest {

    @AfterEach
    void tearDown() {
        TraceContext.clear();
        InsightTraceMdc.setEnabled(true);
        MDC.clear();
    }

    @Test
    void startSpan_putsTraceIdAndClearsAfterEnd() {
        TraceSpan span = TraceContext.startSpan("HTTP GET /order/create");
        assertEquals(span.getTraceId(), MDC.get(InsightTraceMdc.TRACE_ID));
        assertEquals(span.getSpanId(), MDC.get(InsightTraceMdc.SPAN_ID));

        TraceContext.endSpan();
        assertNull(MDC.get(InsightTraceMdc.TRACE_ID));
        assertNull(MDC.get(InsightTraceMdc.SPAN_ID));
    }

    @Test
    void nestedSpan_restoresParentSpanId() {
        TraceSpan parent = TraceContext.startSpan("HTTP GET /order/create");
        TraceSpan child = TraceContext.startSpan("DB SELECT");
        assertEquals(parent.getTraceId(), MDC.get(InsightTraceMdc.TRACE_ID));
        assertEquals(child.getSpanId(), MDC.get(InsightTraceMdc.SPAN_ID));

        TraceContext.endSpan();
        assertEquals(parent.getTraceId(), MDC.get(InsightTraceMdc.TRACE_ID));
        assertEquals(parent.getSpanId(), MDC.get(InsightTraceMdc.SPAN_ID));
    }

    @Test
    void installSnapshot_followsWorkerThread() {
        TraceSpan span = TraceContext.startSpan("HTTP GET /order/create");
        TraceContext.Snapshot snapshot = TraceContext.capture();
        TraceContext.clear();
        assertNull(MDC.get(InsightTraceMdc.TRACE_ID));

        TraceContext.install(snapshot);
        assertEquals(span.getTraceId(), MDC.get(InsightTraceMdc.TRACE_ID));

        TraceContext.install(null);
        assertNull(MDC.get(InsightTraceMdc.TRACE_ID));
    }

    @Test
    void disabled_doesNotWrite() {
        InsightTraceMdc.setEnabled(false);
        TraceContext.startSpan("HTTP GET /order/create");
        assertNull(MDC.get(InsightTraceMdc.TRACE_ID));
        assertNull(MDC.get(InsightTraceMdc.SPAN_ID));
    }
}
