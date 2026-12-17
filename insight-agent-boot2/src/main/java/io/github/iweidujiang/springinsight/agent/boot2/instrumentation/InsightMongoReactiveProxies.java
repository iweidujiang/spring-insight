package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import com.mongodb.connection.ClusterDescription;
import com.mongodb.connection.ServerDescription;
import com.mongodb.reactivestreams.client.AggregatePublisher;
import com.mongodb.reactivestreams.client.DistinctPublisher;
import com.mongodb.reactivestreams.client.FindPublisher;
import com.mongodb.reactivestreams.client.ListIndexesPublisher;
import com.mongodb.reactivestreams.client.MongoClient;
import com.mongodb.reactivestreams.client.MongoCollection;
import com.mongodb.reactivestreams.client.MongoDatabase;
import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.context.ReactiveTraceHolder;
import io.github.iweidujiang.springinsight.agent.boot2.context.TraceContext;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;
import io.github.iweidujiang.springinsight.agent.boot2.model.TraceSpan;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 包装 Spring 容器中的响应式 Mongo 客户端。订阅开始时接上当前链路，结束或失败时上报。
 * <p>不读取参数和结果文档，因此原文不会进 Span。没有响应式驱动时本类不会被装配。</p>
 *
 * @author 苏渡苇
 * @since 2026-12-17
 */
public final class InsightMongoReactiveProxies {

    private InsightMongoReactiveProxies() {
    }

    /**
     * @param bean 候选 Bean
     * @return 已是本代理时为 true
     */
    public static boolean isInsightWrapped(Object bean) {
        if (bean == null || !Proxy.isProxyClass(bean.getClass())) {
            return false;
        }
        InvocationHandler handler = Proxy.getInvocationHandler(bean);
        return handler instanceof ClientHandler
                || handler instanceof DatabaseHandler
                || handler instanceof CollectionHandler
                || handler instanceof PublisherHandler;
    }

    /**
     * @param client   响应式客户端
     * @param props    配置
     * @param listener 上报
     * @return 代理；空或已包装时原样返回
     */
    public static MongoClient wrapClient(MongoClient client,
                                         InsightBoot2Properties props,
                                         SpanReportingListener listener) {
        if (client == null || isInsightWrapped(client)) {
            return client;
        }
        return proxy(MongoClient.class, client,
                new ClientHandler(client, props, listener, resolveRemote(client)));
    }

    /**
     * @param client 响应式客户端
     * @return 非本机地址；没有则 mongodb
     */
    public static String resolveRemote(MongoClient client) {
        if (client == null) {
            return "mongodb";
        }
        try {
            ClusterDescription cluster = client.getClusterDescription();
            if (cluster == null || cluster.getServerDescriptions() == null) {
                return "mongodb";
            }
            for (ServerDescription server : cluster.getServerDescriptions()) {
                if (server == null || server.getAddress() == null) {
                    continue;
                }
                String host = server.getAddress().getHost();
                if (InsightMongoSupport.isLoopback(host)) {
                    continue;
                }
                int port = server.getAddress().getPort();
                return port > 0 ? host + ":" + port : host;
            }
        } catch (RuntimeException ignored) {
            // 尚未连上时描述可能不可用
        }
        return "mongodb";
    }

    private static MongoDatabase wrapDatabase(MongoDatabase database,
                                              String databaseName,
                                              String remote,
                                              InsightBoot2Properties props,
                                              SpanReportingListener listener) {
        if (database == null || isInsightWrapped(database)) {
            return database;
        }
        return proxy(MongoDatabase.class, database,
                new DatabaseHandler(database, databaseName, remote, props, listener));
    }

    /**
     * @param collection     原集合
     * @param database       库名
     * @param collectionName 集合名
     * @param remote         远端
     * @param props          配置
     * @param listener       上报
     * @param <T>            文档类型
     * @return 代理
     */
    public static <T> MongoCollection<T> wrapCollection(MongoCollection<T> collection,
                                                        String database,
                                                        String collectionName,
                                                        String remote,
                                                        InsightBoot2Properties props,
                                                        SpanReportingListener listener) {
        if (collection == null || isInsightWrapped(collection)) {
            return collection;
        }
        return proxy(MongoCollection.class, collection,
                new CollectionHandler(collection, database, collectionName, remote, props, listener));
    }

    private static Object wrapPublisher(Object publisher,
                                        String operation,
                                        String database,
                                        String collection,
                                        String remote,
                                        InsightBoot2Properties props,
                                        SpanReportingListener listener) {
        if (publisher == null || isInsightWrapped(publisher)) {
            return publisher;
        }
        Class<?> type = publisherType(publisher);
        if (type == null) {
            return publisher;
        }
        return proxy(type, publisher,
                new PublisherHandler(publisher, operation, database, collection, remote, props, listener));
    }

    private static Class<?> publisherType(Object publisher) {
        if (publisher instanceof FindPublisher) {
            return FindPublisher.class;
        }
        if (publisher instanceof AggregatePublisher) {
            return AggregatePublisher.class;
        }
        if (publisher instanceof DistinctPublisher) {
            return DistinctPublisher.class;
        }
        if (publisher instanceof ListIndexesPublisher) {
            return ListIndexesPublisher.class;
        }
        if (publisher instanceof Publisher) {
            return Publisher.class;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<?> iface, Object target, InvocationHandler handler) {
        ClassLoader loader = target.getClass().getClassLoader();
        if (loader == null) {
            loader = InsightMongoReactiveProxies.class.getClassLoader();
        }
        Object created = Proxy.newProxyInstance(loader, new Class<?>[]{iface}, handler);
        return (T) iface.cast(created);
    }

    private static Object invoke(Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException ex) {
            Throwable cause = ex.getCause();
            throw cause != null ? cause : ex;
        }
    }

    private static Optional<TraceSpan> parentOf(Subscriber<?> subscriber) {
        if (subscriber instanceof CoreSubscriber) {
            Optional<TraceSpan> fromReactor = ReactiveTraceHolder.current(
                    ((CoreSubscriber<?>) subscriber).currentContext());
            if (fromReactor.isPresent()) {
                return fromReactor;
            }
        }
        return TraceContext.currentSpan();
    }

    private static final class ClientHandler implements InvocationHandler {
        private final MongoClient target;
        private final InsightBoot2Properties props;
        private final SpanReportingListener listener;
        private final String remote;

        private ClientHandler(MongoClient target,
                              InsightBoot2Properties props,
                              SpanReportingListener listener,
                              String remote) {
            this.target = target;
            this.props = props;
            this.listener = listener;
            this.remote = remote;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if ("getDatabase".equals(method.getName()) && args != null && args.length >= 1 && args[0] instanceof String) {
                String name = (String) args[0];
                Object database = InsightMongoReactiveProxies.invoke(method, target, args);
                if (database instanceof MongoDatabase) {
                    return wrapDatabase((MongoDatabase) database, name, remote, props, listener);
                }
                return database;
            }
            return InsightMongoReactiveProxies.invoke(method, target, args);
        }
    }

    private static final class DatabaseHandler implements InvocationHandler {
        private final MongoDatabase target;
        private final String databaseName;
        private final String remote;
        private final InsightBoot2Properties props;
        private final SpanReportingListener listener;

        private DatabaseHandler(MongoDatabase target,
                                String databaseName,
                                String remote,
                                InsightBoot2Properties props,
                                SpanReportingListener listener) {
            this.target = target;
            this.databaseName = databaseName;
            this.remote = remote;
            this.props = props;
            this.listener = listener;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if ("getCollection".equals(method.getName()) && args != null && args.length >= 1 && args[0] instanceof String) {
                String name = (String) args[0];
                Object collection = InsightMongoReactiveProxies.invoke(method, target, args);
                if (collection instanceof MongoCollection) {
                    return wrapCollection((MongoCollection<?>) collection, databaseName, name, remote, props, listener);
                }
                return collection;
            }
            if ("watch".equals(method.getName())) {
                return InsightMongoReactiveProxies.invoke(method, target, args);
            }
            Object result = InsightMongoReactiveProxies.invoke(method, target, args);
            if (result instanceof Publisher) {
                return wrapPublisher(result, method.getName(), databaseName, "", remote, props, listener);
            }
            return result;
        }
    }

    private static final class CollectionHandler implements InvocationHandler {
        private final MongoCollection<?> target;
        private final String databaseName;
        private final String collectionName;
        private final String remote;
        private final InsightBoot2Properties props;
        private final SpanReportingListener listener;

        private CollectionHandler(MongoCollection<?> target,
                                  String databaseName,
                                  String collectionName,
                                  String remote,
                                  InsightBoot2Properties props,
                                  SpanReportingListener listener) {
            this.target = target;
            this.databaseName = databaseName;
            this.collectionName = collectionName;
            this.remote = remote;
            this.props = props;
            this.listener = listener;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (method.getDeclaringClass() == Object.class || name.startsWith("get")) {
                return InsightMongoReactiveProxies.invoke(method, target, args);
            }
            if (name.startsWith("with")) {
                Object result = InsightMongoReactiveProxies.invoke(method, target, args);
                if (result instanceof MongoCollection) {
                    return wrapCollection((MongoCollection<?>) result, databaseName, collectionName, remote, props, listener);
                }
                return result;
            }
            if ("watch".equals(name)) {
                return InsightMongoReactiveProxies.invoke(method, target, args);
            }
            Object result = InsightMongoReactiveProxies.invoke(method, target, args);
            if (result instanceof Publisher) {
                return wrapPublisher(result, name, databaseName, collectionName, remote, props, listener);
            }
            return result;
        }
    }

    private static final class PublisherHandler implements InvocationHandler {
        private final Object target;
        private final String operation;
        private final String databaseName;
        private final String collectionName;
        private final String remote;
        private final InsightBoot2Properties props;
        private final SpanReportingListener listener;

        private PublisherHandler(Object target,
                                 String operation,
                                 String databaseName,
                                 String collectionName,
                                 String remote,
                                 InsightBoot2Properties props,
                                 SpanReportingListener listener) {
            this.target = target;
            this.operation = operation;
            this.databaseName = databaseName;
            this.collectionName = collectionName;
            this.remote = remote;
            this.props = props;
            this.listener = listener;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if ("subscribe".equals(method.getName())
                    && args != null
                    && args.length == 1
                    && args[0] instanceof Subscriber) {
                Object[] forwarded = args.clone();
                forwarded[0] = new TracingSubscriber((Subscriber<?>) args[0], operation, databaseName, collectionName,
                        remote, props, listener);
                return InsightMongoReactiveProxies.invoke(method, target, forwarded);
            }
            Object result = InsightMongoReactiveProxies.invoke(method, target, args);
            if (result instanceof Publisher) {
                return wrapPublisher(result, operation, databaseName, collectionName, remote, props, listener);
            }
            return result;
        }
    }

    /**
     * 在订阅到结束之间计时。结果文档只往下传，不写入 Span。
     */
    private static final class TracingSubscriber implements Subscriber<Object> {
        private final Subscriber<Object> downstream;
        private final String operation;
        private final String databaseName;
        private final String collectionName;
        private final String remote;
        private final InsightBoot2Properties props;
        private final SpanReportingListener listener;
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private TraceSpan span;
        private long startMs;

        @SuppressWarnings("unchecked")
        private TracingSubscriber(Subscriber<?> downstream,
                                  String operation,
                                  String databaseName,
                                  String collectionName,
                                  String remote,
                                  InsightBoot2Properties props,
                                  SpanReportingListener listener) {
            this.downstream = (Subscriber<Object>) downstream;
            this.operation = operation;
            this.databaseName = databaseName;
            this.collectionName = collectionName;
            this.remote = remote;
            this.props = props;
            this.listener = listener;
        }

        @Override
        public void onSubscribe(final Subscription subscription) {
            if (props != null && props.isEnabled() && props.isMongoTracingEnabled()) {
                Optional<TraceSpan> parent = parentOf(downstream);
                if (parent.isPresent()) {
                    span = InsightMongoSupport.openClientSpan(parent.get(), operation, databaseName, collectionName, remote);
                    startMs = System.currentTimeMillis();
                }
            }
            downstream.onSubscribe(new Subscription() {
                @Override
                public void request(long n) {
                    subscription.request(n);
                }

                @Override
                public void cancel() {
                    finish(null);
                    subscription.cancel();
                }
            });
        }

        @Override
        public void onNext(Object item) {
            downstream.onNext(item);
        }

        @Override
        public void onError(Throwable error) {
            finish(error);
            downstream.onError(error);
        }

        @Override
        public void onComplete() {
            finish(null);
            downstream.onComplete();
        }

        private void finish(Throwable error) {
            if (span == null || !finished.compareAndSet(false, true)) {
                return;
            }
            InsightMongoSupport.finishClientSpan(span, props, listener, startMs, error);
        }
    }
}
