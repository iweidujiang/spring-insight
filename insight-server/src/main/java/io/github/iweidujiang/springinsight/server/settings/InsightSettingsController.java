package io.github.iweidujiang.springinsight.server.settings;

import io.github.iweidujiang.springinsight.server.alert.AlertPayload;
import io.github.iweidujiang.springinsight.server.alert.ChannelConfig;
import io.github.iweidujiang.springinsight.server.alert.InsightAlertChannelSender;
import io.github.iweidujiang.springinsight.server.alert.InsightAlertEvaluator;
import io.github.iweidujiang.springinsight.server.alert.InsightAlertScheduler;
import io.github.iweidujiang.springinsight.server.alert.InsightAlertWebhookSender;
import io.github.iweidujiang.springinsight.server.security.ConsoleSecuritySaveRequest;
import io.github.iweidujiang.springinsight.server.security.ConsoleSecurityService;
import io.github.iweidujiang.springinsight.server.config.InsightServerAlertProperties;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 控制台运行时设置 API（告警 / AI；保存后立即生效）。
 *
 * @since 2026-09-18
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/ui/settings")
@RequiredArgsConstructor
@Tag(name = "Settings", description = "运行时设置与 Webhook 预览")
public class InsightSettingsController {

    private final InsightRuntimeSettingsService settingsService;
    private final InsightAlertWebhookSender webhookSender;
    private final List<InsightAlertChannelSender> channelSenders;
    private final ConsoleSecurityService consoleSecurityService;

    /**
     * @return 脱敏后的当前设置
     */
    @GetMapping
    public Map<String, Object> get() {
        return settingsService.publicView();
    }

    /**
     * 保存并生效；密钥字段留空表示不修改。
     *
     * @param body 请求体
     * @return 保存后的脱敏视图
     */
    @PutMapping
    public ResponseEntity<?> put(@RequestBody InsightRuntimeSettings body) {
        try {
            return ResponseEntity.ok(settingsService.updateAndApply(body));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (Exception e) {
            log.warn("[设置] 保存失败: {}", e.getMessage());
            return ResponseEntity.internalServerError().body(Map.of("message", "保存失败: " + e.getMessage()));
        }
    }

    /**
     * 保存上报口令与控制台登录。留空的口令表示不改。立刻生效，并写入数据目录。
     *
     * @param body 设置页提交的内容
     * @return 不含密钥的状态
     */
    @PutMapping("/security")
    public ResponseEntity<?> saveSecurity(@RequestBody ConsoleSecuritySaveRequest body) {
        try {
            return ResponseEntity.ok(consoleSecurityService.save(body));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        } catch (Exception e) {
            log.warn("[设置] 保存安全设置失败");
            return ResponseEntity.internalServerError().body(Map.of("message", "保存失败"));
        }
    }

    /**
     * Webhook 预览：默认只返回样本 payload；{@code send=true} 时真正 POST 一次（不写冷却）。
     * <p>
     * 请求体可选字段：{@code send}（boolean）、{@code webhookUrl}（覆盖当前生效 URL）。
     * </p>
     *
     * @param body 可选请求体
     * @return payload + dryRun / 发送结果
     */
    @PostMapping("/alert/webhook-preview")
    public ResponseEntity<?> webhookPreview(@RequestBody(required = false) Map<String, Object> body) {
        InsightServerAlertProperties alert = settingsService.effectiveAlert();
        String url = alert.normalizedWebhookUrl();
        boolean send = false;
        if (body != null) {
            Object sendObj = body.get("send");
            send = Boolean.TRUE.equals(sendObj) || "true".equalsIgnoreCase(String.valueOf(sendObj));
            Object urlObj = body.get("webhookUrl");
            if (urlObj != null && StringUtils.hasText(String.valueOf(urlObj))) {
                url = String.valueOf(urlObj).trim();
            }
        }

        String at = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        Map<String, Object> payload = InsightAlertEvaluator.previewPayload(alert, at);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("payload", payload);
        resp.put("webhookUrl", url == null ? "" : url);

        if (!send) {
            resp.put("dryRun", true);
            resp.put("sent", false);
            return ResponseEntity.ok(resp);
        }

        if (!StringUtils.hasText(url)) {
            return ResponseEntity.badRequest().body(Map.of(
                    "message", "请先填写 Webhook URL",
                    "payload", payload,
                    "dryRun", false,
                    "sent", false));
        }

        InsightAlertWebhookSender.PostResult result = webhookSender.postDetailed(url, payload);
        resp.put("dryRun", false);
        resp.put("sent", true);
        resp.put("ok", result.ok());
        resp.put("statusCode", result.statusCode());
        if (StringUtils.hasText(result.error())) {
            resp.put("error", result.error());
        }
        if (StringUtils.hasText(result.responseBody())) {
            resp.put("responseBody", result.responseBody());
        }
        return ResponseEntity.ok(resp);
    }

    /**
     * 按渠道试发一条样本。密钥、令牌、SMTP 密码留空时用已保存的值。{@code send=false} 只返回样本。
     *
     * @param body 渠道草稿
     * @return 样本和发送结果
     * @since 2026-10-19
     */
    @PostMapping("/alert/channel-test")
    public ResponseEntity<?> channelTest(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> request = body == null ? Map.of() : body;
        String type = text(request.get("type")).toLowerCase();
        boolean send = Boolean.TRUE.equals(request.get("send")) || "true".equalsIgnoreCase(text(request.get("send")));
        InsightRuntimeSettings.ChannelConfig draft = draftChannel(request);
        fillSavedSecrets(draft);
        InsightServerAlertProperties alert = settingsService.effectiveAlert();
        String at = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        Map<String, Object> payload = InsightAlertEvaluator.previewPayload(alert, at);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("payload", payload);
        resp.put("type", type);
        if (!send) {
            resp.put("dryRun", true);
            resp.put("sent", false);
            return ResponseEntity.ok(resp);
        }
        InsightAlertChannelSender sender = findSender(type);
        if (sender == null) {
            return ResponseEntity.badRequest().body(Map.of("message", "不支持的通知渠道", "sent", false));
        }
        try {
            sender.send(new AlertPayload(payload), InsightAlertScheduler.channelConfig(alert, draft, type));
            resp.put("dryRun", false);
            resp.put("sent", true);
            resp.put("ok", true);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            resp.put("dryRun", false);
            resp.put("sent", true);
            resp.put("ok", false);
            resp.put("error", explainChannelSendError(type, e));
            return ResponseEntity.ok(resp);
        }
    }

    /**
     * 把试发异常转成可读说明（出网 / TLS / 配置不全统一话术）。
     *
     * @param type 渠道类型
     * @param e    异常
     * @return 用户可见错误文案
     */
    static String explainChannelSendError(String type, Exception e) {
        String raw = e == null || e.getMessage() == null || e.getMessage().isBlank()
                ? "发送失败"
                : e.getMessage().trim();
        String kind = type == null ? "" : type.trim().toLowerCase();
        String channelLabel = switch (kind) {
            case "dingtalk" -> "钉钉 oapi.dingtalk.com";
            case "feishu" -> "飞书开放接口";
            case "wecom" -> "企业微信接口";
            case "email" -> "SMTP 服务器";
            case "webhook" -> "Webhook 目标";
            default -> "通知服务";
        };

        // 已是中文配置/业务提示则直接返回（发送器侧已写清）
        if (raw.startsWith("钉钉")
                || raw.startsWith("飞书")
                || raw.startsWith("企业微信")
                || raw.startsWith("邮件")
                || raw.startsWith("Webhook")) {
            return raw;
        }

        Throwable cur = e;
        while (cur != null) {
            String name = cur.getClass().getSimpleName();
            String msg = cur.getMessage() == null ? "" : cur.getMessage();
            String lower = msg.toLowerCase();
            if (name.contains("SSLHandshake")
                    || name.contains("Certificate")
                    || lower.contains("pkix")
                    || lower.contains("sslhandshake")) {
                return "与 " + channelLabel + " 建立 TLS 失败（" + raw + "）。"
                        + "请检查证书、是否需跳过校验，或企业代理是否拦截 HTTPS。";
            }
            if (msg.contains("Network unreachable")
                    || msg.contains("Connection refused")
                    || msg.contains("Connection timed out")
                    || msg.contains("connect timed out")
                    || msg.contains("Unknown host")
                    || lower.contains("timed out")
                    || name.contains("UnknownHost")
                    || name.contains("ConnectException")
                    || name.contains("NoRouteToHost")
                    || name.contains("HttpTimeout")
                    || name.contains("SocketTimeout")) {
                return "无法连接到 " + channelLabel + "（" + raw + "）。"
                        + "请确认运行 insight-server 的机器能出网访问该地址（代理、防火墙、Docker 网络）。";
            }
            cur = cur.getCause();
        }

        // 兼容旧英文异常文案
        String legacy = switch (raw) {
            case "dingtalk webhook or secret is empty" -> "钉钉未配置完整：请填写 Webhook URL 与加签密钥";
            case "feishu webhook is empty" -> "飞书未配置完整：请填写 Webhook URL";
            case "wecom webhook is empty" -> "企业微信未配置完整：请填写 Webhook URL";
            case "dingtalk errcode" -> "钉钉返回业务错误（errcode 非 0），请核对加签密钥与机器人权限";
            case "feishu code" -> "飞书返回业务错误（code 非 0），请核对 Webhook 与加签密钥";
            case "wecom errcode" -> "企业微信返回业务错误（errcode 非 0），请核对 Webhook";
            case "email send failed" -> "邮件发送失败，请检查 SMTP 主机、端口、账号与收件人";
            case "webhook send failed", "send failed" -> "Webhook 发送失败，请检查目标地址";
            default -> null;
        };
        if (legacy != null) {
            return legacy;
        }
        if (raw.startsWith("HTTP ")) {
            return channelLabel + " 返回 " + raw + "，请检查地址与鉴权是否有效";
        }
        return raw;
    }

    /**
     * @param type 渠道类型
     * @return 已注册的发送器；没有时为 null
     */
    private InsightAlertChannelSender findSender(String type) {
        for (InsightAlertChannelSender sender : channelSenders) {
            if (type.equals(sender.channelType())) {
                return sender;
            }
        }
        return null;
    }

    /**
     * 草稿里的密钥留空时，沿用同一 id 已保存的值。
     */
    private void fillSavedSecrets(InsightRuntimeSettings.ChannelConfig draft) {
        for (InsightRuntimeSettings.ChannelConfig saved : settingsService.effectiveChannels()) {
            if (saved.getId() != null && saved.getId().equals(draft.getId())) {
                if (!StringUtils.hasText(draft.getSecret())) {
                    draft.setSecret(saved.getSecret());
                }
                if (!StringUtils.hasText(draft.getToken())) {
                    draft.setToken(saved.getToken());
                }
                if (!StringUtils.hasText(draft.getSmtpPassword())) {
                    draft.setSmtpPassword(saved.getSmtpPassword());
                }
                return;
            }
        }
    }

    /**
     * @param request 试发请求
     * @return 渠道草稿
     */
    private static InsightRuntimeSettings.ChannelConfig draftChannel(Map<String, Object> request) {
        InsightRuntimeSettings.ChannelConfig channel = new InsightRuntimeSettings.ChannelConfig();
        channel.setId(text(request.get("id")));
        channel.setType(text(request.get("type")).toLowerCase());
        channel.setEnabled(true);
        channel.setWebhookUrl(text(request.get("webhookUrl")));
        channel.setSecret(text(request.get("secret")));
        channel.setToken(text(request.get("token")));
        channel.setServerUrl(text(request.get("serverUrl")));
        channel.setSmtpHost(text(request.get("smtpHost")));
        channel.setSmtpPort(number(request.get("smtpPort"), 587));
        channel.setSmtpUsername(text(request.get("smtpUsername")));
        channel.setSmtpPassword(text(request.get("smtpPassword")));
        channel.setSmtpFrom(text(request.get("smtpFrom")));
        channel.setSmtpTo(text(request.get("smtpTo")));
        channel.setStartTls(!Boolean.FALSE.equals(request.get("startTls")));
        channel.setSsl(Boolean.TRUE.equals(request.get("ssl")));
        return channel;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static int number(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
