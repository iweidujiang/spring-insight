package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.springframework.kafka.config.AbstractKafkaListenerContainerFactory;
import org.springframework.kafka.listener.BatchInterceptor;
import org.springframework.kafka.listener.RecordInterceptor;

import java.lang.reflect.Field;

/**
 * 往 Kafka 监听容器工厂挂消费拦截器：单条与批量各一条，并保留用户已经设置的拦截器。
 *
 * @author 苏渡苇
 * @since 2026-12-06
 */
public final class InsightKafkaListenerInterceptors {

    private InsightKafkaListenerInterceptors() {
    }

    /**
     * 幂等安装。已安装时不再包一层。
     *
     * @param factory  监听容器工厂
     * @param listener 上报
     * @param props    配置
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void install(AbstractKafkaListenerContainerFactory<?, ?, ?> factory,
                               SpanReportingListener listener,
                               InsightBoot2Properties props) {
        if (factory == null) {
            return;
        }
        installTyped((AbstractKafkaListenerContainerFactory) factory, listener, props);
    }

    private static <K, V> void installTyped(AbstractKafkaListenerContainerFactory<?, K, V> factory,
                                            SpanReportingListener listener,
                                            InsightBoot2Properties props) {
        RecordInterceptor<K, V> records = readField(factory, "recordInterceptor");
        if (!(records instanceof InsightKafkaRecordInterceptor)) {
            factory.setRecordInterceptor(new InsightKafkaRecordInterceptor<>(records, listener, props));
        }
        BatchInterceptor<K, V> batches = readField(factory, "batchInterceptor");
        if (!(batches instanceof InsightKafkaBatchInterceptor)) {
            factory.setBatchInterceptor(new InsightKafkaBatchInterceptor<>(batches, listener, props));
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T readField(Object target, String name) {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return (T) field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            } catch (IllegalAccessException ex) {
                return null;
            }
        }
        return null;
    }

    /**
     * 单条消费拦截。Span 在 {@code afterRecord} 结束，这样监听方法执行期间栈上有父 Span。
     *
     * @param <K> 键
     * @param <V> 值
     */
    static final class InsightKafkaRecordInterceptor<K, V> implements RecordInterceptor<K, V> {

        private final RecordInterceptor<K, V> delegate;
        private final SpanReportingListener listener;
        private final InsightBoot2Properties props;

        InsightKafkaRecordInterceptor(RecordInterceptor<K, V> delegate,
                                      SpanReportingListener listener,
                                      InsightBoot2Properties props) {
            this.delegate = delegate;
            this.listener = listener;
            this.props = props;
        }

        @Override
        public ConsumerRecord<K, V> intercept(ConsumerRecord<K, V> record) {
            return intercept(record, null);
        }

        @Override
        public ConsumerRecord<K, V> intercept(ConsumerRecord<K, V> record, Consumer<K, V> consumer) {
            if (!tracingOn()) {
                return delegate == null ? record : delegate.intercept(record, consumer);
            }
            InsightKafkaSupport.beginConsume(record, props);
            if (delegate == null) {
                return record;
            }
            try {
                return delegate.intercept(record, consumer);
            } catch (RuntimeException ex) {
                InsightKafkaSupport.noteConsumeFailure(ex);
                throw ex;
            }
        }

        @Override
        public void success(ConsumerRecord<K, V> record, Consumer<K, V> consumer) {
            if (delegate != null) {
                delegate.success(record, consumer);
            }
        }

        @Override
        public void failure(ConsumerRecord<K, V> record, Exception exception, Consumer<K, V> consumer) {
            InsightKafkaSupport.noteConsumeFailure(exception);
            if (delegate != null) {
                delegate.failure(record, exception, consumer);
            }
        }

        @Override
        public void afterRecord(ConsumerRecord<K, V> record, Consumer<K, V> consumer) {
            try {
                if (delegate != null) {
                    delegate.afterRecord(record, consumer);
                }
            } finally {
                InsightKafkaSupport.finishConsume(listener);
            }
        }

        @Override
        public void setupThreadState(Consumer<?, ?> consumer) {
            if (delegate != null) {
                delegate.setupThreadState(consumer);
            }
        }

        @Override
        public void clearThreadState(Consumer<?, ?> consumer) {
            if (delegate != null) {
                delegate.clearThreadState(consumer);
            }
        }

        private boolean tracingOn() {
            return props != null && props.isEnabled() && props.isKafkaTracingEnabled();
        }
    }

    /**
     * 批量消费拦截。容器在返回 {@code null} 时不一定再回调成功或失败，所以这里当场结束 Span。
     *
     * @param <K> 键
     * @param <V> 值
     */
    static final class InsightKafkaBatchInterceptor<K, V> implements BatchInterceptor<K, V> {

        private final BatchInterceptor<K, V> delegate;
        private final SpanReportingListener listener;
        private final InsightBoot2Properties props;

        InsightKafkaBatchInterceptor(BatchInterceptor<K, V> delegate,
                                     SpanReportingListener listener,
                                     InsightBoot2Properties props) {
            this.delegate = delegate;
            this.listener = listener;
            this.props = props;
        }

        @Override
        public ConsumerRecords<K, V> intercept(ConsumerRecords<K, V> records, Consumer<K, V> consumer) {
            if (!tracingOn()) {
                return delegate == null ? records : delegate.intercept(records, consumer);
            }
            InsightKafkaSupport.beginConsumeBatch(records, props);
            if (delegate == null) {
                return records;
            }
            try {
                ConsumerRecords<K, V> next = delegate.intercept(records, consumer);
                if (next == null) {
                    InsightKafkaSupport.finishConsume(listener);
                }
                return next;
            } catch (RuntimeException ex) {
                InsightKafkaSupport.noteConsumeFailure(ex);
                InsightKafkaSupport.finishConsume(listener);
                throw ex;
            }
        }

        @Override
        public void success(ConsumerRecords<K, V> records, Consumer<K, V> consumer) {
            try {
                if (delegate != null) {
                    delegate.success(records, consumer);
                }
            } finally {
                InsightKafkaSupport.finishConsume(listener);
            }
        }

        @Override
        public void failure(ConsumerRecords<K, V> records, Exception exception, Consumer<K, V> consumer) {
            InsightKafkaSupport.noteConsumeFailure(exception);
            try {
                if (delegate != null) {
                    delegate.failure(records, exception, consumer);
                }
            } finally {
                InsightKafkaSupport.finishConsume(listener);
            }
        }

        @Override
        public void setupThreadState(Consumer<?, ?> consumer) {
            if (delegate != null) {
                delegate.setupThreadState(consumer);
            }
        }

        @Override
        public void clearThreadState(Consumer<?, ?> consumer) {
            if (delegate != null) {
                delegate.clearThreadState(consumer);
            }
        }

        private boolean tracingOn() {
            return props != null && props.isEnabled() && props.isKafkaTracingEnabled();
        }
    }
}
