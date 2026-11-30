package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.aopalliance.aop.Advice;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.config.AbstractRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.NameMatchMethodPointcut;

import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.Optional;

/**
 * 包装 {@link RabbitTemplate}（生产）并挂接 Listener 容器工厂 advice（消费）。
 *
 * @author 苏渡苇
 * @since 2026-11-30
 */
public final class InsightRabbitProxies {

    private InsightRabbitProxies() {
    }

    /**
     * 是否已由本类包装。
     *
     * @param bean 候选 Bean
     * @return true 表示已是本代理
     */
    public static boolean isInsightWrapped(Object bean) {
        if (!(bean instanceof Advised)) {
            return false;
        }
        Advised advised = (Advised) bean;
        for (Advisor advisor : advised.getAdvisors()) {
            if (advisor.getAdvice() instanceof InsightRabbitPublishInterceptor) {
                return true;
            }
        }
        return false;
    }

    /**
     * 包装 RabbitTemplate：挂载消息头注入 + 发布方法拦截。
     *
     * @param template 原始模板
     * @param listener 上报
     * @param props    配置
     * @return 代理后的模板
     */
    public static RabbitTemplate wrap(RabbitTemplate template,
                                      final SpanReportingListener listener,
                                      final InsightBoot2Properties props) {
        if (template == null || isInsightWrapped(template)) {
            return template;
        }
        template.addBeforePublishPostProcessors(new MessagePostProcessor() {
            @Override
            public Message postProcessMessage(Message message) {
                TraceSpan span = InsightRabbitSupport.currentPublishSpan();
                if (span != null) {
                    InsightRabbitSupport.injectTraceparent(message, span, props);
                }
                return message;
            }
        });

        ProxyFactory proxyFactory = new ProxyFactory();
        proxyFactory.setTarget(template);
        proxyFactory.setProxyTargetClass(true);
        NameMatchMethodPointcut pointcut = new NameMatchMethodPointcut();
        pointcut.setMappedNames(
                "send",
                "convertAndSend",
                "sendAndReceive",
                "convertSendAndReceive",
                "convertSendAndReceiveAsType");
        proxyFactory.addAdvisor(new DefaultPointcutAdvisor(
                pointcut, new InsightRabbitPublishInterceptor(listener, props)));
        return (RabbitTemplate) proxyFactory.getProxy(template.getClass().getClassLoader());
    }

    /**
     * 是否已在 Listener 容器工厂挂上消费 advice。
     *
     * @param factory 容器工厂
     * @return true 表示已安装
     */
    public static boolean isConsumeAdviceInstalled(AbstractRabbitListenerContainerFactory<?> factory) {
        if (factory == null) {
            return false;
        }
        Advice[] chain = factory.getAdviceChain();
        if (chain == null) {
            return false;
        }
        for (Advice advice : chain) {
            if (advice instanceof InsightRabbitConsumeInterceptor) {
                return true;
            }
        }
        return false;
    }

    /**
     * 向容器工厂追加消费端 advice（幂等）。
     *
     * @param factory  容器工厂
     * @param listener 上报
     * @param props    配置
     */
    public static void installConsumeAdvice(AbstractRabbitListenerContainerFactory<?> factory,
                                            SpanReportingListener listener,
                                            InsightBoot2Properties props) {
        if (factory == null || isConsumeAdviceInstalled(factory)) {
            return;
        }
        InsightRabbitConsumeInterceptor interceptor = new InsightRabbitConsumeInterceptor(listener, props);
        Advice[] existing = factory.getAdviceChain();
        if (existing == null || existing.length == 0) {
            factory.setAdviceChain(new Advice[]{interceptor});
            return;
        }
        Advice[] merged = Arrays.copyOf(existing, existing.length + 1);
        merged[existing.length] = interceptor;
        factory.setAdviceChain(merged);
    }

    /**
     * 发布方法拦截：创建 CLIENT Span，不压栈。
     */
    static final class InsightRabbitPublishInterceptor implements MethodInterceptor {

        private final SpanReportingListener listener;
        private final InsightBoot2Properties props;

        InsightRabbitPublishInterceptor(SpanReportingListener listener, InsightBoot2Properties props) {
            this.listener = listener;
            this.props = props;
        }

        @Override
        public Object invoke(MethodInvocation invocation) throws Throwable {
            if (props == null || !props.isEnabled() || !props.isRabbitTracingEnabled()) {
                return invocation.proceed();
            }
            Object[] args = invocation.getArguments();
            String[] dest = InsightRabbitSupport.resolveExchangeAndRoutingKey(args);
            Optional<TraceSpan> span = InsightRabbitSupport.beginPublish(dest[0], dest[1], props);
            if (span.isPresent()) {
                injectIntoMessageArgs(args, span.get());
            }
            long start = System.currentTimeMillis();
            try {
                Object result = invocation.proceed();
                InsightRabbitSupport.endPublish(span, null, props, listener, start);
                return result;
            } catch (Throwable error) {
                InsightRabbitSupport.endPublish(span, unwrap(error), props, listener, start);
                throw error;
            }
        }

        private void injectIntoMessageArgs(Object[] args, TraceSpan span) {
            if (args == null) {
                return;
            }
            for (Object arg : args) {
                if (arg instanceof Message) {
                    Message message = (Message) arg;
                    InsightRabbitSupport.injectTraceparent(message, span, props);
                }
            }
        }

        private static Throwable unwrap(Throwable error) {
            if (error instanceof InvocationTargetException) {
                InvocationTargetException ite = (InvocationTargetException) error;
                if (ite.getCause() != null) {
                    return ite.getCause();
                }
            }
            return error;
        }
    }

    /**
     * {@code @RabbitListener} 消费拦截：创建 CONSUMER Span 并压栈。
     */
    static final class InsightRabbitConsumeInterceptor implements MethodInterceptor {

        private final SpanReportingListener listener;
        private final InsightBoot2Properties props;

        InsightRabbitConsumeInterceptor(SpanReportingListener listener, InsightBoot2Properties props) {
            this.listener = listener;
            this.props = props;
        }

        @Override
        public Object invoke(MethodInvocation invocation) throws Throwable {
            if (props == null || !props.isEnabled() || !props.isRabbitTracingEnabled()) {
                return invocation.proceed();
            }
            Message message = extractMessage(invocation.getArguments());
            Optional<TraceSpan> span = InsightRabbitSupport.beginConsume(message, props);
            try {
                Object result = invocation.proceed();
                InsightRabbitSupport.endConsume(span, null, listener);
                return result;
            } catch (Throwable error) {
                InsightRabbitSupport.endConsume(span, unwrap(error), listener);
                throw error;
            }
        }

        private static Message extractMessage(Object[] args) {
            if (args == null) {
                return null;
            }
            for (Object arg : args) {
                if (arg instanceof Message) {
                    return (Message) arg;
                }
            }
            return null;
        }

        private static Throwable unwrap(Throwable error) {
            if (error instanceof InvocationTargetException) {
                InvocationTargetException ite = (InvocationTargetException) error;
                if (ite.getCause() != null) {
                    return ite.getCause();
                }
            }
            return error;
        }
    }
}