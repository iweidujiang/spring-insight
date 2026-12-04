package io.github.iweidujiang.springinsight.storage.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 预览打码规则。
 *
 * @author 苏渡苇
 * @since 2026-12-04
 */
class SpanPreviewRedactorTest {

    @Test
    void masksSqlLiteralsAndNumbers() {
        assertEquals(
                "SELECT id FROM demo_item WHERE name = ? AND stock > ?",
                SpanPreviewRedactor.sql(
                        "SELECT id FROM demo_item WHERE name = 'widget-a' AND stock > 10",
                        true));
        assertEquals(
                "CALL SLEEP_MS(?)",
                SpanPreviewRedactor.sql("CALL SLEEP_MS(600)", true));
        assertEquals(
                "SELECT 1",
                SpanPreviewRedactor.sql("SELECT 1", false));
    }

    @Test
    void masksRedisKeyAndDestination() {
        assertEquals("o***1", SpanPreviewRedactor.redisKey("order:1", true));
        assertEquals("**", SpanPreviewRedactor.redisKey("ab", true));
        assertEquals("order:1", SpanPreviewRedactor.redisKey("order:1", false));
        assertEquals("sca.***", SpanPreviewRedactor.destination("sca.demo.orders", true));
        assertEquals("sca.demo.orders", SpanPreviewRedactor.destination("sca.demo.orders", false));
    }
}
