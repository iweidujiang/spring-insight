package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import org.apache.ibatis.plugin.Interceptor;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactory;

/**
 * 把语句名拦截器挂到已创建的 {@link SqlSessionFactory} 上。重复调用只挂一次。
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
public final class InsightMyBatisSupport {

    private InsightMyBatisSupport() {
    }

    /**
     * @param bean Spring 容器里的 Bean
     * @return 这次新挂上了拦截器时为 true
     */
    public static boolean install(Object bean) {
        if (!(bean instanceof SqlSessionFactory)) {
            return false;
        }
        SqlSessionFactory factory = (SqlSessionFactory) bean;
        Configuration configuration = factory.getConfiguration();
        if (configuration == null) {
            return false;
        }
        for (Interceptor interceptor : configuration.getInterceptors()) {
            if (interceptor instanceof InsightMyBatisStatementInterceptor) {
                return false;
            }
        }
        configuration.addInterceptor(new InsightMyBatisStatementInterceptor());
        return true;
    }
}
