package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.mapping.SqlSource;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Plugin;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * MyBatis 语句名：短名、拦截期间可见、挂载只做一次。
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
class InsightMyBatisStatementTest {

    @AfterEach
    void tearDown() {
        InsightStatementNames.clear();
    }

    @Test
    void shortName_usesSimpleTypeAndMethod() {
        assertEquals("OrderMapper.findById",
                InsightStatementNames.shortName("com.example.order.OrderMapper.findById"));
        assertEquals("order.find", InsightStatementNames.shortName("order.find"));
        assertEquals("", InsightStatementNames.shortName("  "));
    }

    @Test
    void intercept_visibleDuringCallAndClearedAfter() throws Throwable {
        MappedStatement statement = statement("com.example.order.OrderMapper.findById");
        Invocation invocation = mock(Invocation.class);
        when(invocation.getArgs()).thenReturn(new Object[]{statement, null});
        when(invocation.proceed()).thenAnswer(ignored -> {
            assertEquals("com.example.order.OrderMapper.findById", InsightStatementNames.currentId());
            assertEquals("OrderMapper.findById", InsightStatementNames.currentShort());
            return "ok";
        });

        Object result = new InsightMyBatisStatementInterceptor().intercept(invocation);
        assertEquals("ok", result);
        assertEquals("", InsightStatementNames.currentId());
    }

    @Test
    void intercept_popsWhenProceedThrows() throws Throwable {
        MappedStatement statement = statement("com.example.OrderMapper.save");
        Invocation invocation = mock(Invocation.class);
        when(invocation.getArgs()).thenReturn(new Object[]{statement});
        when(invocation.proceed()).thenThrow(new IllegalStateException("db down"));

        assertThrows(IllegalStateException.class,
                () -> new InsightMyBatisStatementInterceptor().intercept(invocation));
        assertEquals("", InsightStatementNames.currentId());
    }

    @Test
    void pluginWrap_updateSeesStatementName() throws Exception {
        Executor raw = mock(Executor.class);
        when(raw.update(any(), any())).thenAnswer(invocation -> {
            assertEquals("OrderMapper.findById", InsightStatementNames.currentShort());
            return 1;
        });
        MappedStatement statement = statement("com.example.OrderMapper.findById");

        InsightMyBatisStatementInterceptor interceptor = new InsightMyBatisStatementInterceptor();
        Executor wrapped = (Executor) Plugin.wrap(raw, interceptor);
        assertEquals(1, wrapped.update(statement, Collections.emptyMap()));
        assertEquals("", InsightStatementNames.currentShort());
    }

    @Test
    void install_oncePerFactory() {
        Configuration configuration = new Configuration();
        SqlSessionFactory factory = mock(SqlSessionFactory.class);
        when(factory.getConfiguration()).thenReturn(configuration);

        assertTrue(InsightMyBatisSupport.install(factory));
        assertFalse(InsightMyBatisSupport.install(factory));
        assertFalse(InsightMyBatisSupport.install("not-a-factory"));
        assertEquals(1, configuration.getInterceptors().size());
        assertInstanceOf(InsightMyBatisStatementInterceptor.class, configuration.getInterceptors().get(0));
    }

    /**
     * MyBatis 3.5 的语句对象是 final，这里用构造器而不是 mock。
     *
     * @param id 语句编号
     * @return 语句
     */
    private static MappedStatement statement(String id) {
        Configuration configuration = new Configuration();
        SqlSource source = new SqlSource() {
            @Override
            public BoundSql getBoundSql(Object parameterObject) {
                return new BoundSql(configuration, "select 1", Collections.emptyList(), parameterObject);
            }
        };
        return new MappedStatement.Builder(configuration, id, source, SqlCommandType.SELECT).build();
    }
}
