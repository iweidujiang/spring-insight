package io.github.iweidujiang.springinsight.storage.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.iweidujiang.springinsight.agent.model.TraceSpan;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把别的监测中心下载的排障包写进当前存储，以便打开那条链路。
 *
 * @author 苏渡苇
 * @since 2026-12-11
 */
@Service
public class TroubleshootPackImportService {

    /** 单个文件上限，1 MB */
    public static final int MAX_BYTES = 1024 * 1024;

    /** 单个排障包最多写入的调用条数 */
    public static final int MAX_SPANS = 2000;

    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final TraceSpanPersistenceService persistenceService;
    private final ObjectMapper objectMapper;

    /**
     * @param persistenceService 写入与按 Trace 查询
     * @param objectMapper       解析排障包
     */
    public TroubleshootPackImportService(TraceSpanPersistenceService persistenceService, ObjectMapper objectMapper) {
        this.persistenceService = persistenceService;
        this.objectMapper = objectMapper;
    }

    /**
     * @return 设置页上始终展示的体量说明
     */
    public static String limitText() {
        return "单个排障包不超过 1 MB、2000 条调用。超出后不会写入。";
    }

    /**
     * 读入并导入。超过体积上限时不解析、不写入。
     *
     * @param input 请求体
     * @return traceId、条数、是否本来就有，以及给页面看的说明
     * @throws IOException              读取失败
     * @throws IllegalArgumentException 不是排障包，或超过条数
     */
    public Map<String, Object> importPack(InputStream input) throws IOException {
        byte[] raw = readAtMost(input, MAX_BYTES);
        if (raw == null) {
            throw new IllegalArgumentException("排障包超过 1 MB，没有导入");
        }
        if (raw.length == 0) {
            throw new IllegalArgumentException("排障包是空的，没有导入");
        }
        Map<String, Object> pack;
        try {
            pack = objectMapper.readValue(raw, MAP_TYPE);
        } catch (IOException e) {
            throw new IllegalArgumentException("这不是排障包文件，没有导入");
        }
        return importPack(pack);
    }

    /**
     * 导入已解析的排障包。这台监测中心上已有同一条链路时不再写一遍。
     *
     * @param pack 排障包
     * @return 页面用的结果
     */
    public Map<String, Object> importPack(Map<String, Object> pack) {
        Map<String, Object> trace = traceOf(pack);
        String traceId = text(trace.get("traceId"));
        if (traceId.isEmpty()) {
            throw new IllegalArgumentException("排障包里没有链路编号，没有导入");
        }
        List<TraceSpan> spans = toSpans(traceId, trace.get("spans"));
        if (spans.isEmpty()) {
            throw new IllegalArgumentException("排障包里没有调用，没有导入");
        }
        if (spans.size() > MAX_SPANS) {
            throw new IllegalArgumentException("排障包超过 2000 条调用，没有导入");
        }
        List<TraceSpan> existing = persistenceService.getTraceById(traceId);
        if (existing != null && !existing.isEmpty()) {
            return result(traceId, existing.size(), true, "这台监测中心上已经有这条链路，可以直接打开。");
        }
        persistenceService.saveTraceSpans(spans);
        return result(traceId, spans.size(), false, "已导入，可以打开这条链路。");
    }

    private static Map<String, Object> result(String traceId, int spanCount, boolean alreadyPresent, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", traceId);
        body.put("spanCount", spanCount);
        body.put("alreadyPresent", alreadyPresent);
        body.put("message", message);
        return body;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> traceOf(Map<String, Object> pack) {
        if (pack == null || !"troubleshoot-pack".equals(text(pack.get("kind")))) {
            throw new IllegalArgumentException("这不是排障包，没有导入");
        }
        String schema = text(pack.get("schemaVersion"));
        if (!"1".equals(schema)) {
            throw new IllegalArgumentException("排障包版本无法识别，没有导入");
        }
        Object trace = pack.get("trace");
        if (!(trace instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("这不是排障包，没有导入");
        }
        return (Map<String, Object>) map;
    }

    private static List<TraceSpan> toSpans(String traceId, Object rawSpans) {
        if (!(rawSpans instanceof List<?> rows)) {
            return List.of();
        }
        List<Map<String, Object>> kept = new ArrayList<>();
        for (Object row : rows) {
            if (row instanceof Map<?, ?> map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) map;
                if (!text(typed.get("spanId")).isEmpty()) {
                    kept.add(typed);
                }
            }
        }
        boolean anyStart = false;
        for (Map<String, Object> row : kept) {
            if (number(row.get("startTime")) > 0L) {
                anyStart = true;
                break;
            }
        }
        long cursor = System.currentTimeMillis();
        if (!anyStart) {
            long total = 0L;
            for (Map<String, Object> row : kept) {
                total += Math.max(0L, number(row.get("durationMs")));
            }
            cursor = Math.max(0L, cursor - total);
        }
        List<TraceSpan> spans = new ArrayList<>();
        for (Map<String, Object> row : kept) {
            String parent = text(row.get("parentSpanId"));
            TraceSpan span = new TraceSpan(traceId, parent.isEmpty() ? null : parent);
            span.setSpanId(text(row.get("spanId")));
            span.setServiceName(text(row.get("service")));
            span.setOperationName(text(row.get("name")));
            String kind = text(row.get("kind"));
            span.setSpanKind(kind.isEmpty() ? "SERVER" : kind);
            long duration = Math.max(0L, number(row.get("durationMs")));
            long start = number(row.get("startTime"));
            if (start <= 0L) {
                start = cursor;
                cursor += Math.max(duration, 1L);
            }
            span.setStartTime(start);
            span.setEndTime(start + duration);
            span.setDurationMs(duration);
            boolean success = !Boolean.FALSE.equals(row.get("success"))
                    && !"ERROR".equalsIgnoreCase(text(row.get("statusCode")));
            span.setSuccess(success);
            String status = text(row.get("statusCode"));
            span.setStatusCode(!status.isEmpty() ? status : (success ? "OK" : "ERROR"));
            if (!success) {
                span.setErrorMessage(text(row.get("errorMessage")));
            }
            Map<String, String> tags = new LinkedHashMap<>();
            putTag(tags, "db.sql", row.get("sqlPreview"));
            putTag(tags, "redis.key", row.get("redisKeyPreview"));
            putTag(tags, "messaging.destination", row.get("destinationPreview"));
            if (!tags.isEmpty()) {
                span.setTags(tags);
            }
            if (tags.containsKey("db.sql")) {
                span.setComponent("JDBC");
            } else if (tags.containsKey("redis.key")) {
                span.setComponent("REDIS");
            }
            span.setSampled(true);
            spans.add(span);
        }
        return spans;
    }

    private static void putTag(Map<String, String> tags, String key, Object value) {
        String text = text(value);
        if (!text.isEmpty()) {
            tags.put(key, text);
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static long number(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value == null) {
            return 0L;
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * @param input 输入
     * @param max   允许的最大字节数
     * @return 完整内容；超出时返回 null，并且不再继续读入内存
     */
    static byte[] readAtMost(InputStream input, int max) throws IOException {
        if (input == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) >= 0) {
            if (read == 0) {
                continue;
            }
            if (total + read > max) {
                return null;
            }
            out.write(buffer, 0, read);
            total += read;
        }
        return out.toByteArray();
    }
}
