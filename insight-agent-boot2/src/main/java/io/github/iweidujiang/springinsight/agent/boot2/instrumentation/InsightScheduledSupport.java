package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.aopalliance.intercept.MethodInterceptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.NameMatchMethodPointcut;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.util.ClassUtils;
import org.springframework.util.StringUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * {@code @Scheduled} 根 Span：在调度器真正执行前包一层，失败始终可上报。
 * <p>
 * Spring 会把任务包进 {@code DelegatingErrorHandlingRunnable} / {@code ReschedulingRunnable}，
 * 异常在内部被吃掉后再交给 {@link ErrorHandler}。这里把追踪插到最内层委托上，
 * 外层仍负责记错误日志和计算下一次触发，避免把周期任务跑丢。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
public final class InsightScheduledSupport {

    private static final Logger log = LoggerFactory.getLogger(InsightScheduledSupport.class);

    private static final String INSIGHT_PACKAGE = "io.github.iweidujiang.springinsight.";

    private InsightScheduledSupport() {
    }

    /**
     * 调度方法的第一个参数若是 {@link Runnable}，则插入追踪。
     *
     * @param methodName 调度器方法名
     * @param args       原始参数，会就地改写
     * @param properties 配置
     * @param listener   上报
     */
    public static void decorateArguments(String methodName, Object[] args,
                                         InsightBoot2Properties properties, SpanReportingListener listener) {
        if (!isScheduleMethod(methodName) || args == null || args.length == 0 || !(args[0] instanceof Runnable)) {
            return;
        }
        Runnable task = (Runnable) args[0];
        args[0] = prepare(task, properties, listener);
    }

    /**
     * @param methodName 方法名
     * @return 是否是会提交 {@link Runnable} 的调度方法
     */
    public static boolean isScheduleMethod(String methodName) {
        return "schedule".equals(methodName)
                || "scheduleAtFixedRate".equals(methodName)
                || "scheduleWithFixedDelay".equals(methodName);
    }

    /**
     * 成功是否上报取决于慢阈值；错误始终应上报。
     *
     * @param properties 配置
     * @param durationMs 耗时
     * @param error      是否失败
     * @return 是否交给监听器
     */
    public static boolean shouldReport(InsightBoot2Properties properties, long durationMs, boolean error) {
        if (error) {
            return true;
        }
        if (properties == null) {
            return true;
        }
        long threshold = properties.getScheduledSlowThresholdMs();
        if (threshold <= 0L) {
            return true;
        }
        return durationMs >= threshold;
    }

    /**
     * 在任务链的最内层插入追踪；外层 {@code ReschedulingRunnable} 保持原样。
     *
     * @param task       调度器收到的任务
     * @param properties 配置
     * @param listener   上报
     * @return 应交给调度器的任务（可能仍是 {@code task} 本身）
     */
    public static Runnable prepare(Runnable task, InsightBoot2Properties properties, SpanReportingListener listener) {
        if (task == null || task instanceof TracingRunnable) {
            return task;
        }
        Runnable delegate = readDelegate(task);
        if (delegate != null && delegate != task) {
            Runnable prepared = prepare(delegate, properties, listener);
            if (prepared != delegate) {
                writeDelegate(task, prepared);
                if (readDelegate(task) != prepared) {
                    return new TracingRunnable(task, properties, listener);
                }
            }
            return task;
        }
        if (isInsightInternal(task)) {
            return task;
        }
        return new TracingRunnable(task, properties, listener);
    }

    /**
     * 操作名，供链路列表搜索。形如 {@code SCHEDULED OrderJob.cleanup}。
     *
     * @param task 最内层任务
     * @return 操作名
     */
    public static String operationName(Runnable task) {
        Runnable leaf = task instanceof TracingRunnable ? ((TracingRunnable) task).delegate : task;
        if (leaf instanceof ScheduledMethodRunnable) {
            ScheduledMethodRunnable scheduled = (ScheduledMethodRunnable) leaf;
            Method method = scheduled.getMethod();
            Class<?> type = ClassUtils.getUserClass(method.getDeclaringClass());
            return "SCHEDULED " + type.getSimpleName() + "." + method.getName();
        }
        Class<?> type = ClassUtils.getUserClass(leaf.getClass());
        return "SCHEDULED " + type.getSimpleName();
    }

    private static boolean isInsightInternal(Runnable task) {
        if (task instanceof ScheduledMethodRunnable) {
            return ((ScheduledMethodRunnable) task).getMethod().getDeclaringClass().getName()
                    .startsWith(INSIGHT_PACKAGE);
        }
        return task.getClass().getName().startsWith(INSIGHT_PACKAGE);
    }

    private static Runnable readDelegate(Runnable task) {
        Object value = readField(task, "delegate", Runnable.class);
        return value instanceof Runnable ? (Runnable) value : null;
    }

    /**
     * 是否已经包过，避免调度器被后置处理两次。
     *
     * @param bean 容器里的调度器
     * @return 已包过为 true
     */
    public static boolean isWrappedScheduler(Object bean) {
        if (!(bean instanceof Advised)) {
            return false;
        }
        Advised advised = (Advised) bean;
        for (Advisor advisor : advised.getAdvisors()) {
            if (advisor.getAdvice() instanceof ScheduledSchedulerInterceptor) {
                return true;
            }
        }
        return false;
    }

    /**
     * 用类代理拦截 {@code schedule*}，把任务换成可上报的包装。
     * 代理失败时退回原对象，定时任务仍按原样执行。
     *
     * @param bean       候选 Bean
     * @param properties 配置
     * @param listener   上报
     * @return 代理或原对象
     */
    public static Object wrapScheduler(Object bean, InsightBoot2Properties properties, SpanReportingListener listener) {
        if (!(bean instanceof TaskScheduler) || isWrappedScheduler(bean)) {
            return bean;
        }
        ProxyFactory proxyFactory = new ProxyFactory();
        proxyFactory.setTarget(bean);
        proxyFactory.setProxyTargetClass(true);
        NameMatchMethodPointcut pointcut = new NameMatchMethodPointcut();
        pointcut.setMappedNames("schedule", "scheduleAtFixedRate", "scheduleWithFixedDelay");
        proxyFactory.addAdvisor(new DefaultPointcutAdvisor(
                pointcut, new ScheduledSchedulerInterceptor(properties, listener)));
        try {
            return proxyFactory.getProxy(bean.getClass().getClassLoader());
        } catch (RuntimeException ex) {
            log.debug("[定时任务] 无法包装调度器 {}: {}", bean.getClass().getName(), ex.toString());
            return bean;
        }
    }

    private static void writeDelegate(Runnable task, Runnable delegate) {
        Class<?> type = task.getClass();
        while (type != null && type != Object.class) {
            try {
                Field field = type.getDeclaredField("delegate");
                if (Runnable.class.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    field.set(task, delegate);
                    return;
                }
                type = type.getSuperclass();
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (IllegalAccessException | RuntimeException ignored) {
                return;
            }
        }
    }

    private static Object readField(Object target, String name, Class<?> assignable) {
        Class<?> type = target.getClass();
        while (type != null && type != Object.class) {
            try {
                Field field = type.getDeclaredField(name);
                if (assignable.isAssignableFrom(field.getType())) {
                    field.setAccessible(true);
                    return field.get(target);
                }
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
                continue;
            } catch (IllegalAccessException | RuntimeException ignored) {
                return null;
            }
            type = type.getSuperclass();
        }
        return null;
    }

    /**
     * 执行一层定时任务并按需上报。异常继续抛出，交给外层错误处理（记日志、计算下次触发）。
     */
    static final class TracingRunnable implements Runnable {
        private final Runnable delegate;
        private final InsightBoot2Properties properties;
        private final SpanReportingListener listener;

        TracingRunnable(Runnable delegate, InsightBoot2Properties properties, SpanReportingListener listener) {
            this.delegate = delegate;
            this.properties = properties;
            this.listener = listener;
        }

        @Override
        public void run() {
            if (properties == null || !properties.isEnabled() || !properties.isScheduledTracingEnabled()) {
                delegate.run();
                return;
            }
            String operation = operationName(delegate);
            int base = TraceContext.getStackDepth();
            TraceSpan span = base > 0
                    ? TraceContext.startSpan(operation)
                    : TraceContext.startSpan(operation, null, null, null, properties.getSampleRate());
            span.setSpanKind("INTERNAL");
            span.setComponent("SCHEDULED");
            span.setEndpoint(operation);
            span.addTag("scheduled.task", operation);
            Throwable error = null;
            try {
                delegate.run();
            } catch (Throwable ex) {
                error = ex;
            } finally {
                closeSpan(base, span, error);
            }
            if (error instanceof RuntimeException) {
                throw (RuntimeException) error;
            }
            if (error instanceof Error) {
                throw (Error) error;
            }
            if (error != null) {
                throw new IllegalStateException(error);
            }
        }

        private void closeSpan(int base, TraceSpan span, Throwable error) {
            boolean failed = error != null;
            long elapsed = span.getStartTime() == null
                    ? 0L
                    : Math.max(0L, System.currentTimeMillis() - span.getStartTime());
            if (!failed && properties.getScheduledSlowThresholdMs() > 0L
                    && elapsed >= properties.getScheduledSlowThresholdMs()) {
                span.addTag("scheduled.slow", "true");
            }
            String message = null;
            if (failed) {
                message = error.getMessage();
                if (!StringUtils.hasText(message)) {
                    message = error.getClass().getSimpleName();
                }
            }
            while (TraceContext.getStackDepth() > base) {
                TraceSpan top = TraceContext.currentSpan().orElse(null);
                if (top == span) {
                    if (failed) {
                        TraceContext.endSpan("SCHEDULED_ERROR", message);
                    } else {
                        TraceContext.endSpan();
                    }
                } else {
                    TraceContext.endSpan("SCHEDULED_ABANDONED", "定时任务返回时栈上仍有未结束的 Span");
                }
            }
            if (!span.isFinished()) {
                span.finish(failed ? "SCHEDULED_ERROR" : null, failed ? message : null);
            }
            long duration = span.getDurationMs() == null ? elapsed : span.getDurationMs();
            if (listener != null && shouldReport(properties, duration, failed)) {
                listener.reportSpan(TraceSpan.snapshot(span));
            }
        }
    }

    /**
     * 调度器方法拦截：提交前改写第一个 {@link Runnable} 参数。
     */
    static final class ScheduledSchedulerInterceptor implements MethodInterceptor {
        private final InsightBoot2Properties properties;
        private final SpanReportingListener listener;

        ScheduledSchedulerInterceptor(InsightBoot2Properties properties, SpanReportingListener listener) {
            this.properties = properties;
            this.listener = listener;
        }

        @Override
        public Object invoke(MethodInvocation invocation) throws Throwable {
            decorateArguments(invocation.getMethod().getName(), invocation.getArguments(), properties, listener);
            return invocation.proceed();
        }
    }
}
