package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.context.W3cTracePropagator;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.util.concurrent.SettableListenableFuture;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Kafka 生产追踪：Topic 解析、慢阈值、错误上报与 traceparent 写入。
 *
 * @author 苏渡苇
 * @since 2026-12-06
 */
@ExtendWith(MockitoExtension.class)
class InsightKafkaSupportTest {

    @Mock
    private SpanReportingListener listener;

    private InsightBoot2Properties properties;

    /**
     * 打开生产追踪与透传。
     */
    @BeforeEach
    void setUp() {
        properties = new InsightBoot2Properties();
        properties.setEnabled(true);
        properties.setKafkaTracingEnabled(true);
        properties.setKafkaSlowThresholdMs(0L);
        properties.setHttpTracePropagationEnabled(true);
        TraceContext.clear();
        InsightKafkaSupport.clearCurrent();
    }

    /**
     * 清掉线程上的链路。
     */
    @AfterEach
    void tearDown() {
        TraceContext.clear();
        InsightKafkaSupport.clearCurrent();
    }

    /**
     * 字符串、记录和 Spring Message 都能取出 Topic。
     */
    @Test
    void resolveTopicFromSendArguments() {
        assertEquals("orders", InsightKafkaSupport.resolveTopic(new Object[]{"orders", "k", "v"}));
        assertEquals("records", InsightKafkaSupport.resolveTopic(
                new Object[]{new ProducerRecord<>("records", "k", "v")}));
        assertEquals("msgs", InsightKafkaSupport.resolveTopic(new Object[]{
                MessageBuilder.withPayload("v").setHeader(KafkaHeaders.TOPIC, "msgs").build()
        }));
        assertEquals("", InsightKafkaSupport.resolveTopic(new Object[]{Integer.valueOf(1)}));
    }

    /**
     * 出错必报；成功受慢阈值约束。
     */
    @Test
    void shouldReport_errorAlways_thresholdFiltersSuccess() {
        assertTrue(InsightKafkaSupport.shouldReport(properties, 1L, true));
        assertTrue(InsightKafkaSupport.shouldReport(properties, 1L, false));
        properties.setKafkaSlowThresholdMs(500L);
        assertFalse(InsightKafkaSupport.shouldReport(properties, 100L, false));
        assertTrue(InsightKafkaSupport.shouldReport(properties, 500L, false));
        assertTrue(InsightKafkaSupport.shouldReport(properties, 1L, true));
    }

    /**
     * 没有进行中的请求时不产生 Span。
     */
    @Test
    void noParent_skips() {
        assertTrue(!InsightKafkaSupport.beginPublish("orders", properties).isPresent());
        verify(listener, never()).reportSpan(org.mockito.ArgumentMatchers.any());
    }

    /**
     * 开关关闭时不产生 Span。
     */
    @Test
    void flagOff_skips() {
        TraceContext.startSpan("HTTP POST /order");
        properties.setKafkaTracingEnabled(false);
        assertTrue(!InsightKafkaSupport.beginPublish("orders", properties).isPresent());
        assertEquals(1, TraceContext.getStackDepth());
    }

    /**
     * 成功发送上报 CLIENT Span，且不压栈。
     */
    @Test
    void success_reportsClientSpanWithoutPushingStack() {
        TraceContext.startSpan("HTTP POST /order");
        Optional<TraceSpan> span = InsightKafkaSupport.beginPublish("orders", properties);
        InsightKafkaSupport.finishAfterSend(span, "sync", properties, listener, System.currentTimeMillis());
        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        TraceSpan reported = captor.getValue();
        assertEquals("CLIENT", reported.getSpanKind());
        assertEquals("KAFKA", reported.getComponent());
        assertEquals("KAFKA PRODUCE orders", reported.getOperationName());
        assertEquals("orders", reported.getTags().get("messaging.destination"));
        assertEquals("kafka", reported.getTags().get("messaging.system"));
        assertEquals("publish", reported.getTags().get("messaging.operation"));
        assertEquals(1, TraceContext.getStackDepth());
    }

    /**
     * 异步失败仍上报错误。
     */
    @Test
    void asyncFailure_reportsError() {
        TraceContext.startSpan("HTTP POST /order");
        Optional<TraceSpan> span = InsightKafkaSupport.beginPublish("orders", properties);
        CompletableFuture<Object> future = new CompletableFuture<>();
        InsightKafkaSupport.finishAfterSend(span, future, properties, listener, System.currentTimeMillis());
        verify(listener, never()).reportSpan(org.mockito.ArgumentMatchers.any());
        future.completeExceptionally(new IllegalStateException("broker down"));
        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        assertEquals("KAFKA_ERROR", captor.getValue().getErrorCode());
        assertTrue(captor.getValue().getErrorMessage().contains("broker down"));
    }

    /**
     * Boot 2.7 的发送结果是 ListenableFuture，完成后再上报。
     */
    @Test
    void listenableFuture_reportsAfterSuccess() {
        TraceContext.startSpan("HTTP POST /order");
        Optional<TraceSpan> span = InsightKafkaSupport.beginPublish("orders", properties);
        SettableListenableFuture<Object> future = new SettableListenableFuture<Object>();
        InsightKafkaSupport.finishAfterSend(span, future, properties, listener, System.currentTimeMillis());
        verify(listener, never()).reportSpan(org.mockito.ArgumentMatchers.any());
        future.set("ok");
        verify(listener).reportSpan(org.mockito.ArgumentMatchers.any());
    }

    /**
     * 开启透传时写入 traceparent，已有同名头则不覆盖。
     */
    @Test
    void injectTraceparent_writesHeaderOnce() {
        TraceContext.startSpan("HTTP POST /order");
        Optional<TraceSpan> span = InsightKafkaSupport.beginPublish("orders", properties);
        ProducerRecord<String, String> record = new ProducerRecord<>("orders", "k", "v");
        InsightKafkaSupport.injectTraceparent(record, span.get(), properties);
        String first = header(record, W3cTracePropagator.TRACEPARENT_HEADER);
        assertTrue(first.startsWith("00-"));
        InsightKafkaSupport.injectTraceparent(record, span.get(), properties);
        assertEquals(1, countHeader(record, W3cTracePropagator.TRACEPARENT_HEADER));
        assertEquals("w3c", span.get().getTags().get("insight.propagation"));
    }

    /**
     * 关闭透传时不写消息头。
     */
    @Test
    void injectTraceparent_skippedWhenPropagationOff() {
        TraceContext.startSpan("HTTP POST /order");
        properties.setHttpTracePropagationEnabled(false);
        Optional<TraceSpan> span = InsightKafkaSupport.beginPublish("orders", properties);
        ProducerRecord<String, String> record = new ProducerRecord<>("orders", "k", "v");
        InsightKafkaSupport.injectTraceparent(record, span.get(), properties);
        assertNull(header(record, W3cTracePropagator.TRACEPARENT_HEADER));
    }

    /**
     * 拦截器能读到当前发送 Span 并写入消息头。
     */
    @Test
    void headerInterceptor_usesCurrentSpan() {
        TraceContext.startSpan("HTTP POST /order");
        InsightKafkaSupport.beginPublish("orders", properties);
        ProducerRecord<Object, Object> record = new ProducerRecord<>("orders", "k", "v");
        ProducerRecord<Object, Object> out = new InsightKafkaHeaderInterceptor().onSend(record);
        assertEquals(record, out);
        assertTrue(header(record, W3cTracePropagator.TRACEPARENT_HEADER).startsWith("00-"));
        InsightKafkaSupport.clearCurrent();
        ProducerRecord<Object, Object> later = new ProducerRecord<>("orders", "k", "v");
        new InsightKafkaHeaderInterceptor().onSend(later);
        assertNull(header(later, W3cTracePropagator.TRACEPARENT_HEADER));
    }

    /**
     * 生产者工厂会带上消息头拦截器，重复安装不会叠两次。
     */
    @Test
    void installHeaderInterceptor_appendsOnce() {
        Map<String, Object> configs = new HashMap<>();
        configs.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "localhost:9092");
        configs.put(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG, "org.example.OtherInterceptor");
        DefaultKafkaProducerFactory<String, String> factory = new DefaultKafkaProducerFactory<>(configs);
        InsightKafkaProxies.installHeaderInterceptor(factory);
        InsightKafkaProxies.installHeaderInterceptor(factory);
        String value = String.valueOf(factory.getConfigurationProperties()
                .get(ProducerConfig.INTERCEPTOR_CLASSES_CONFIG));
        assertTrue(value.contains("org.example.OtherInterceptor"));
        assertEquals(1, countOccurrences(value, InsightKafkaHeaderInterceptor.class.getName()));
    }

    private static String header(ProducerRecord<?, ?> record, String key) {
        Header header = record.headers().lastHeader(key);
        if (header == null || header.value() == null) {
            return null;
        }
        return new String(header.value(), StandardCharsets.UTF_8);
    }

    private static int countHeader(ProducerRecord<?, ?> record, String key) {
        int count = 0;
        for (Header header : record.headers()) {
            if (header != null && key.equals(header.key())) {
                count++;
            }
        }
        return count;
    }

    private static int countOccurrences(String text, String token) {
        int count = 0;
        int from = 0;
        while (from >= 0) {
            int found = text.indexOf(token, from);
            if (found < 0) {
                return count;
            }
            count++;
            from = found + token.length();
        }
        return count;
    }
}
