package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import org.apache.ibatis.cache.CacheKey;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.plugin.Intercepts;
import org.apache.ibatis.plugin.Invocation;
import org.apache.ibatis.plugin.Signature;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;

/**
 * 在 MyBatis 执行语句期间记下语句编号，供 JDBC 链路读取。
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
@Intercepts({
        @Signature(type = Executor.class, method = "update", args = {MappedStatement.class, Object.class}),
        @Signature(type = Executor.class, method = "query", args = {
                MappedStatement.class, Object.class, RowBounds.class, ResultHandler.class, CacheKey.class, BoundSql.class
        }),
        @Signature(type = Executor.class, method = "queryCursor", args = {MappedStatement.class, Object.class, RowBounds.class})
})
public class InsightMyBatisStatementInterceptor implements Interceptor {

    /**
     * 执行前后维护当前语句编号。嵌套语句按栈进出。
     *
     * @param invocation MyBatis 调用
     * @return 原调用结果
     * @throws Throwable 原调用抛出的异常
     */
    @Override
    public Object intercept(Invocation invocation) throws Throwable {
        Object[] args = invocation.getArgs();
        String statementId = null;
        if (args != null && args.length > 0 && args[0] instanceof MappedStatement) {
            statementId = ((MappedStatement) args[0]).getId();
        }
        if (!org.springframework.util.StringUtils.hasText(statementId)) {
            return invocation.proceed();
        }
        InsightStatementNames.push(statementId);
        try {
            return invocation.proceed();
        } finally {
            InsightStatementNames.pop();
        }
    }
}
