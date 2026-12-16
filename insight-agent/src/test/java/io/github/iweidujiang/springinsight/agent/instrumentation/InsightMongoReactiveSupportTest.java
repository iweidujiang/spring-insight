package io.github.iweidujiang.springinsight.agent.instrumentation;

import com.mongodb.ServerAddress;
import com.mongodb.connection.ClusterDescription;
import com.mongodb.connection.ServerDescription;
import com.mongodb.reactivestreams.client.FindPublisher;
import com.mongodb.reactivestreams.client.MongoClient;
import com.mongodb.reactivestreams.client.MongoCollection;
import io.github.iweidujiang.springinsight.agent.autoconfigure.InsightAgentAutoConfigurationImportSelector;
import io.github.iweidujiang.springinsight.agent.autoconfigure.InsightMongoAutoConfiguration;
import io.github.iweidujiang.springinsight.agent.autoconfigure.InsightMongoReactiveAutoConfiguration;
import io.github.iweidujiang.springinsight.agent.autoconfigure.InsightProperties;
import io.github.iweidujiang.springinsight.agent.context.ReactiveTraceHolder;
import io.github.iweidujiang.springinsight.agent.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotationMetadata;
import reactor.core.CoreSubscriber;
import reactor.util.context.Context;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MongoDB 响应式文档库：接上当前链路、慢阈值、错误，以及没有响应式驱动时不装配。
 *
 * @author 苏渡苇
 * @since 2026-12-16
 */
@ExtendWith(MockitoExtension.class)
class InsightMongoReactiveSupportTest {

    @Mock
    private SpanReportingListener listener;

    private InsightProperties properties;

    @BeforeEach
    void setUp() {
        properties = new InsightProperties();
        properties.setEnabled(true);
        properties.setMongoTracingEnabled(true);
        properties.setMongoSlowThresholdMs(0L);
        TraceContext.clear();
    }

    @AfterEach
    void tearDown() {
        TraceContext.clear();
    }

    @Test
    void subscribe_joinsThreadLocalTraceWithoutDocument() {
        TraceSpan parent = TraceContext.startSpan("HTTP POST /orders");
        collection(completing()).insertOne(secret()).subscribe(requesting());

        TraceSpan span = reported();
        assertEquals(parent.getTraceId(), span.getTraceId());
        assertEquals(parent.getSpanId(), span.getParentSpanId());
        assertEquals("MONGODB insertOne orders", span.getOperationName());
        assertEquals("insertOne", span.getTags().get("db.operation"));
        assertEquals("orders", span.getTags().get("db.collection"));
        assertDocumentAbsent(span);
        assertEquals(1, TraceContext.getStackDepth());
    }

    @Test
    void subscribe_joinsReactorContextAfterThreadHop() {
        TraceSpan parent = TraceContext.startSpan("HTTP GET /orders");
        Context context = ReactiveTraceHolder.write(Context.empty(), parent);
        TraceContext.clear();

        collection(completing()).insertOne(secret()).subscribe(new ContextSubscriber(context));

        TraceSpan span = reported();
        assertEquals(parent.getTraceId(), span.getTraceId());
        assertEquals(parent.getSpanId(), span.getParentSpanId());
        assertDocumentAbsent(span);
        assertEquals(0, TraceContext.getStackDepth());
    }

    @Test
    void error_reportsAndKeepsParent() {
        TraceSpan parent = TraceContext.startSpan("HTTP POST /orders");
        collection(failing()).insertOne(secret()).subscribe(requesting());

        TraceSpan span = reported();
        assertEquals(parent.getTraceId(), span.getTraceId());
        assertEquals("MONGODB_ERROR", span.getErrorCode());
        assertDocumentAbsent(span);
    }

    @Test
    void fastSuccess_skipsWhenAboveZeroThreshold() {
        properties.setMongoSlowThresholdMs(500L);
        TraceContext.startSpan("HTTP GET /orders");
        collection(completing()).insertOne(secret()).subscribe(requesting());
        verify(listener, never()).reportSpan(any());
    }

    @Test
    void noParent_skipsReport() {
        collection(completing()).insertOne(secret()).subscribe(requesting());
        verify(listener, never()).reportSpan(any());
    }

    @Test
    void find_reportsFindNotSubscribe() {
        TraceContext.startSpan("HTTP GET /orders");
        @SuppressWarnings("unchecked")
        MongoCollection<Document> raw = mock(MongoCollection.class);
        @SuppressWarnings("unchecked")
        FindPublisher<Document> found = mock(FindPublisher.class);
        when(raw.find(any(Bson.class))).thenReturn(found);
        doAnswer(invocation -> {
            Subscriber<Document> subscriber = invocation.getArgument(0);
            subscriber.onSubscribe(new Subscription() {
                private boolean done;

                @Override
                public void request(long n) {
                    if (!done && n > 0) {
                        done = true;
                        subscriber.onNext(secret());
                        subscriber.onComplete();
                    }
                }

                @Override
                public void cancel() {
                }
            });
            return null;
        }).when(found).subscribe(any());
        MongoCollection<Document> wrapped = InsightMongoReactiveProxies.wrapCollection(
                raw, "app", "orders", "mongodb", properties, listener);
        wrapped.find(secret()).subscribe(requesting());

        TraceSpan span = reported();
        assertEquals("find", span.getTags().get("db.operation"));
        assertDocumentAbsent(span);
    }

    @Test
    void reactiveConfigSkippedWhenDriverClassHidden() {
        InsightAgentAutoConfigurationImportSelector selector = selector(new ClassLoader(getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("com.mongodb.reactivestreams.")) {
                    throw new ClassNotFoundException(name);
                }
                return super.loadClass(name, resolve);
            }
        });
        String[] imports = selector.selectImports(mock(AnnotationMetadata.class));
        assertFalse(Arrays.asList(imports).contains(InsightMongoReactiveAutoConfiguration.class.getName()));
        assertTrue(Arrays.asList(imports).contains(InsightMongoAutoConfiguration.class.getName()));
    }

    @Test
    void reactiveConfigImportedWhenDriverPresent() {
        InsightAgentAutoConfigurationImportSelector selector = selector(getClass().getClassLoader());
        String[] imports = selector.selectImports(mock(AnnotationMetadata.class));
        assertTrue(Arrays.asList(imports).contains(InsightMongoReactiveAutoConfiguration.class.getName()));
    }

    @Test
    void resolveRemote_skipsLoopback() {
        assertEquals("mongo.internal:27017",
                InsightMongoReactiveProxies.resolveRemote(clientAt("mongo.internal", 27017)));
        assertEquals("mongodb", InsightMongoReactiveProxies.resolveRemote(clientAt("localhost", 27017)));
    }

    private MongoCollection<Document> collection(Publisher<?> publisher) {
        @SuppressWarnings("unchecked")
        MongoCollection<Document> raw = mock(MongoCollection.class);
        when(raw.insertOne(any())).thenReturn((Publisher) publisher);
        return InsightMongoReactiveProxies.wrapCollection(raw, "app", "orders", "mongodb", properties, listener);
    }

    private static Publisher<Object> completing() {
        return subscriber -> subscriber.onSubscribe(new Subscription() {
            private boolean done;

            @Override
            public void request(long n) {
                if (!done && n > 0) {
                    done = true;
                    subscriber.onComplete();
                }
            }

            @Override
            public void cancel() {
            }
        });
    }

    private static Publisher<Object> failing() {
        return subscriber -> subscriber.onSubscribe(new Subscription() {
            private boolean done;

            @Override
            public void request(long n) {
                if (!done && n > 0) {
                    done = true;
                    subscriber.onError(new RuntimeException("boom"));
                }
            }

            @Override
            public void cancel() {
            }
        });
    }

    private static Subscriber<Object> requesting() {
        return new Subscriber<>() {
            @Override
            public void onSubscribe(Subscription subscription) {
                subscription.request(1);
            }

            @Override
            public void onNext(Object item) {
            }

            @Override
            public void onError(Throwable error) {
            }

            @Override
            public void onComplete() {
            }
        };
    }

    private static Document secret() {
        return new Document("password", "s3cret-token").append("age", 42);
    }

    private TraceSpan reported() {
        ArgumentCaptor<TraceSpan> captor = ArgumentCaptor.forClass(TraceSpan.class);
        verify(listener).reportSpan(captor.capture());
        return captor.getValue();
    }

    private static void assertDocumentAbsent(TraceSpan span) {
        String text = span.getOperationName() + " " + span.getTags() + " " + span.getErrorMessage();
        assertFalse(text.contains("s3cret-token"));
        assertFalse(text.contains("password"));
    }

    private static InsightAgentAutoConfigurationImportSelector selector(ClassLoader loader) {
        InsightAgentAutoConfigurationImportSelector selector = new InsightAgentAutoConfigurationImportSelector();
        selector.setBeanClassLoader(loader);
        selector.setEnvironment(mock(Environment.class));
        return selector;
    }

    private static MongoClient clientAt(String host, int port) {
        MongoClient client = mock(MongoClient.class);
        ClusterDescription cluster = mock(ClusterDescription.class);
        ServerDescription server = mock(ServerDescription.class);
        when(client.getClusterDescription()).thenReturn(cluster);
        when(cluster.getServerDescriptions()).thenReturn(java.util.List.of(server));
        when(server.getAddress()).thenReturn(new ServerAddress(host, port));
        return client;
    }

    private static final class ContextSubscriber implements CoreSubscriber<Object> {
        private final Context context;

        private ContextSubscriber(Context context) {
            this.context = context;
        }

        @Override
        public Context currentContext() {
            return context;
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            subscription.request(1);
        }

        @Override
        public void onNext(Object item) {
        }

        @Override
        public void onError(Throwable error) {
        }

        @Override
        public void onComplete() {
        }
    }
}
