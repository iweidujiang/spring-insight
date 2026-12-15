package io.github.iweidujiang.springinsight.server.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.server.ai.InsightAiExplainService;
import io.github.iweidujiang.springinsight.server.anomaly.AnomalyDetector;
import io.github.iweidujiang.springinsight.server.config.InsightServerAlertProperties;
import io.github.iweidujiang.springinsight.server.config.InsightServerStorageProperties;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettings;
import io.github.iweidujiang.springinsight.server.settings.InsightRuntimeSettingsService;
import io.github.iweidujiang.springinsight.storage.impl.InMemorySpanStore;
import io.github.iweidujiang.springinsight.storage.service.TraceSpanPersistenceService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 告警扫描：超阈值 POST、冷却跳过、失败不冷却。
 *
 * @since 2026-09-18
 * @author 公众号：苏渡苇 GitHub：https://github.com/iweidujiang
 */
class InsightAlertSchedulerTest {

    private HttpServer server;

    /**
     * 关闭本地 webhook。
     */
    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
        if (escalateServer != null) {
            escalateServer.stop(0);
        }
    }

    /**
     * 错误率超阈值发送一次；冷却期内第二次只记 cooldown。
     *
     * @throws IOException 起本地 HTTP 失败
     */
    @Test
    void scanPostsThenCooldown() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        AtomicReference<String> body = new AtomicReference<>();
        int port = startHook(204, hits, body);

        InsightAlertScheduler scheduler = scheduler(port, "error_rate", 10.0, 30);
        scheduler.scan();
        scheduler.scan();

        assertEquals(1, hits.get());
        assertTrue(body.get().contains("\"serviceName\":\"sca-order\""));
        assertTrue(body.get().contains("\"metric\":\"error_rate\""));
        assertEquals(1.0, lastMetrics.count("success"));
        assertEquals(1.0, lastMetrics.count("cooldown"));
        List<Map<String, Object>> hist = scheduler.recentHistory(20);
        assertEquals(1, hist.stream().filter(r -> "fire".equals(r.get("event"))).count());
        assertTrue(hist.stream().noneMatch(r -> "cooldown_end".equals(r.get("event"))));
    }

    /**
     * 条件恢复后，同一历史缓冲写入 recover，并可与 fire 区分。
     *
     * @throws IOException 起本地 HTTP 失败
     */
    @Test
    void recordsRecoverOnSameHistoryStore() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        int port = startHook(204, hits, new AtomicReference<>());
        InsightServerAlertProperties props = baseProps(port, "error_rate", 10.0, 30);
        lastMetrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightRuntimeSettingsService settings = mock(InsightRuntimeSettingsService.class);
        when(settings.effectiveAlert()).thenReturn(props);
        AlertHistoryStore history = new AlertHistoryStore();
        InsightAlertScheduler firing = new InsightAlertScheduler(
                settings, storeWithOneError(), senders(), lastMetrics, mockAi(), new AnomalyDetector(), history);
        firing.scan();
        assertEquals(1, hits.get());
        assertNotNull(firing.activeAlert("sca-order"));

        InsightAlertScheduler recovered = new InsightAlertScheduler(
                settings, storeAllOk(), senders(), lastMetrics, mockAi(), new AnomalyDetector(), history);
        recovered.putActiveAlert("sca-order", System.currentTimeMillis() - 5 * 60_000L, false);
        recovered.scan();
        assertNull(recovered.activeAlert("sca-order"));

        List<Map<String, Object>> hist = history.recent(20);
        assertTrue(hist.stream().anyMatch(r -> "fire".equals(r.get("event"))));
        assertTrue(hist.stream().anyMatch(r -> "recover".equals(r.get("event"))));
        Map<String, Object> recover = hist.stream()
                .filter(r -> "recover".equals(r.get("event")))
                .findFirst()
                .orElseThrow();
        assertEquals("sca-order", recover.get("serviceName"));
        assertTrue(recover.get("durationMinutes") instanceof Number);
    }

    /**
     * 冷却结束后仍触发：记一条冷却结束，同一次触发累加次数，不另开一行。
     *
     * @throws IOException 起本地 HTTP 失败
     */
    @Test
    void recordsCooldownEndThenSecondFire() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        int port = startHook(204, hits, new AtomicReference<>());
        InsightServerAlertProperties props = baseProps(port, "error_rate", 10.0, 10);
        lastMetrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightRuntimeSettingsService settings = mock(InsightRuntimeSettingsService.class);
        when(settings.effectiveAlert()).thenReturn(props);
        AlertHistoryStore history = new AlertHistoryStore();
        InsightAlertScheduler scheduler = new InsightAlertScheduler(
                settings, storeWithOneError(), senders(), lastMetrics, mockAi(), new AnomalyDetector(), history);

        scheduler.scan();
        assertEquals(1, hits.get());
        scheduler.scan();
        assertEquals(1, hits.get());
        assertEquals(1.0, lastMetrics.count("cooldown"));

        long pastCooldown = System.currentTimeMillis() - 11 * 60_000L;
        scheduler.putLastFiredAt("sca-order", pastCooldown, true);
        scheduler.scan();
        assertEquals(2, hits.get());

        List<Map<String, Object>> hist = history.recent(20);
        assertEquals(1, hist.stream().filter(r -> "cooldown_end".equals(r.get("event"))).count());
        List<Map<String, Object>> fires = hist.stream().filter(r -> "fire".equals(r.get("event"))).toList();
        assertEquals(1, fires.size());
        assertEquals(2, ((Number) fires.get(0).get("fireCount")).intValue());
        assertTrue(String.valueOf(fires.get(0).get("tracesPath")).startsWith("/"));
        assertTrue(String.valueOf(fires.get(0).get("servicePath")).startsWith("/"));
        assertEquals("fire", hist.get(0).get("event"));
        assertEquals("cooldown_end", hist.get(1).get("event"));
    }

    /**
     * 未达阈值不发送。
     *
     * @throws IOException 起本地 HTTP 失败
     */
    @Test
    void belowThresholdDoesNotPost() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        int port = startHook(204, hits, new AtomicReference<>());
        InsightAlertScheduler scheduler = scheduler(port, "error_rate", 90.0, 30);
        scheduler.scan();
        assertEquals(0, hits.get());
    }

    /**
     * latency_p95 超阈值发送；payload type 为 latency_threshold。
     *
     * @throws IOException 起本地 HTTP 失败
     */
    @Test
    void scanPostsLatencyP95() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        AtomicReference<String> body = new AtomicReference<>();
        int port = startHook(204, hits, body);

        InsightServerAlertProperties props = baseProps(port, "latency_p95", 100.0, 30);
        lastMetrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightRuntimeSettingsService settings = mock(InsightRuntimeSettingsService.class);
        when(settings.effectiveAlert()).thenReturn(props);
        InsightAlertScheduler scheduler = new InsightAlertScheduler(
                settings,
                storeWithSlowSpan(250L),
                senders(),
                lastMetrics,
                mockAi(),
                new AnomalyDetector(), new AlertHistoryStore());
        scheduler.scan();

        assertEquals(1, hits.get());
        assertTrue(body.get().contains("\"metric\":\"latency_p95\""));
        assertTrue(body.get().contains("\"type\":\"latency_threshold\""));
        assertEquals(1.0, lastMetrics.count("success"));
    }

    /**
     * 静默时段内不推送。
     *
     * @throws IOException 起本地 HTTP 失败
     */
    @Test
    void quietHoursSkipDeliver() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        int port = startHook(204, hits, new AtomicReference<>());
        InsightServerAlertProperties props = baseProps(port, "error_rate", 10.0, 30);
        props.setQuietHoursEnabled(true);
        // 起止相同 = 全天静默
        props.setQuietHoursStart("00:00");
        props.setQuietHoursEnd("00:00");
        lastMetrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightRuntimeSettingsService settings = mock(InsightRuntimeSettingsService.class);
        when(settings.effectiveAlert()).thenReturn(props);
        when(settings.snapshot()).thenReturn(new InsightRuntimeSettings());
        InsightAlertScheduler scheduler = new InsightAlertScheduler(
                settings,
                storeWithOneError(),
                senders(),
                lastMetrics,
                mockAi(),
                new AnomalyDetector(), new AlertHistoryStore());
        scheduler.scan();
        assertEquals(0, hits.get());
        assertEquals(1.0, lastMetrics.count("quiet"));
    }

    /**
     * 按服务静默只跳过指定服务；其它服务仍推送。
     *
     * @throws IOException 起本地 HTTP 失败
     */
    @Test
    void silenceByServiceOnlyAffectsThatService() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        AtomicReference<String> body = new AtomicReference<>();
        int port = startHook(204, hits, body);
        InsightServerAlertProperties props = baseProps(port, "error_rate", 10.0, 30);

        SilenceRule silence = new SilenceRule();
        silence.setId("s1");
        silence.setServiceName("sca-order");
        silence.setMetric("");
        silence.setStartTime("00:00");
        silence.setEndTime("00:00");
        InsightRuntimeSettings snap = new InsightRuntimeSettings();
        snap.getAlert().setSilences(List.of(silence));

        lastMetrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightRuntimeSettingsService settings = mock(InsightRuntimeSettingsService.class);
        when(settings.effectiveAlert()).thenReturn(props);
        when(settings.snapshot()).thenReturn(snap);
        InsightAlertScheduler scheduler = new InsightAlertScheduler(
                settings,
                storeWithErrors("sca-order", "sca-user"),
                senders(),
                lastMetrics,
                mockAi(),
                new AnomalyDetector(), new AlertHistoryStore());
        scheduler.scan();
        assertEquals(1, hits.get());
        assertTrue(body.get().contains("\"serviceName\":\"sca-user\""));
        assertEquals(1.0, lastMetrics.count("silence"));
        assertEquals(1.0, lastMetrics.count("success"));
    }

    /**
     * 按指标静默只跳过该指标；其它指标仍推送。
     *
     * @throws IOException 起本地 HTTP 失败
     */
    @Test
    void silenceByMetricOnlyAffectsThatMetric() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        int port = startHook(204, hits, new AtomicReference<>());

        SilenceRule silence = new SilenceRule();
        silence.setId("m1");
        silence.setServiceName("");
        silence.setMetric("error_rate");
        silence.setStartTime("00:00");
        silence.setEndTime("00:00");
        InsightRuntimeSettings snap = new InsightRuntimeSettings();
        snap.getAlert().setSilences(List.of(silence));

        InsightServerAlertProperties errorProps = baseProps(port, "error_rate", 10.0, 30);
        lastMetrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightRuntimeSettingsService settings = mock(InsightRuntimeSettingsService.class);
        when(settings.effectiveAlert()).thenReturn(errorProps);
        when(settings.snapshot()).thenReturn(snap);
        InsightAlertScheduler blocked = new InsightAlertScheduler(
                settings, storeWithOneError(), senders(), lastMetrics, mockAi(), new AnomalyDetector(), new AlertHistoryStore());
        blocked.scan();
        assertEquals(0, hits.get());
        assertEquals(1.0, lastMetrics.count("silence"));

        InsightServerAlertProperties latencyProps = baseProps(port, "latency_p95", 100.0, 30);
        when(settings.effectiveAlert()).thenReturn(latencyProps);
        lastMetrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightAlertScheduler allowed = new InsightAlertScheduler(
                settings, storeWithSlowSpan(250L), senders(), lastMetrics, mockAi(), new AnomalyDetector(), new AlertHistoryStore());
        allowed.scan();
        assertEquals(1, hits.get());
        assertEquals(1.0, lastMetrics.count("success"));
    }

    /**
     * 非 2xx 记 failure，且下一轮仍会重试（不进入冷却）。
     *
     * @throws IOException 起本地 HTTP 失败
     */
    @Test
    void failureDoesNotCooldown() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        int port = startHook(500, hits, new AtomicReference<>());
        InsightServerAlertProperties props = baseProps(port, "error_count", 1.0, 30);
        TraceSpanPersistenceService persistence = storeWithOneError();
        InsightAlertMetrics metrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightRuntimeSettingsService settings = mock(InsightRuntimeSettingsService.class);
        when(settings.effectiveAlert()).thenReturn(props);
        InsightAlertScheduler scheduler = new InsightAlertScheduler(
                settings, persistence, senders(), metrics, mockAi(), new AnomalyDetector(), new AlertHistoryStore());
        scheduler.scan();
        scheduler.scan();
        assertEquals(2, hits.get());
        assertEquals(2.0, metrics.count("failure"));
        assertEquals(0.0, metrics.count("success"));
    }

    /**
     * 持续未恢复超过阈值时向升级渠道发送一次；再次扫描不重复升级；恢复后清除状态。
     *
     * @throws IOException 起本地 HTTP 失败
     */
    @Test
    void escalatesOnceThenStopsAfterRecovery() throws IOException {
        AtomicInteger firstHits = new AtomicInteger();
        AtomicInteger escalateHits = new AtomicInteger();
        AtomicReference<String> escalateBody = new AtomicReference<>();
        int firstPort = startHook(204, firstHits, new AtomicReference<>());
        int escPort = startHookEscalation(204, escalateHits, escalateBody);

        InsightServerAlertProperties props = baseProps(firstPort, "error_rate", 10.0, 60);
        InsightRuntimeSettings.ChannelConfig first = new InsightRuntimeSettings.ChannelConfig();
        first.setId("dingtalk-main");
        first.setType("webhook");
        first.setEnabled(true);
        first.setWebhookUrl("http://127.0.0.1:" + firstPort + "/hook");
        InsightRuntimeSettings.ChannelConfig mail = new InsightRuntimeSettings.ChannelConfig();
        mail.setId("email-escalation");
        mail.setType("webhook");
        mail.setEnabled(true);
        mail.setWebhookUrl("http://127.0.0.1:" + escPort + "/escalate");

        InsightRuntimeSettings.AlertEscalation escalation = new InsightRuntimeSettings.AlertEscalation();
        escalation.setEnabled(true);
        escalation.setAfterMinutes(30);
        escalation.setChannelId("email-escalation");
        InsightRuntimeSettings.AlertSettings alertSettings = new InsightRuntimeSettings.AlertSettings();
        alertSettings.setEnabled(true);
        alertSettings.setEscalation(escalation);
        InsightRuntimeSettings snap = new InsightRuntimeSettings();
        snap.setAlert(alertSettings);

        lastMetrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightRuntimeSettingsService settings = mock(InsightRuntimeSettingsService.class);
        when(settings.effectiveAlert()).thenReturn(props);
        when(settings.effectiveChannels()).thenReturn(List.of(first, mail));
        when(settings.snapshot()).thenReturn(snap);

        TraceSpanPersistenceService firing = storeWithOneError();
        InsightAlertScheduler scheduler = new InsightAlertScheduler(
                settings, firing, senders(), lastMetrics, mockAi(), new AnomalyDetector(), new AlertHistoryStore());

        scheduler.scan();
        assertEquals(1, firstHits.get());
        assertEquals(0, escalateHits.get());
        assertNotNull(scheduler.activeAlert("sca-order"));
        assertFalse(scheduler.activeAlert("sca-order").escalated());

        scheduler.putActiveAlert("sca-order", System.currentTimeMillis() - 31 * 60_000L, false);
        scheduler.scan();
        assertEquals(1, escalateHits.get());
        assertTrue(escalateBody.get().contains("\"escalation\":true"));
        assertTrue(escalateBody.get().contains("durationMinutes"));
        assertTrue(scheduler.activeAlert("sca-order").escalated());

        scheduler.scan();
        assertEquals(1, escalateHits.get());

        InsightAlertScheduler recovered = new InsightAlertScheduler(
                settings, storeAllOk(), senders(), lastMetrics, mockAi(), new AnomalyDetector(), new AlertHistoryStore());
        recovered.putActiveAlert("sca-order", System.currentTimeMillis() - 31 * 60_000L, true);
        recovered.scan();
        assertNull(recovered.activeAlert("sca-order"));

        List<Map<String, Object>> hist = scheduler.recentHistory(20);
        assertTrue(hist.stream().anyMatch(r -> "fire".equals(r.get("event"))));
        assertTrue(hist.stream().anyMatch(r -> "escalate".equals(r.get("event"))));
    }

    /**
     * 保存了渠道列表时，按渠道地址发送，不再使用旧的 Webhook 字段。
     */
    @Test
    void scanUsesSavedChannel() throws IOException {
        AtomicInteger hits = new AtomicInteger();
        AtomicReference<String> body = new AtomicReference<>();
        int port = startHook(204, hits, body);
        InsightServerAlertProperties props = new InsightServerAlertProperties();
        props.setEnabled(true);
        props.setMetric("error_rate");
        props.setThreshold(10.0);
        props.setWindowMinutes(15);
        props.setCooldownMinutes(30);
        InsightRuntimeSettings.ChannelConfig channel = new InsightRuntimeSettings.ChannelConfig();
        channel.setId("webhook");
        channel.setType("webhook");
        channel.setEnabled(true);
        channel.setWebhookUrl("http://127.0.0.1:" + port + "/hook");
        lastMetrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightRuntimeSettingsService settings = mock(InsightRuntimeSettingsService.class);
        when(settings.effectiveAlert()).thenReturn(props);
        when(settings.effectiveChannels()).thenReturn(List.of(channel));
        InsightAlertScheduler scheduler = new InsightAlertScheduler(
                settings, storeWithOneError(), senders(), lastMetrics, mockAi(), new AnomalyDetector(), new AlertHistoryStore());
        scheduler.scan();
        assertEquals(1, hits.get());
        assertTrue(body.get().contains("\"serviceName\":\"sca-order\""));
    }

    private static List<InsightAlertChannelSender> senders() {
        return List.of(new InsightAlertWebhookSender(new ObjectMapper()), new InsightAlertEmailSender());
    }

    private InsightAlertMetrics lastMetrics;

    private InsightAlertScheduler scheduler(int port, String metric, double threshold, int cooldown) {
        InsightServerAlertProperties props = baseProps(port, metric, threshold, cooldown);
        lastMetrics = new InsightAlertMetrics(new SimpleMeterRegistry());
        InsightRuntimeSettingsService settings = mock(InsightRuntimeSettingsService.class);
        when(settings.effectiveAlert()).thenReturn(props);
        return new InsightAlertScheduler(
                settings,
                storeWithOneError(),
                senders(),
                lastMetrics,
                mockAi(),
                new AnomalyDetector(), new AlertHistoryStore());
    }

    private static InsightAiExplainService mockAi() {
        InsightAiExplainService ai = mock(InsightAiExplainService.class);
        when(ai.explainForAlert(
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyDouble(),
                org.mockito.ArgumentMatchers.anyDouble(),
                org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(Map.of("skipped", true, "skipReason", "attachToAlerts=false"));
        return ai;
    }

    private InsightServerAlertProperties baseProps(int port, String metric, double threshold, int cooldown) {
        InsightServerAlertProperties props = new InsightServerAlertProperties();
        props.setEnabled(true);
        props.setWebhookUrl("http://127.0.0.1:" + port + "/hook");
        props.setMetric(metric);
        props.setThreshold(threshold);
        props.setWindowMinutes(15);
        props.setCooldownMinutes(cooldown);
        return props;
    }

    private static TraceSpanPersistenceService storeWithOneError() {
        return storeWithErrors("sca-order");
    }

    /**
     * 每个服务各一条 ERROR + 一条 OK，错误率 50%。
     *
     * @param services 服务名
     * @return 持久化服务
     */
    private static TraceSpanPersistenceService storeWithErrors(String... services) {
        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store);
        java.util.ArrayList<TraceSpan> spans = new java.util.ArrayList<>();
        long now = System.currentTimeMillis();
        for (String service : services) {
            TraceSpan err = new TraceSpan();
            err.setServiceName(service);
            err.setSuccess(false);
            err.setStatusCode("ERROR");
            err.setStartTime(now);
            TraceSpan ok = new TraceSpan();
            ok.setServiceName(service);
            ok.setSuccess(true);
            ok.setStatusCode("OK");
            ok.setStartTime(now);
            spans.add(err);
            spans.add(ok);
        }
        persistence.saveTraceSpans(spans);
        return persistence;
    }

    private static TraceSpanPersistenceService storeAllOk() {
        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store);
        TraceSpan ok = new TraceSpan();
        ok.setServiceName("sca-order");
        ok.setSuccess(true);
        ok.setStatusCode("OK");
        ok.setStartTime(System.currentTimeMillis());
        persistence.saveTraceSpans(List.of(ok));
        return persistence;
    }

    private HttpServer escalateServer;

    private int startHookEscalation(int status, AtomicInteger hits, AtomicReference<String> body) throws IOException {
        escalateServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        escalateServer.createContext("/escalate", exchange -> {
            hits.incrementAndGet();
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        escalateServer.start();
        return escalateServer.getAddress().getPort();
    }

    private static TraceSpanPersistenceService storeWithSlowSpan(long durationMs) {
        InsightServerStorageProperties storage = new InsightServerStorageProperties();
        InMemorySpanStore store = new InMemorySpanStore(storage, "memory");
        TraceSpanPersistenceService persistence = new TraceSpanPersistenceService(store);
        TraceSpan slow = new TraceSpan();
        slow.setServiceName("sca-order");
        slow.setSuccess(true);
        slow.setStatusCode("OK");
        slow.setStartTime(System.currentTimeMillis());
        slow.setDurationMs(durationMs);
        persistence.saveTraceSpans(List.of(slow));
        return persistence;
    }

    private int startHook(int status, AtomicInteger hits, AtomicReference<String> body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/hook", exchange -> {
            hits.incrementAndGet();
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        return server.getAddress().getPort();
    }
}
