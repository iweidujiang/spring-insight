package io.github.iweidujiang.springinsight.agent.boot2.context;

import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.slf4j.MDC;
import org.springframework.util.StringUtils;

/**
 * 把当前链路编号写进日志上下文，便于业务日志和链路详情对上。
 * 默认开启，可用配置关掉。
 *
 * @author 苏渡苇
 * @since 2026-12-08
 */
public final class InsightTraceMdc {

    /** 日志格式里用 {@code %X{traceId}} */
    public static final String TRACE_ID = "traceId";

    /** 日志格式里用 {@code %X{spanId}} */
    public static final String SPAN_ID = "spanId";

    private static volatile boolean enabled = true;

    private InsightTraceMdc() {
    }

    /**
     * @param enabled 是否写入日志上下文
     */
    public static void setEnabled(boolean enabled) {
        InsightTraceMdc.enabled = enabled;
        if (!enabled) {
            clear();
        }
    }

    /**
     * @return 当前是否写入
     */
    public static boolean isEnabled() {
        return enabled;
    }

    /**
     * 按当前 Span 更新；没有 Span 时清掉这两个键，其它键不动。
     *
     * @param span 当前 Span，可空
     */
    public static void sync(TraceSpan span) {
        if (!enabled) {
            return;
        }
        if (span == null || !StringUtils.hasText(span.getTraceId())) {
            clear();
            return;
        }
        MDC.put(TRACE_ID, span.getTraceId());
        if (StringUtils.hasText(span.getSpanId())) {
            MDC.put(SPAN_ID, span.getSpanId());
        } else {
            MDC.remove(SPAN_ID);
        }
    }

    /**
     * 只去掉本组件写入的键。
     */
    public static void clear() {
        MDC.remove(TRACE_ID);
        MDC.remove(SPAN_ID);
    }
}
