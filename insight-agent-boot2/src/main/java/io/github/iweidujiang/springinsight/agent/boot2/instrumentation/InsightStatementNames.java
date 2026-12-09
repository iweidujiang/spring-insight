package io.github.iweidujiang.springinsight.agent.boot2.instrumentation;

import org.springframework.util.StringUtils;

import java.util.ArrayDeque;

/**
 * 当前线程正在执行的 MyBatis 语句编号。
 * JDBC 上报时读取，没有则不写标签。
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
public final class InsightStatementNames {

    private static final int SHORT_MAX = 128;
    private static final int ID_MAX = 256;

    private static final ThreadLocal<ArrayDeque<String>> STACK = new ThreadLocal<>();

    private InsightStatementNames() {
    }

    /**
     * 进入一条语句。空白忽略。
     *
     * @param statementId MyBatis 语句编号，形如 {@code com.example.OrderMapper.findById}
     */
    public static void push(String statementId) {
        if (!StringUtils.hasText(statementId)) {
            return;
        }
        ArrayDeque<String> stack = STACK.get();
        if (stack == null) {
            stack = new ArrayDeque<>();
            STACK.set(stack);
        }
        stack.push(statementId.trim());
    }

    /**
     * 离开当前语句。栈空时清掉线程变量。
     */
    public static void pop() {
        ArrayDeque<String> stack = STACK.get();
        if (stack == null || stack.isEmpty()) {
            STACK.remove();
            return;
        }
        stack.pop();
        if (stack.isEmpty()) {
            STACK.remove();
        }
    }

    /**
     * @return 当前语句编号；没有时为空串
     */
    public static String currentId() {
        ArrayDeque<String> stack = STACK.get();
        if (stack == null || stack.isEmpty()) {
            return "";
        }
        String id = stack.peek();
        return id == null ? "" : shorten(id, ID_MAX);
    }

    /**
     * @return 当前语句的短名，如 {@code OrderMapper.findById}；没有时为空串
     */
    public static String currentShort() {
        return shortName(currentId());
    }

    /**
     * 取类简单名加方法名。没有包名时原样返回。
     *
     * @param statementId 完整语句编号
     * @return 短名；空白输入返回空串
     */
    public static String shortName(String statementId) {
        if (!StringUtils.hasText(statementId)) {
            return "";
        }
        String id = statementId.trim();
        int methodDot = id.lastIndexOf('.');
        if (methodDot <= 0 || methodDot == id.length() - 1) {
            return shorten(id, SHORT_MAX);
        }
        String method = id.substring(methodDot + 1);
        String typeName = id.substring(0, methodDot);
        int typeDot = typeName.lastIndexOf('.');
        String simpleType = typeDot >= 0 ? typeName.substring(typeDot + 1) : typeName;
        if (!StringUtils.hasText(simpleType)) {
            return shorten(id, SHORT_MAX);
        }
        return shorten(simpleType + "." + method, SHORT_MAX);
    }

    /**
     * 测试或线程复用前清掉残留。
     */
    public static void clear() {
        STACK.remove();
    }

    private static String shorten(String value, int max) {
        if (value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }
}
