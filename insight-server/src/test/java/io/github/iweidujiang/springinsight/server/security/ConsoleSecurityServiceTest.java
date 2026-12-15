package io.github.iweidujiang.springinsight.server.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.iweidujiang.springinsight.server.config.InsightServerAiProperties;
import io.github.iweidujiang.springinsight.server.config.InsightServerAlertProperties;
import io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettingsService;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettingsStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 设置页保存的口令只留校验值，并立刻用于登录和上报核对。
 *
 * @author 苏渡苇
 * @since 2026-12-15
 */
class ConsoleSecurityServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void saveStoresHashNotPlaintextAndKeepsBootPassword() throws Exception {
        InsightServerSecurityProperties properties = new InsightServerSecurityProperties();
        properties.setUiAuthEnabled(true);
        properties.setUiUsername("admin");
        properties.setUiPassword("1");
        properties.setViewerEnabled(true);
        properties.setViewerUsername("viewer");
        properties.setViewerPassword("1");
        ConsoleSecurityService service = service(properties);

        ConsoleSecuritySaveRequest request = new ConsoleSecuritySaveRequest();
        request.setIngestRequired(true);
        request.setIngestToken("s3cret-token");
        request.setUiAuthEnabled(true);
        request.setUiUsername("admin");
        request.setViewerEnabled(true);
        request.setViewerUsername("viewer");
        service.save(request);

        String json = Files.readString(Path.of(propertiesPath()));
        assertFalse(json.contains("s3cret-token"));
        assertTrue(json.contains(IngestTokenVerifier.sha256Hex("s3cret-token")));
        assertEquals("", properties.getIngestToken());
        assertEquals("", properties.getUiPassword());
        assertTrue(IngestTokenVerifier.matches(properties, "s3cret-token"));
        assertFalse(IngestTokenVerifier.matches(properties, "wrong-secret"));

        UiSessionStore sessions = new UiSessionStore(properties);
        assertTrue(sessions.login("admin", "1") != null);
        assertTrue(sessions.login("viewer", "1") != null);
        assertTrue(sessions.login("admin", "other") == null);
        ResponseEntity<?> login = new AuthController(properties, sessions, service)
                .login(new AuthController.LoginRequest("admin", "1"));
        assertEquals(200, login.getStatusCode().value());

        request.setIngestToken("");
        service.save(request);
        assertTrue(IngestTokenVerifier.matches(properties, "s3cret-token"));
        assertTrue(Boolean.TRUE.equals(service.publicSecurity().get("securitySaved")));
    }

    @Test
    void enablingLoginWithoutPasswordIsRejected() {
        InsightServerSecurityProperties properties = new InsightServerSecurityProperties();
        ConsoleSecurityService service = service(properties);
        ConsoleSecuritySaveRequest request = new ConsoleSecuritySaveRequest();
        request.setUiAuthEnabled(true);
        request.setUiUsername("admin");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.save(request));
        assertEquals("打开控制台登录时，请填写管理员密码", error.getMessage());
        assertFalse(properties.isUiAuthEnabled());
    }

    private ConsoleSecurityService service(InsightServerSecurityProperties properties) {
        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        storage.setMode("sqlite");
        storage.getSqlite().setPath(tempDir.resolve("insight.db").toString());
        InsightRuntimeSettingsStore store = new InsightRuntimeSettingsStore(storage, new ObjectMapper());
        InsightRuntimeSettingsService settings = new InsightRuntimeSettingsService(
                store, new InsightServerAlertProperties(), new InsightServerAiProperties());
        ReflectionTestUtils.invokeMethod(settings, "init");
        return new ConsoleSecurityService(settings, properties);
    }

    private String propertiesPath() {
        return tempDir.resolve("runtime-settings.json").toString();
    }
}
