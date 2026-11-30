package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.aopalliance.intercept.MethodInvocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * RabbitTemplate 包装与 Listener 消费 advice。
 *
 * @author 苏渡苇
 * @since 2026-11-30
 */
@ExtendWith(MockitoExtension.class)
public class InsightRabbitProxiesTest {

    @Mock
    private SpanReportingListener listener;

    private InsightBoot2Properties properties;

    @BeforeEach
    public void setUp() {
        properties = new InsightBoot2Properties();
        properties.setEnabled(true);
        properties.setRabbitTracingEnabled(true);
        properties.setRabbitSlowThresholdMs(0L);
        TraceContext.clear();
    }

    @AfterEach
    public void tearDown() {
        TraceContext.clear();
    }

    @Test
    public void wrap_isIdempotent() {
        RabbitTemplate template = new RabbitTemplate();
        RabbitTemplate wrapped = InsightRabbitProxies.wrap(template, listener, properties);
        assertTrue(InsightRabbitProxies.isInsightWrapped(wrapped));
        assertSame(wrapped, InsightRabbitProxies.wrap(wrapped, listener, properties));
    }

    @Test
    public void convertAndSend_errorReportsClientSpan() {
        ConnectionFactory connectionFactory = mock(ConnectionFactory.class);
        doThrow(new AmqpException("no broker")).when(connectionFactory).createConnection();
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        RabbitTemplate wrapped = InsightRabbitProxies.wrap(template, listener, properties);

        TraceContext.startSpan("HTTP POST /order");
        assertThrows(AmqpException.class, new org.junit.jupiter.api.function.Executable() {
            @Override
            public void execute() throws Throwable {
                wrapped.convertAndSend("orders", "created", "payload");
            }
        });

        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        TraceSpan span = captor.getValue();
        assertTrue("CLIENT".equals(span.getSpanKind()));
        assertTrue("RABBITMQ".equals(span.getComponent()));
        assertTrue("RABBIT_ERROR".equals(span.getErrorCode()));
        assertTrue("orders".equals(span.getRemoteService()));
    }

    @Test
    public void installConsumeAdvice_isIdempotent() {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        InsightRabbitProxies.installConsumeAdvice(factory, listener, properties);
        assertTrue(InsightRabbitProxies.isConsumeAdviceInstalled(factory));
        int len = factory.getAdviceChain().length;
        InsightRabbitProxies.installConsumeAdvice(factory, listener, properties);
        assertEquals(len, factory.getAdviceChain().length);
    }

    @Test
    public void consumeAdvice_reportsConsumerSpan() throws Throwable {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        InsightRabbitProxies.installConsumeAdvice(factory, listener, properties);
        InsightRabbitProxies.InsightRabbitConsumeInterceptor advice =
                (InsightRabbitProxies.InsightRabbitConsumeInterceptor) factory.getAdviceChain()[0];

        MessageProperties mp = new MessageProperties();
        mp.setConsumerQueue("orders.q");
        Message message = new Message("payload".getBytes(), mp);
        MethodInvocation invocation = mock(MethodInvocation.class);
        when(invocation.getArguments()).thenReturn(new Object[]{null, message});
        when(invocation.proceed()).thenReturn(null);

        advice.invoke(invocation);

        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        TraceSpan span = captor.getValue();
        assertEquals("CONSUMER", span.getSpanKind());
        assertEquals("RABBITMQ", span.getComponent());
        assertEquals("orders.q", span.getRemoteService());
        assertEquals(0, TraceContext.getStackDepth());
    }
}