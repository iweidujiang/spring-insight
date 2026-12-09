package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.apache.kafka.clients.producer.ProducerInterceptor;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;

import java.util.Map;

/**
 * 在 Kafka 客户端真正发出记录前，把当前生产 Span 的 {@code traceparent} 写进消息头。
 * <p>由 Kafka 反射创建，因此必须是公开类。</p>
 *
 * @author 苏渡苇
 * @since 2026-12-06
 */
public class InsightKafkaHeaderInterceptor implements ProducerInterceptor<Object, Object> {

    /**
     * 发送前补消息头。没有进行中的生产 Span 时原样返回。
     *
     * @param record 即将发送的记录
     * @return 同一条记录
     */
    @Override
    public ProducerRecord<Object, Object> onSend(ProducerRecord<Object, Object> record) {
        TraceSpan span = InsightKafkaSupport.currentPublishSpan();
        if (span != null) {
            InsightKafkaSupport.injectTraceparent(record, span, InsightKafkaSupport.currentProperties());
        }
        return record;
    }

    /**
     * 确认回调不使用。
     *
     * @param metadata  分区元数据
     * @param exception 发送异常
     */
    @Override
    public void onAcknowledgement(RecordMetadata metadata, Exception exception) {
        // 成败由 KafkaTemplate 返回的 Future 上报
    }

    /**
     * 关闭时无额外资源。
     */
    @Override
    public void close() {
        // 无状态
    }

    /**
     * Kafka 传入的生产者配置。本拦截器不读取。
     *
     * @param configs 生产者配置
     */
    @Override
    public void configure(Map<String, ?> configs) {
        // 无状态
    }
}
