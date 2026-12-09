package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.NameMatchMethodPointcut;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.util.StringUtils;

import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 包装 {@link KafkaTemplate} 的发送，并在生产者工厂上挂消息头拦截器。
 *
 * @author 苏渡苇
 * @since 2026-12-06
 */
public final class InsightKafkaProxies {

    private InsightKafkaProxies() {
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
            if (advisor.getAdvice() instanceof InsightKafkaPublishInterceptor) {
                return true;
            }
        }
        return false;
    }

    /**
     * 包装 {@link KafkaTemplate}：拦截 {@code send} / {@code sendDefault}。
     *
     * @param template 原始模板
     * @param listener 上报
     * @param props    配置
     * @return 代理后的模板
     */
    public static KafkaTemplate<?, ?> wrap(KafkaTemplate<?, ?> template,
                                           SpanReportingListener listener,
                                           InsightBoot2Properties props) {
        if (template == null || isInsightWrapped(template)) {
            return template;
        }
        ProxyFactory proxyFactory = new ProxyFactory();
        proxyFactory.setTarget(template);
        proxyFactory.setProxyTargetClass(true);
        NameMatchMethodPointcut pointcut = new NameMatchMethodPointcut();
        pointcut.setMappedNames("send", "sendDefault");
        proxyFactory.addAdvisor(new DefaultPointcutAdvisor(
                pointcut, new InsightKafkaPublishInterceptor(listener, props)));
        return (KafkaTemplate<?, ?>) proxyFactory.getProxy(template.getClass().getClassLoader());
    }

    /**
     * 把消息头拦截器类名追加到生产者配置。已包含时不重复追加。
     *
     * @param factory 生产者工厂
     */
    public static void installHeaderInterceptor(DefaultKafkaProducerFactory<?, ?> factory) {
        if (factory == null) {
            return;
        }
        Map<String, Object> configs = factory.getConfigurationProperties();
        Object current = configs == null ? null : configs.get(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG);
        String name = InsightKafkaHeaderInterceptor.class.getName();
        if (containsInterceptor(current, name)) {
            return;
        }
        Object merged;
        if (current instanceof Collection) {
            List<Object> copy = new ArrayList<Object>((Collection<?>) current);
            copy.add(name);
            merged = copy;
        } else if (current instanceof String && StringUtils.hasText((String) current)) {
            merged = (String) current + "," + name;
        } else {
            merged = name;
        }
        factory.updateConfigs(Collections.<String, Object>singletonMap(
                ProducerConfig.INTERCEPTOR_CLASSES_CONFIG, merged));
    }

    private static boolean containsInterceptor(Object current, String name) {
        if (current instanceof Collection) {
            for (Object item : (Collection<?>) current) {
                if (item != null && name.equals(String.valueOf(item).trim())) {
                    return true;
                }
            }
            return false;
        }
        if (current instanceof String) {
            for (String part : ((String) current).split(",")) {
                if (name.equals(part.trim())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 发送方法拦截：创建 CLIENT Span，不压栈；异步结果完成后再上报。
     */
    static final class InsightKafkaPublishInterceptor implements MethodInterceptor {

        private final SpanReportingListener listener;
        private final InsightBoot2Properties props;

        InsightKafkaPublishInterceptor(SpanReportingListener listener, InsightBoot2Properties props) {
            this.listener = listener;
            this.props = props;
        }

        @Override
        public Object invoke(MethodInvocation invocation) throws Throwable {
            if (props == null || !props.isEnabled() || !props.isKafkaTracingEnabled()) {
                return invocation.proceed();
            }
            String topic = InsightKafkaSupport.resolveTopic(invocation.getArguments());
            if (!StringUtils.hasText(topic) && invocation.getThis() instanceof KafkaTemplate) {
                topic = ((KafkaTemplate<?, ?>) invocation.getThis()).getDefaultTopic();
            }
            Optional<TraceSpan> span = InsightKafkaSupport.beginPublish(topic, props);
            long start = System.currentTimeMillis();
            try {
                Object result = invocation.proceed();
                InsightKafkaSupport.finishAfterSend(span, result, props, listener, start);
                return result;
            } catch (Throwable error) {
                InsightKafkaSupport.endPublish(span, unwrap(error), props, listener, start);
                throw error;
            } finally {
                InsightKafkaSupport.clearCurrent();
            }
        }

        private static Throwable unwrap(Throwable error) {
            if (error instanceof InvocationTargetException
                    && ((InvocationTargetException) error).getCause() != null) {
                return ((InvocationTargetException) error).getCause();
            }
            return error;
        }
    }
}
