/*
 * Copyright (c) 2026, 苏渡苇. All rights reserved.
 *
 * GitHub：https://github.com/iweidujiang
 */
package io.github.iweidujiang.springinsight.agent.boot2.context;

import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.springframework.core.NamedThreadLocal;
import org.springframework.util.StringUtils;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Optional;

/**
 * TraceContext：基于 ThreadLocal 的 Span 调用栈（Boot2 Servlet 同步请求链路）。
 *
 * @since 2026-09-07
 * @author 苏渡苇 公众号：苏渡苇
 *
 * GitHub：https://github.com/iweidujiang
 */
public final class TraceContext {

    private static final ThreadLocal<Deque<TraceSpan>> SPAN_STACK =
            new NamedThreadLocal<Deque<TraceSpan>>("Spring Insight Boot2 Trace Context") {
                @Override
                protected Deque<TraceSpan> initialValue() {
                    return new ArrayDeque<TraceSpan>();
                }
            };

    private TraceContext() {
    }

    public static Optional<TraceSpan> currentSpan() {
        Deque<TraceSpan> stack = SPAN_STACK.get();
        return stack.isEmpty() ? Optional.<TraceSpan>empty() : Optional.of(stack.peek());
    }

    /**
     * 开始一个新的 Span 并压入栈。
     *
     * @param operationName 操作名
     * @return 压栈后的 Span
     */
    public static TraceSpan startSpan(String operationName) {
        return startSpan(operationName, null, null, null, 1.0d);
    }

    /**
     * 开始 Span：优先挂到本地栈顶；栈空且提供远程上下文时延续跨服务 Trace。
     *
     * @param operationName      操作名
     * @param remoteTraceId      入站 traceparent 的 TraceId；无则 null
     * @param remoteParentSpanId 入站 parent SpanId；无则 null
     * @return 压栈后的 Span
     */
    public static TraceSpan startSpan(String operationName, String remoteTraceId, String remoteParentSpanId) {
        return startSpan(operationName, remoteTraceId, remoteParentSpanId, null, 1.0d);
    }

    /**
     * 开始 Span，并应用头部采样。
     *
     * @param operationName      操作名
     * @param remoteTraceId      远程 TraceId
     * @param remoteParentSpanId 远程 parent
     * @param remoteSampled      远程是否采样；null 视为已采样
     * @param sampleRate         本地根采样率
     * @return 压栈后的 Span
     */
    public static TraceSpan startSpan(String operationName, String remoteTraceId, String remoteParentSpanId,
                                      Boolean remoteSampled, double sampleRate) {
        Deque<TraceSpan> stack = SPAN_STACK.get();
        TraceSpan parent = stack.isEmpty() ? null : stack.peek();
        TraceSpan span;
        if (parent != null) {
            span = new TraceSpan(parent.getTraceId(), parent.getSpanId());
            span.setSampled(parent.isSampled());
        } else if (StringUtils.hasText(remoteTraceId) && StringUtils.hasText(remoteParentSpanId)) {
            span = new TraceSpan(remoteTraceId.trim(), remoteParentSpanId.trim());
            span.setSampled(remoteSampled == null || remoteSampled);
        } else {
            span = new TraceSpan();
            AdaptiveSampler.applyLocalRoot(span, sampleRate);
        }
        span.setOperationName(operationName);
        stack.push(span);
        syncMdc();
        return span;
    }

    public static Optional<TraceSpan> endSpan() {
        return endSpan(null, null);
    }

    public static Optional<TraceSpan> endSpan(String errorCode, String errorMessage) {
        Deque<TraceSpan> stack = SPAN_STACK.get();
        if (stack.isEmpty()) {
            InsightTraceMdc.sync(null);
            return Optional.empty();
        }
        TraceSpan span = stack.pop();
        span.finish(errorCode, errorMessage);
        syncMdc();
        return Optional.of(span);
    }

    /**
     * 当前线程 Trace 栈深度（诊断 / 入站残留检测用）。
     *
     * @return 栈内 Span 数量
     */
    public static int getStackDepth() {
        return SPAN_STACK.get().size();
    }

    public static void clear() {
        Deque<TraceSpan> stack = SPAN_STACK.get();
        while (!stack.isEmpty()) {
            TraceSpan span = stack.pop();
            if (!span.isFinished()) {
                span.finish("CONTEXT_CLEARED", "上下文被强制清理");
            }
        }
        SPAN_STACK.remove();
        InsightTraceMdc.sync(null);
    }

    /**
     * 捕获当前线程 Trace 栈快照（Span 引用共享，便于子线程 / 异步回调挂到同一父 Span）。
     *
     * @return 快照；栈空时为空快照
     * @author 苏渡苇
     * @since 2026-10-21
     */
    public static Snapshot capture() {
        Deque<TraceSpan> stack = SPAN_STACK.get();
        if (stack == null || stack.isEmpty()) {
            return Snapshot.EMPTY;
        }
        return new Snapshot(new ArrayDeque<TraceSpan>(stack));
    }

    /**
     * 安装快照到当前线程；传入空快照则清除。
     *
     * @param snapshot 快照
     */
    public static void install(Snapshot snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            SPAN_STACK.remove();
            InsightTraceMdc.sync(null);
            return;
        }
        Deque<TraceSpan> restored = new ArrayDeque<TraceSpan>(snapshot.spans());
        SPAN_STACK.set(restored);
        InsightTraceMdc.sync(restored.peek());
    }

    /**
     * 在指定 Trace 快照下执行任务，结束后恢复原上下文。
     *
     * @param snapshot 目标快照
     * @param task     任务
     */
    public static void runWith(Snapshot snapshot, Runnable task) {
        Snapshot previous = capture();
        try {
            install(snapshot);
            task.run();
        } finally {
            install(previous);
        }
    }

    /**
     * Trace 栈不可变快照（提交线程捕获，工作线程 / 异步回调安装）。
     */
    public static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(new ArrayDeque<TraceSpan>());

        private final Deque<TraceSpan> spans;

        private Snapshot(Deque<TraceSpan> spans) {
            this.spans = spans;
        }

        boolean isEmpty() {
            return spans == null || spans.isEmpty();
        }

        Deque<TraceSpan> spans() {
            return spans;
        }
    }

    private static void syncMdc() {
        Deque<TraceSpan> stack = SPAN_STACK.get();
        InsightTraceMdc.sync(stack.isEmpty() ? null : stack.peek());
    }
}
