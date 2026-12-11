package io.github.iweidujiang.springinsight.server.security;

import io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 只读账号可以读控制台接口，改设置或清库会被拒绝。
 *
 * @author 苏渡苇
 * @since 2026-12-11
 */
class UiAuthFilterTest {

    @Test
    void viewerCanReadButCannotChange() throws Exception {
        InsightServerSecurityProperties properties = new InsightServerSecurityProperties();
        properties.setUiAuthEnabled(true);
        properties.setUiUsername("admin");
        properties.setUiPassword("pass");
        properties.setViewerEnabled(true);
        properties.setViewerUsername("viewer");
        properties.setViewerPassword("look");
        UiSessionStore store = new UiSessionStore(properties);
        String viewer = store.login("viewer", "look");
        String admin = store.login("admin", "pass");
        UiAuthFilter filter = new UiAuthFilter(properties, store);

        AtomicBoolean passed = new AtomicBoolean();
        FilterChain chain = (request, response) -> passed.set(true);

        MockHttpServletResponse denied = new MockHttpServletResponse();
        filter.doFilter(request("POST", "/api/v1/ui/storage/clear", viewer), denied, chain);
        assertEquals(403, denied.getStatus());
        assertTrue(denied.getContentAsString().contains("只读账号"));
        assertFalse(passed.get());

        filter.doFilter(request("GET", "/api/v1/ui/storage/summary", viewer), new MockHttpServletResponse(), chain);
        assertTrue(passed.get());

        passed.set(false);
        MockHttpServletResponse adminWrite = new MockHttpServletResponse();
        filter.doFilter(request("POST", "/api/v1/ui/storage/clear", admin), adminWrite, chain);
        assertTrue(passed.get());
        assertEquals(200, adminWrite.getStatus());
    }

    private static MockHttpServletRequest request(String method, String path, String token) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.addHeader("Authorization", "Bearer " + token);
        return request;
    }
}
