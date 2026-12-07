package io.github.iweidujiang.springinsight.collector.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import io.github.iweidujiang.springinsight.collector.model.CollectorRequest;
import io.github.iweidujiang.springinsight.storage.service.TraceSpanPersistenceService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.verify;

/**
 * 链路上报里的环境名会写到 Span 标签；不认识的字段不会让整批失败。
 *
 * @author 苏渡苇
 * @since 2026-12-07
 */
@ExtendWith(MockitoExtension.class)
class TraceSpanCollectorServiceEnvTest {

    @Mock
    private TraceSpanPersistenceService persistence;

    /**
     * 批次带了环境名时，写入的 Span 带上同一标签。已有标签不被覆盖。
     */
    @Test
    void env_copiedOntoSpanTagUnlessAlreadySet() {
        TraceSpanCollectorService service = new TraceSpanCollectorService(persistence);
        TraceSpan plain = new TraceSpan();
        TraceSpan tagged = new TraceSpan();
        tagged.addTag("insight.env", "staging");
        CollectorRequest request = batch(" prod ", List.of(plain, tagged));

        service.processBatchRequest(request);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TraceSpan>> captor = ArgumentCaptor.forClass(List.class);
        verify(persistence).saveTraceSpans(captor.capture());
        assertEquals("prod", captor.getValue().get(0).getTags().get("insight.env"));
        assertEquals("staging", captor.getValue().get(1).getTags().get("insight.env"));
    }

    /**
     * 没带环境名时不额外写标签。
     */
    @Test
    void blankEnv_doesNotTag() {
        TraceSpanCollectorService service = new TraceSpanCollectorService(persistence);
        TraceSpan span = new TraceSpan();
        service.processBatchRequest(batch("  ", List.of(span)));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TraceSpan>> captor = ArgumentCaptor.forClass(List.class);
        verify(persistence).saveTraceSpans(captor.capture());
        assertNull(captor.getValue().get(0).getTags().get("insight.env"));
    }

    /**
     * 与 Spring Boot 默认一致：未知字段忽略，环境名仍能读到。旧监测中心没有该字段时也按这条规则收包。
     */
    @Test
    void unknownField_ignoredAndEnvStillBound() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        String json = "{\"serviceName\":\"order\",\"serviceInstance\":\"i-1\",\"env\":\"dev\","
                + "\"notYetKnown\":true,\"spans\":[]}";
        CollectorRequest request = mapper.readValue(json, CollectorRequest.class);
        assertEquals("dev", request.getEnv());
        assertEquals("order", request.getServiceName());
    }

    private static CollectorRequest batch(String env, List<TraceSpan> spans) {
        CollectorRequest request = new CollectorRequest();
        request.setServiceName("order");
        request.setServiceInstance("i-1");
        request.setEnv(env);
        request.setSpans(spans);
        return request;
    }
}
