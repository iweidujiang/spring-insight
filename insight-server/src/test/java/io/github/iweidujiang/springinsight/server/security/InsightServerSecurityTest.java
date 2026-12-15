package io.github.iweidujiang.springinsight.server.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Token 比较与鉴权开关单元测试。
 *
 * @since 2026-09-14
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
class InsightServerSecurityTest {

    /**
     * 常量时间比较：相同通过、不同失败。
     */
    @Test
    void equalsConstantTime() {
        assertTrue(InsightTokenSupport.equalsConstantTime("abc", "abc"));
        assertFalse(InsightTokenSupport.equalsConstantTime("abc", "abd"));
        assertFalse(InsightTokenSupport.equalsConstantTime("abc", null));
    }

    /**
     * ingest 鉴权仅在 required=true 且 token 非空时激活。
     */
    @Test
    void ingestAuthActiveOnlyWhenConfigured() {
        io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties p =
                new io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties();
        assertFalse(p.isIngestAuthActive());
        p.setIngestTokenRequired(true);
        assertFalse(p.isIngestAuthActive());
        p.setIngestToken("secret");
        assertTrue(p.isIngestAuthActive());
        assertFalse(p.isIngestTokenHashConfigured());
        assertTrue(IngestTokenVerifier.matches(p, "secret"));
        assertFalse(IngestTokenVerifier.matches(p, "other"));
    }

    /**
     * 只保存校验值时，原来的口令仍能通过，配错被拒绝。明文那一项不再参与比对。
     */
    @Test
    void ingestHashAcceptsOriginalTokenAndIgnoresLeftoverPlaintext() {
        io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties p =
                new io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties();
        p.setIngestTokenRequired(true);
        p.setIngestTokenHash("sha256:BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD");
        assertTrue(p.isIngestAuthActive());
        p.setIngestToken("leftover");
        assertTrue(p.isIngestTokenHashConfigured());
        assertTrue(IngestTokenVerifier.matches(p, "abc"));
        assertFalse(IngestTokenVerifier.matches(p, "leftover"));
        assertFalse(IngestTokenVerifier.matches(p, "wrong"));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                IngestTokenVerifier.sha256Hex("abc"));
    }

    /**
     * 拒绝时响应里不带回口令原文。
     */
    @Test
    void filterRejectsWrongTokenWithoutEchoingIt() throws Exception {
        io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties p =
                new io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties();
        p.setIngestTokenRequired(true);
        p.setIngestTokenHash("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        IngestTokenAuthFilter filter = new IngestTokenAuthFilter(p);
        org.springframework.mock.web.MockHttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/v1/spans");
        request.addHeader("X-Insight-Token", "wrong-secret");
        org.springframework.mock.web.MockHttpServletResponse response =
                new org.springframework.mock.web.MockHttpServletResponse();
        java.util.concurrent.atomic.AtomicBoolean passed = new java.util.concurrent.atomic.AtomicBoolean();
        filter.doFilter(request, response, (req, res) -> passed.set(true));
        assertFalse(passed.get());
        assertEquals(401, response.getStatus());
        assertFalse(response.getContentAsString().contains("wrong-secret"));

        org.springframework.mock.web.MockHttpServletRequest ok =
                new org.springframework.mock.web.MockHttpServletRequest("POST", "/api/v1/spans");
        ok.addHeader("X-Insight-Token", "abc");
        org.springframework.mock.web.MockHttpServletResponse okResponse =
                new org.springframework.mock.web.MockHttpServletResponse();
        filter.doFilter(ok, okResponse, (req, res) -> passed.set(true));
        assertTrue(passed.get());
    }

    /**
     * UI 登录成功签发 token，错误密码拒绝。
     */
    @Test
    void uiSessionLoginAndValidate() {
        io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties p =
                new io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties();
        p.setUiAuthEnabled(true);
        p.setUiUsername("admin");
        p.setUiPassword("pass");
        UiSessionStore store = new UiSessionStore(p);
        assertTrue(store.login("admin", "bad") == null);
        String token = store.login("admin", "pass");
        assertTrue(token != null && store.isValid(token));
        assertTrue(UiRole.ADMIN.equals(store.roleOf(token)));
        store.logout(token);
        assertFalse(store.isValid(token));
    }

    /**
     * 只读开关关掉时，只读密码登不上；打开后只读会话不能改数据，管理员仍可以。
     */
    @Test
    void viewerOffKeepsSingleUserAndOnBlocksWrites() {
        io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties p =
                new io.github.iweidujiang.springinsight.server.config.InsightServerSecurityProperties();
        p.setUiAuthEnabled(true);
        p.setUiUsername("admin");
        p.setUiPassword("pass");
        p.setViewerUsername("viewer");
        p.setViewerPassword("look");
        UiSessionStore store = new UiSessionStore(p);
        assertTrue(store.login("viewer", "look") == null);

        p.setViewerEnabled(true);
        String viewer = store.login("viewer", "look");
        String admin = store.login("admin", "pass");
        assertTrue(UiRole.VIEWER.equals(store.roleOf(viewer)));
        assertTrue(UiRole.ADMIN.equals(store.roleOf(admin)));
        assertTrue(UiRole.viewerBlocked(store.roleOf(viewer), "POST"));
        assertTrue(UiRole.viewerBlocked(store.roleOf(viewer), "DELETE"));
        assertFalse(UiRole.viewerBlocked(store.roleOf(viewer), "GET"));
        assertFalse(UiRole.viewerBlocked(store.roleOf(admin), "POST"));

        p.setViewerEnabled(false);
        assertTrue(store.login("viewer", "look") == null);
        assertTrue(store.login("admin", "pass") != null);
    }
}
