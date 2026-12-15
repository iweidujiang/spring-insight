package io.github.iweidujiang.springinsight.server.security;

import io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettings;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettingsService;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把设置页提交的上报口令和登录写进数据目录，并立刻生效。
 * 密钥只存校验值。还没在设置页保存过时，沿用启动环境。
 *
 * @author 苏渡苇
 * @since 2026-12-15
 */
@Service
public class ConsoleSecurityService {

    private final InsightRuntimeSettingsService settingsService;
    private final InsightServerSecurityProperties properties;

    /**
     * @param settingsService 运行时设置
     * @param properties      当前生效的安全配置
     */
    public ConsoleSecurityService(InsightRuntimeSettingsService settingsService,
                                  InsightServerSecurityProperties properties) {
        this.settingsService = settingsService;
        this.properties = properties;
    }

    /**
     * 启动时若数据目录里已有安全设置，盖过启动环境。
     */
    @PostConstruct
    void applySaved() {
        InsightRuntimeSettings.SecuritySettings saved = settingsService.snapshot().getSecurity();
        if (saved != null) {
            apply(saved);
        }
    }

    /**
     * @return 给设置页和登录状态用的字段，不含口令原文和校验值
     */
    public Map<String, Object> publicSecurity() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ingestAuthEnabled", properties.isIngestAuthActive());
        body.put("ingestTokenHashed", properties.isIngestTokenHashConfigured());
        body.put("ingestTokenConfigured", properties.isIngestTokenHashConfigured()
                || StringUtils.hasText(properties.normalizedIngestToken()));
        body.put("uiAuthEnabled", properties.isUiAuthEnabled());
        body.put("uiUsername", properties.normalizedUiUsername());
        body.put("uiPasswordConfigured", properties.isUiPasswordHashConfigured()
                || StringUtils.hasText(properties.normalizedUiPassword()));
        body.put("viewerEnabled", properties.isViewerEnabled());
        body.put("viewerActive", properties.isViewerLoginActive());
        body.put("viewerUsername", properties.normalizedViewerUsername());
        body.put("viewerPasswordConfigured", properties.isViewerPasswordHashConfigured()
                || StringUtils.hasText(properties.normalizedViewerPassword()));
        body.put("securitySaved", settingsService.snapshot().getSecurity() != null);
        return body;
    }

    /**
     * 保存并立刻生效。口令和密码留空表示不改。
     *
     * @param request 设置页提交的内容
     * @return 不含密钥的状态
     */
    public Map<String, Object> save(ConsoleSecuritySaveRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("请填写安全设置");
        }
        InsightRuntimeSettings.SecuritySettings current = settingsService.snapshot().getSecurity();
        InsightRuntimeSettings.SecuritySettings next = current == null ? fromBoot() : copy(current);
        next.setIngestRequired(request.isIngestRequired());
        next.setUiAuthEnabled(request.isUiAuthEnabled());
        next.setViewerEnabled(request.isViewerEnabled());
        String uiUser = text(request.getUiUsername());
        if (!uiUser.isEmpty()) {
            next.setUiUsername(uiUser);
        }
        String viewerUser = text(request.getViewerUsername());
        if (!viewerUser.isEmpty()) {
            next.setViewerUsername(viewerUser);
        }
        if (StringUtils.hasText(request.getIngestToken())) {
            next.setIngestTokenHash(IngestTokenVerifier.sha256Hex(request.getIngestToken().trim()));
        }
        if (StringUtils.hasText(request.getUiPassword())) {
            next.setUiPasswordHash(IngestTokenVerifier.sha256Hex(request.getUiPassword().trim()));
        }
        if (StringUtils.hasText(request.getViewerPassword())) {
            next.setViewerPasswordHash(IngestTokenVerifier.sha256Hex(request.getViewerPassword().trim()));
        }
        validate(next);
        settingsService.updateSecurity(next);
        apply(next);
        return publicSecurity();
    }

    /**
     * 第一次在设置页保存时，把启动环境里的口令收成校验值，避免原文进数据目录。
     */
    private InsightRuntimeSettings.SecuritySettings fromBoot() {
        InsightRuntimeSettings.SecuritySettings seeded = new InsightRuntimeSettings.SecuritySettings();
        seeded.setIngestRequired(properties.isIngestTokenRequired());
        if (properties.isIngestTokenHashConfigured()) {
            seeded.setIngestTokenHash(properties.normalizedIngestTokenHash());
        } else if (StringUtils.hasText(properties.normalizedIngestToken())) {
            seeded.setIngestTokenHash(IngestTokenVerifier.sha256Hex(properties.normalizedIngestToken()));
        }
        seeded.setUiAuthEnabled(properties.isUiAuthEnabled());
        seeded.setUiUsername(properties.normalizedUiUsername());
        if (properties.isUiPasswordHashConfigured()) {
            seeded.setUiPasswordHash(properties.normalizedUiPasswordHash());
        } else if (StringUtils.hasText(properties.normalizedUiPassword())) {
            seeded.setUiPasswordHash(IngestTokenVerifier.sha256Hex(properties.normalizedUiPassword().trim()));
        }
        seeded.setViewerEnabled(properties.isViewerEnabled());
        seeded.setViewerUsername(properties.normalizedViewerUsername());
        if (properties.isViewerPasswordHashConfigured()) {
            seeded.setViewerPasswordHash(properties.normalizedViewerPasswordHash());
        } else if (StringUtils.hasText(properties.normalizedViewerPassword())) {
            seeded.setViewerPasswordHash(IngestTokenVerifier.sha256Hex(properties.normalizedViewerPassword().trim()));
        }
        return seeded;
    }

    private static void validate(InsightRuntimeSettings.SecuritySettings security) {
        if (security.isIngestRequired() && !StringUtils.hasText(security.getIngestTokenHash())) {
            throw new IllegalArgumentException("打开上报核对时，请填写口令");
        }
        if (security.isUiAuthEnabled()) {
            if (!StringUtils.hasText(security.getUiUsername())) {
                throw new IllegalArgumentException("请填写管理员用户名");
            }
            if (!StringUtils.hasText(security.getUiPasswordHash())) {
                throw new IllegalArgumentException("打开控制台登录时，请填写管理员密码");
            }
        }
        if (security.isViewerEnabled()) {
            if (!security.isUiAuthEnabled()) {
                throw new IllegalArgumentException("只读账号需要先打开控制台登录");
            }
            if (!StringUtils.hasText(security.getViewerUsername())) {
                throw new IllegalArgumentException("请填写只读账号的用户名");
            }
            if (security.getViewerUsername().trim().equals(security.getUiUsername() == null
                    ? "" : security.getUiUsername().trim())) {
                throw new IllegalArgumentException("只读账号不能和管理员同名");
            }
            if (!StringUtils.hasText(security.getViewerPasswordHash())) {
                throw new IllegalArgumentException("打开只读账号时，请填写密码");
            }
        }
    }

    /**
     * 用数据目录里的校验值覆盖内存中的启动配置，并清掉口令原文。
     */
    private void apply(InsightRuntimeSettings.SecuritySettings security) {
        properties.setIngestTokenRequired(security.isIngestRequired());
        properties.setIngestToken("");
        properties.setIngestTokenHash(security.getIngestTokenHash() == null ? "" : security.getIngestTokenHash());
        properties.setUiAuthEnabled(security.isUiAuthEnabled());
        properties.setUiUsername(security.getUiUsername() == null ? "" : security.getUiUsername());
        properties.setUiPassword("");
        properties.setUiPasswordHash(security.getUiPasswordHash() == null ? "" : security.getUiPasswordHash());
        properties.setViewerEnabled(security.isViewerEnabled());
        properties.setViewerUsername(security.getViewerUsername() == null ? "" : security.getViewerUsername());
        properties.setViewerPassword("");
        properties.setViewerPasswordHash(security.getViewerPasswordHash() == null ? "" : security.getViewerPasswordHash());
    }

    private static InsightRuntimeSettings.SecuritySettings copy(InsightRuntimeSettings.SecuritySettings source) {
        InsightRuntimeSettings.SecuritySettings copy = new InsightRuntimeSettings.SecuritySettings();
        copy.setIngestRequired(source.isIngestRequired());
        copy.setIngestTokenHash(source.getIngestTokenHash());
        copy.setUiAuthEnabled(source.isUiAuthEnabled());
        copy.setUiUsername(source.getUiUsername());
        copy.setUiPasswordHash(source.getUiPasswordHash());
        copy.setViewerEnabled(source.isViewerEnabled());
        copy.setViewerUsername(source.getViewerUsername());
        copy.setViewerPasswordHash(source.getViewerPasswordHash());
        return copy;
    }

    private static String text(String raw) {
        return raw == null ? "" : raw.trim();
    }
}
