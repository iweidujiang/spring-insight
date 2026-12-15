package io.github.iweidujiang.springinsight.server.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;

import java.util.Locale;

/**
 * insight-server 可选安全配置（默认全部关闭，兼容 0.1 接入）。
 *
 * @since 2026-09-14
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
@Data
@ConfigurationProperties(prefix = "spring.insight.server.security")
public class InsightServerSecurityProperties {

    /**
     * 是否强制校验上报 Token。为 true 时须配置明文口令或校验值。
     */
    private boolean ingestTokenRequired = false;

    /**
     * 上报共享密钥。非空且开启校验、又没写校验值时，请求须带同样的口令。
     */
    private String ingestToken = "";

    /**
     * 上报口令的 SHA-256 校验值（64 位十六进制，可加 {@code sha256:} 前缀）。
     * 写了这一项就只按校验值核对，明文口令可以留空。业务侧仍填原来的口令。
     */
    private String ingestTokenHash = "";

    /**
     * 是否启用控制台 UI API 登录
     */
    private boolean uiAuthEnabled = false;

    /**
     * UI 登录用户名（仅在 {@link #uiAuthEnabled} 时生效）
     */
    private String uiUsername = "admin";

    /**
     * UI 登录密码；开启 UI 鉴权时必须非空
     */
    private String uiPassword = "";

    /**
     * UI 会话有效期（小时）
     */
    private int uiSessionTtlHours = 24;

    /**
     * 是否另开一个只读登录。默认关，仍只有 {@link #uiUsername} 这一个账号。
     * 关掉后重启，就回到单用户。
     */
    private boolean viewerEnabled = false;

    /**
     * 只读账号用户名。需与管理员不同。
     */
    private String viewerUsername = "viewer";

    /**
     * 只读账号密码。未填则只读登录不会生效。
     */
    private String viewerPassword = "";

    /**
     * @return 是否应对上报请求做 Token 校验
     */
    public boolean isIngestAuthActive() {
        return ingestTokenRequired && (StringUtils.hasText(ingestToken) || isIngestTokenHashConfigured());
    }

    /**
     * @return 是否已配置校验值。写了就不再用明文口令比对
     */
    public boolean isIngestTokenHashConfigured() {
        return StringUtils.hasText(normalizedIngestTokenHash());
    }

    /**
     * @return 规范化后的 ingest token；未配置返回空串
     */
    public String normalizedIngestToken() {
        return ingestToken == null ? "" : ingestToken.trim();
    }

    /**
     * 去掉可选的 {@code sha256:} 前缀，并转成小写十六进制。
     *
     * @return 校验值；未配置返回空串
     */
    public String normalizedIngestTokenHash() {
        String raw = ingestTokenHash == null ? "" : ingestTokenHash.trim();
        if (raw.length() >= 7 && raw.regionMatches(true, 0, "sha256:", 0, 7)) {
            raw = raw.substring(7).trim();
        }
        return raw.toLowerCase(Locale.ROOT);
    }

    /**
     * @return 规范化 UI 用户名
     */
    public String normalizedUiUsername() {
        return uiUsername == null ? "" : uiUsername.trim();
    }

    /**
     * @return 规范化 UI 密码
     */
    public String normalizedUiPassword() {
        return uiPassword == null ? "" : uiPassword;
    }

    /**
     * @return 只读登录是否真正可用：控制台登录已开、只读开关已开，且用户名和密码都写了
     */
    public boolean isViewerLoginActive() {
        return uiAuthEnabled && viewerEnabled
                && StringUtils.hasText(normalizedViewerUsername())
                && StringUtils.hasText(viewerPassword);
    }

    /**
     * @return 规范化只读用户名
     */
    public String normalizedViewerUsername() {
        return viewerUsername == null ? "" : viewerUsername.trim();
    }

    /**
     * @return 只读密码；未配置为空串
     */
    public String normalizedViewerPassword() {
        return viewerPassword == null ? "" : viewerPassword;
    }
}
