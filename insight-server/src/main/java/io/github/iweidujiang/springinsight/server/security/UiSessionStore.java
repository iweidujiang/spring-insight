package io.github.iweidujiang.springinsight.server.security;

import io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties;
import org.springframework.util.StringUtils;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存 UI 会话表（单机 Server；默认关闭 UI 鉴权时不使用）。
 *
 * @since 2026-09-14
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
public class UiSessionStore {

    private final InsightServerSecurityProperties securityProperties;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /**
     * @param securityProperties 安全配置（含 TTL）
     */
    public UiSessionStore(InsightServerSecurityProperties securityProperties) {
        this.securityProperties = securityProperties;
    }

    /**
     * 校验用户名密码并签发会话 token。
     *
     * @param username 用户名
     * @param password 密码
     * @return 会话 token；失败返回 null
     */
    public String login(String username, String password) {
        if (!securityProperties.isUiAuthEnabled()) {
            return null;
        }
        String user = username == null ? "" : username.trim();
        String pass = password == null ? "" : password;
        String role = matchRole(user, pass);
        if (role == null) {
            return null;
        }
        String token = UUID.randomUUID().toString().replace("-", "");
        int hours = Math.max(1, securityProperties.getUiSessionTtlHours());
        sessions.put(token, new Session(Instant.now().plusSeconds(hours * 3600L), role));
        return token;
    }

    /**
     * @param token 会话 token
     * @return {@link UiRole#ADMIN} 或 {@link UiRole#VIEWER}；无效会话为空串
     */
    public String roleOf(String token) {
        Session session = liveSession(token);
        return session == null ? "" : session.role;
    }

    /**
     * 注销会话。
     *
     * @param token 会话 token
     */
    public void logout(String token) {
        if (StringUtils.hasText(token)) {
            sessions.remove(token.trim());
        }
    }

    /**
     * @param token 会话 token
     * @return 是否有效
     */
    public boolean isValid(String token) {
        return liveSession(token) != null;
    }

    /**
     * 管理员密码优先。只读开关关掉，或没配只读密码时，只读账号登不上。
     */
    private String matchRole(String username, String password) {
        if (passwordOk(securityProperties.isUiPasswordHashConfigured(),
                securityProperties.normalizedUiPasswordHash(),
                securityProperties.normalizedUiPassword(),
                password)
                && InsightTokenSupport.equalsConstantTime(securityProperties.normalizedUiUsername(), username)) {
            return UiRole.ADMIN;
        }
        if (securityProperties.isViewerLoginActive()
                && InsightTokenSupport.equalsConstantTime(securityProperties.normalizedViewerUsername(), username)
                && passwordOk(securityProperties.isViewerPasswordHashConfigured(),
                securityProperties.normalizedViewerPasswordHash(),
                securityProperties.normalizedViewerPassword(),
                password)) {
            return UiRole.VIEWER;
        }
        return null;
    }

    /**
     * 有校验值时只比对校验值，否则比对启动环境里的原文。
     */
    private static boolean passwordOk(boolean hashConfigured, String hash, String plaintext, String provided) {
        if (hashConfigured) {
            return IngestTokenVerifier.matchesStoredHash(hash, provided);
        }
        return StringUtils.hasText(plaintext)
                && InsightTokenSupport.equalsConstantTime(plaintext, provided == null ? "" : provided);
    }

    private Session liveSession(String token) {
        if (!StringUtils.hasText(token)) {
            return null;
        }
        String key = token.trim();
        Session session = sessions.get(key);
        if (session == null) {
            return null;
        }
        if (Instant.now().isAfter(session.expiresAt)) {
            sessions.remove(key);
            return null;
        }
        return session;
    }

    private record Session(Instant expiresAt, String role) {
    }
}
