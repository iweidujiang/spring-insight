package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.context.W3cTracePropagator;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.listener.BatchInterceptor;
import org.springframework.kafka.listener.RecordInterceptor;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Kafka 消费追踪：单条延续上游 Trace，批量只在整批同一条 Trace 时延续。
 *
 * @author 苏渡苇
 * @since 2026-12-06
 */
@ExtendWith(MockitoExtension.class)
class InsightKafkaConsumeTest {

    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String PARENT = "00f067aa0ba902b7";
    private static final String OTHER_TRACE = "11111111111111111111111111111111";

    @Mock
    private SpanReportingListener listener;

    private InsightBoot2Properties properties;

    /**
     * 打开消费追踪与透传。
     */
    @BeforeEach
    void setUp() {
        properties = new InsightBoot2Properties();
        properties.setEnabled(true);
        properties.setKafkaTracingEnabled(true);
        properties.setHttpTracePropagationEnabled(true);
        properties.setSampleRate(1.0d);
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
     * 单条消息能接上生产端写入的 traceparent，监听期间栈上有父 Span。
     */
    @Test
    void record_continuesTraceparent() {
        ConsumerRecord<String, String> record = record("orders", 0, traceparent(TRACE, PARENT));
        InsightKafkaSupport.beginConsume(record, properties);
        assertEquals(1, TraceContext.getStackDepth());
        assertEquals(TRACE, TraceContext.currentSpan().get().getTraceId());
        InsightKafkaSupport.finishConsume(listener);
        TraceSpan reported = reported();
        assertEquals("CONSUMER", reported.getSpanKind());
        assertEquals("KAFKA", reported.getComponent());
        assertEquals("KAFKA CONSUME orders", reported.getOperationName());
        assertEquals(TRACE, reported.getTraceId());
        assertEquals(PARENT, reported.getParentSpanId());
        assertEquals("process", reported.getTags().get("messaging.operation"));
        assertEquals("w3c", reported.getTags().get("insight.propagation"));
        assertEquals(0, TraceContext.getStackDepth());
    }

    /**
     * 没有消息头时新开一条入口，成功也会上报。
     */
    @Test
    void record_withoutHeader_startsNewTrace() {
        InsightKafkaSupport.beginConsume(record("orders", 0, null), properties);
        InsightKafkaSupport.finishConsume(listener);
        TraceSpan reported = reported();
        assertNotEquals(TRACE, reported.getTraceId());
        assertNull(reported.getTags().get("insight.propagation"));
        assertEquals("orders", reported.getTags().get("messaging.destination"));
    }

    /**
     * 监听抛错时仍上报，并清掉栈。
     */
    @Test
    void record_error_reportsAndClears() {
        InsightKafkaSupport.beginConsume(record("orders", 0, null), properties);
        InsightKafkaSupport.noteConsumeFailure(new IllegalStateException("handler failed"));
        InsightKafkaSupport.finishConsume(listener);
        TraceSpan reported = reported();
        assertEquals("KAFKA_ERROR", reported.getErrorCode());
        assertEquals("handler failed", reported.getErrorMessage());
        assertEquals(0, TraceContext.getStackDepth());
    }

    /**
     * 开关关闭时不产生 Span，也不清掉已有栈。
     */
    @Test
    void flagOff_keepsExistingStack() {
        TraceContext.startSpan("HTTP POST /order");
        properties.setKafkaTracingEnabled(false);
        assertEquals(true, !InsightKafkaSupport.beginConsume(record("orders", 0, null), properties).isPresent());
        verify(listener, never()).reportSpan(org.mockito.ArgumentMatchers.any());
        assertEquals(1, TraceContext.getStackDepth());
    }

    /**
     * 整批同一条 Trace 时接上；条数写在标签里。
     */
    @Test
    void batch_sameTrace_continues() {
        ConsumerRecords<String, String> records = batch(
                record("orders", 0, traceparent(TRACE, PARENT)),
                record("orders", 1, traceparent(TRACE, "aaaaaaaaaaaaaaaa")));
        InsightKafkaSupport.beginConsumeBatch(records, properties);
        InsightKafkaSupport.finishConsume(listener);
        TraceSpan reported = reported();
        assertEquals(TRACE, reported.getTraceId());
        assertEquals(PARENT, reported.getParentSpanId());
        assertEquals("2", reported.getTags().get("messaging.kafka.batch_size"));
        assertEquals("continued", reported.getTags().get("messaging.kafka.batch_trace"));
        assertEquals("w3c", reported.getTags().get("insight.propagation"));
    }

    /**
     * 一批里 Trace 不一致时新开，不挂到其中任何一条上。
     */
    @Test
    void batch_mixedTraces_startsNew() {
        ConsumerRecords<String, String> records = batch(
                record("orders", 0, traceparent(TRACE, PARENT)),
                record("orders", 1, traceparent(OTHER_TRACE, PARENT)));
        InsightKafkaSupport.beginConsumeBatch(records, properties);
        InsightKafkaSupport.finishConsume(listener);
        TraceSpan reported = reported();
        assertNotEquals(TRACE, reported.getTraceId());
        assertNotEquals(OTHER_TRACE, reported.getTraceId());
        assertEquals("mixed", reported.getTags().get("messaging.kafka.batch_trace"));
        assertNull(reported.getTags().get("insight.propagation"));
    }

    /**
     * 一批里只有部分记录有头时不延续。
     */
    @Test
    void batch_partialHeaders_startsNew() {
        ConsumerRecords<String, String> records = batch(
                record("orders", 0, traceparent(TRACE, PARENT)),
                record("orders", 1, null));
        InsightKafkaSupport.beginConsumeBatch(records, properties);
        InsightKafkaSupport.finishConsume(listener);
        TraceSpan reported = reported();
        assertNotEquals(TRACE, reported.getTraceId());
        assertEquals("partial", reported.getTags().get("messaging.kafka.batch_trace"));
    }

    /**
     * 容器工厂会包住用户原来的拦截器，重复安装不会再包一层。
     */
    @Test
    void install_wrapsExistingInterceptorOnce() throws Exception {
        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        AtomicInteger recordCalls = new AtomicInteger();
        AtomicInteger batchCalls = new AtomicInteger();
        factory.setRecordInterceptor(record -> {
            recordCalls.incrementAndGet();
            return record;
        });
        factory.setBatchInterceptor((records, consumer) -> {
            batchCalls.incrementAndGet();
            return records;
        });
        InsightKafkaListenerInterceptors.install(factory, listener, properties);
        InsightKafkaListenerInterceptors.install(factory, listener, properties);

        RecordInterceptor<String, String> records = read(factory, "recordInterceptor");
        ConsumerRecord<String, String> record = record("orders", 0, traceparent(TRACE, PARENT));
        records.intercept(record, null);
        assertEquals(1, TraceContext.getStackDepth());
        records.afterRecord(record, null);
        assertEquals(TRACE, reported().getTraceId());
        assertEquals(1, recordCalls.get());

        BatchInterceptor<String, String> batches = read(factory, "batchInterceptor");
        ConsumerRecords<String, String> batch = batch(record("orders", 0, null), record("orders", 1, null));
        batches.intercept(batch, null);
        batches.success(batch, null);
        assertEquals(1, batchCalls.get());
        assertEquals("none", reported().getTags().get("messaging.kafka.batch_trace"));
    }

    private TraceSpan reported() {
        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        org.mockito.Mockito.clearInvocations(listener);
        return captor.getValue();
    }

    private static ConsumerRecord<String, String> record(String topic, int partition, String traceparent) {
        ConsumerRecord<String, String> record = new ConsumerRecord<>(topic, partition, 0L, "k", "v");
        if (traceparent != null) {
            record.headers().add(W3cTracePropagator.TRACEPARENT_HEADER, traceparent.getBytes(StandardCharsets.UTF_8));
        }
        return record;
    }

    private static String traceparent(String traceId, String spanId) {
        return "00-" + traceId + "-" + spanId + "-01";
    }

    @SafeVarargs
    private static ConsumerRecords<String, String> batch(ConsumerRecord<String, String>... records) {
        Map<TopicPartition, List<ConsumerRecord<String, String>>> grouped = new java.util.LinkedHashMap<>();
        for (ConsumerRecord<String, String> record : records) {
            grouped.computeIfAbsent(new TopicPartition(record.topic(), record.partition()), key -> new java.util.ArrayList<>())
                    .add(record);
        }
        return new ConsumerRecords<>(grouped);
    }

    @SuppressWarnings("unchecked")
    private static <T> T read(Object target, String name) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return (T) field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
