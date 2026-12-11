package io.github.iweidujiang.springinsight.server.security;

/**
 * 控制台登录角色。未开只读账号时，登录成功的都是管理员。
 *
 * @author 苏渡苇
 * @since 2026-12-11
 */
public final class UiRole {

    /** 可以改设置、清库 */
    public static final String ADMIN = "admin";

    /** 只能看，不能改设置、不能清库 */
    public static final String VIEWER = "viewer";

    private UiRole() {
    }

    /**
     * @param method HTTP 方法
     * @return POST / PUT / PATCH / DELETE 视为会改数据
     */
    public static boolean isMutating(String method) {
        if (method == null || method.isBlank()) {
            return false;
        }
        String normalized = method.trim().toUpperCase();
        return "POST".equals(normalized)
                || "PUT".equals(normalized)
                || "PATCH".equals(normalized)
                || "DELETE".equals(normalized);
    }

    /**
     * @param role   会话角色
     * @param method HTTP 方法
     * @return 只读账号碰上会改数据的请求时为 true
     */
    public static boolean viewerBlocked(String role, String method) {
        return VIEWER.equals(role) && isMutating(method);
    }
}
