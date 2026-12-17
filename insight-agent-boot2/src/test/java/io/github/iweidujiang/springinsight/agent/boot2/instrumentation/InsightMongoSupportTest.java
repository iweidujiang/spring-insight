package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import com.mongodb.ServerAddress;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.connection.ClusterDescription;
import com.mongodb.connection.ServerDescription;
import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Mongo 同步追踪：集合、动作、慢阈值、错误，以及文档原文不进 Span。
 *
 * @author 苏渡苇
 * @since 2026-12-17
 */
@ExtendWith(MockitoExtension.class)
class InsightMongoSupportTest {

    @Mock
    private SpanReportingListener listener;

    private InsightBoot2Properties properties;

    @BeforeEach
    void setUp() {
        properties = new InsightBoot2Properties();
        properties.setEnabled(true);
        properties.setMongoTracingEnabled(true);
        properties.setMongoSlowThresholdMs(500L);
        TraceContext.clear();
    }

    @AfterEach
    void tearDown() {
        TraceContext.clear();
    }

    @Test
    void shouldReport_errorAlways_slowByThreshold() {
        assertTrue(InsightMongoSupport.shouldReport(properties, 1L, true));
        assertFalse(InsightMongoSupport.shouldReport(properties, 100L, false));
        assertTrue(InsightMongoSupport.shouldReport(properties, 500L, false));
        properties.setMongoSlowThresholdMs(0L);
        assertTrue(InsightMongoSupport.shouldReport(properties, 1L, false));
    }

    @Test
    void resolveRemote_hostPortAndLoopback() {
        assertEquals("mongo.internal:27017", InsightMongoProxies.resolveRemote(clientAt("mongo.internal", 27017)));
        assertEquals("mongodb", InsightMongoProxies.resolveRemote(clientAt("127.0.0.1", 27017)));
        assertEquals("mongodb", InsightMongoProxies.resolveRemote(null));
    }

    @Test
    void noParent_skipsReport() {
        MongoCollection<Document> wrapped = collection();
        wrapped.insertOne(secret());
        verify(listener, never()).reportSpan(any());
        assertEquals(0, TraceContext.getStackDepth());
    }

    @Test
    void fastSuccess_skipsReport() {
        TraceContext.startSpan("HTTP GET /orders");
        collection().insertOne(secret());
        verify(listener, never()).reportSpan(any());
        assertEquals(1, TraceContext.getStackDepth());
    }

    @Test
    void error_reportsCollectionAndActionWithoutDocument() {
        TraceContext.startSpan("HTTP POST /orders");
        Document secret = secret();
        assertThrows(RuntimeException.class, () -> failingCollection().insertOne(secret));

        TraceSpan span = reported();
        assertEquals("CLIENT", span.getSpanKind());
        assertEquals("MONGODB", span.getComponent());
        assertEquals("MONGODB insertOne orders", span.getOperationName());
        assertEquals("orders", span.getTags().get("db.collection"));
        assertEquals("insertOne", span.getTags().get("db.operation"));
        assertEquals("app", span.getTags().get("db.name"));
        assertEquals("MONGODB_ERROR", span.getErrorCode());
        assertDocumentAbsent(span);
        assertEquals(1, TraceContext.getStackDepth());
    }

    @Test
    void findInto_reportsWhenThresholdDisabled() {
        properties.setMongoSlowThresholdMs(0L);
        TraceContext.startSpan("HTTP GET /orders");
        @SuppressWarnings("unchecked")
        MongoCollection<Document> raw = mock(MongoCollection.class);
        @SuppressWarnings("unchecked")
        FindIterable<Document> found = mock(FindIterable.class);
        when(raw.find(any(Bson.class))).thenReturn(found);
        when(found.into(any())).thenAnswer(invocation -> invocation.getArgument(0));
        MongoCollection<Document> wrapped = InsightMongoProxies.wrapCollection(
                raw, "app", "orders", "mongodb", properties, listener);

        wrapped.find(secret()).into(new ArrayList<Document>());

        verify(listener).reportSpan(any());
        TraceSpan span = reported();
        assertEquals("MONGODB find orders", span.getOperationName());
        assertEquals("find", span.getTags().get("db.operation"));
        assertDocumentAbsent(span);
    }

    @Test
    void disabled_skipsReport() throws Exception {
        properties.setMongoTracingEnabled(false);
        TraceContext.startSpan("HTTP GET /orders");
        InsightMongoSupport.traceExecute("find", "app", "orders", "mongodb", properties, listener,
                new InsightMongoSupport.MongoCallable<String>() {
                    @Override
                    public String call() {
                        return "ok";
                    }
                });
        verify(listener, never()).reportSpan(any());
    }

    private MongoCollection<Document> collection() {
        @SuppressWarnings("unchecked")
        MongoCollection<Document> raw = mock(MongoCollection.class);
        return InsightMongoProxies.wrapCollection(raw, "app", "orders", "mongodb", properties, listener);
    }

    private MongoCollection<Document> failingCollection() {
        @SuppressWarnings("unchecked")
        MongoCollection<Document> raw = mock(MongoCollection.class);
        when(raw.insertOne(any())).thenThrow(new RuntimeException("boom"));
        return InsightMongoProxies.wrapCollection(raw, "app", "orders", "mongodb", properties, listener);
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

    private static MongoClient clientAt(String host, int port) {
        MongoClient client = mock(MongoClient.class);
        ClusterDescription cluster = mock(ClusterDescription.class);
        ServerDescription server = mock(ServerDescription.class);
        when(client.getClusterDescription()).thenReturn(cluster);
        when(cluster.getServerDescriptions()).thenReturn(Collections.singletonList(server));
        when(server.getAddress()).thenReturn(new ServerAddress(host, port));
        return client;
    }
}
