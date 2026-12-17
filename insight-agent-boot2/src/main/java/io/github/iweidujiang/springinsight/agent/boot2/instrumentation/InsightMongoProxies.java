package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import com.mongodb.ServerAddress;
import com.mongodb.client.AggregateIterable;
import com.mongodb.client.DistinctIterable;
import com.mongodb.client.FindIterable;
import com.mongodb.client.ListIndexesIterable;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.MongoIterable;
import com.mongodb.connection.ClusterDescription;
import com.mongodb.connection.ServerDescription;
import io.github.iweidujiang.springinsight.agent.boot2.autoconfigure.InsightBoot2Properties;
import io.github.iweidujiang.springinsight.agent.boot2.listener.SpanReportingListener;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 包装 Spring 容器中的同步 {@link MongoClient}。查询在真正取结果时记一次，写入在调用时记一次。
 * <p>不读取方法参数，因此文档和查询条件不会进 Span。</p>
 *
 * @author 苏渡苇
 * @since 2026-12-17
 */
public final class InsightMongoProxies {

    private static final Set<String> ITERABLE_METHODS = new HashSet<String>(Arrays.asList(
            "find", "aggregate", "distinct", "listIndexes"));

    private static final Set<String> TERMINAL_METHODS = new HashSet<String>(Arrays.asList(
            "iterator", "cursor", "into", "first"));

    private InsightMongoProxies() {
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
                || handler instanceof IterableHandler;
    }

    /**
     * 包装同步客户端。已包装或为空时原样返回。
     *
     * @param client   容器中的客户端
     * @param props    配置
     * @param listener 上报
     * @return 代理；无法代理时返回原对象
     */
    public static MongoClient wrapClient(MongoClient client,
                                         InsightBoot2Properties props,
                                         SpanReportingListener listener) {
        if (client == null || isInsightWrapped(client)) {
            return client;
        }
        String remote = resolveRemote(client);
        return proxy(MongoClient.class, client, new ClientHandler(client, props, listener, remote));
    }

    /**
     * 从集群描述取第一个非本机地址；没有则记成 mongodb。
     *
     * @param client 客户端
     * @return 远端名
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
                if (server == null) {
                    continue;
                }
                ServerAddress address = server.getAddress();
                if (address == null || InsightMongoSupport.isLoopback(address.getHost())) {
                    continue;
                }
                int port = address.getPort();
                return port > 0 ? address.getHost() + ":" + port : address.getHost();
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
     * 包装集合。测试和数据库代理共用。
     *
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

    private static Object wrapIterable(Object iterable,
                                       String operation,
                                       String database,
                                       String collection,
                                       String remote,
                                       InsightBoot2Properties props,
                                       SpanReportingListener listener) {
        if (iterable == null || isInsightWrapped(iterable)) {
            return iterable;
        }
        Class<?> type = iterableType(iterable);
        if (type == null) {
            return iterable;
        }
        return proxy(type, iterable,
                new IterableHandler(iterable, operation, database, collection, remote, props, listener));
    }

    private static Class<?> iterableType(Object iterable) {
        if (iterable instanceof FindIterable) {
            return FindIterable.class;
        }
        if (iterable instanceof AggregateIterable) {
            return AggregateIterable.class;
        }
        if (iterable instanceof DistinctIterable) {
            return DistinctIterable.class;
        }
        if (iterable instanceof ListIndexesIterable) {
            return ListIndexesIterable.class;
        }
        if (iterable instanceof MongoIterable) {
            return MongoIterable.class;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<?> iface, Object target, InvocationHandler handler) {
        ClassLoader loader = target.getClass().getClassLoader();
        if (loader == null) {
            loader = InsightMongoProxies.class.getClassLoader();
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

    /**
     * 给只声明 Exception 的上报回调用：Error 继续抛出，其余非 Exception 包一层。
     */
    private static Object call(Method method, Object target, Object[] args) throws Exception {
        try {
            return invoke(method, target, args);
        } catch (Exception ex) {
            throw ex;
        } catch (Throwable ex) {
            if (ex instanceof Error) {
                throw (Error) ex;
            }
            throw new IllegalStateException(ex);
        }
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
                Object database = InsightMongoProxies.invoke(method, target, args);
                if (database instanceof MongoDatabase) {
                    return wrapDatabase((MongoDatabase) database, name, remote, props, listener);
                }
                return database;
            }
            return InsightMongoProxies.invoke(method, target, args);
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
                Object collection = InsightMongoProxies.invoke(method, target, args);
                if (collection instanceof MongoCollection) {
                    return wrapCollection((MongoCollection<?>) collection, databaseName, name, remote, props, listener);
                }
                return collection;
            }
            if (shouldTraceDatabase(method.getName())) {
                return InsightMongoSupport.traceExecute(method.getName(), databaseName, "", remote, props, listener,
                        new InsightMongoSupport.MongoCallable<Object>() {
                            @Override
                            public Object call() throws Exception {
                                return InsightMongoProxies.call(method, target, args);
                            }
                        });
            }
            return InsightMongoProxies.invoke(method, target, args);
        }

        private static boolean shouldTraceDatabase(String name) {
            return "runCommand".equals(name)
                    || "drop".equals(name)
                    || "createCollection".equals(name)
                    || "createView".equals(name);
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
                return InsightMongoProxies.invoke(method, target, args);
            }
            if (name.startsWith("with")) {
                Object result = InsightMongoProxies.invoke(method, target, args);
                if (result instanceof MongoCollection) {
                    return wrapCollection((MongoCollection<?>) result, databaseName, collectionName, remote, props, listener);
                }
                return result;
            }
            if ("watch".equals(name)) {
                return InsightMongoProxies.invoke(method, target, args);
            }
            if (ITERABLE_METHODS.contains(name)) {
                Object result = InsightMongoProxies.invoke(method, target, args);
                return wrapIterable(result, name, databaseName, collectionName, remote, props, listener);
            }
            return InsightMongoSupport.traceExecute(name, databaseName, collectionName, remote, props, listener,
                    new InsightMongoSupport.MongoCallable<Object>() {
                        @Override
                        public Object call() throws Exception {
                            return InsightMongoProxies.call(method, target, args);
                        }
                    });
        }
    }

    private static final class IterableHandler implements InvocationHandler {
        private final Object target;
        private final String operation;
        private final String databaseName;
        private final String collectionName;
        private final String remote;
        private final InsightBoot2Properties props;
        private final SpanReportingListener listener;

        private IterableHandler(Object target,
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
            String name = method.getName();
            if (TERMINAL_METHODS.contains(name)) {
                return InsightMongoSupport.traceExecute(operation, databaseName, collectionName, remote, props, listener,
                        new InsightMongoSupport.MongoCallable<Object>() {
                            @Override
                            public Object call() throws Exception {
                                return InsightMongoProxies.call(method, target, args);
                            }
                        });
            }
            Object result = InsightMongoProxies.invoke(method, target, args);
            if (result instanceof MongoIterable) {
                return wrapIterable(result, operation, databaseName, collectionName, remote, props, listener);
            }
            return result;
        }
    }
}
