package io.github.iweidujiang.springinsight.server.presence;

import io.github.iweidujiang.springinsight.storage.SpanEnv;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 进程内缓存各服务最近一次 Agent 心跳时间（毫秒 epoch）。
 * <p>
 * 由 {@link ServicePresenceService} 与最近 Span 合并后判定在线 / 沉默。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026-11-20
 */
@Component
public class AgentHeartbeatStore {

    private final ConcurrentHashMap<String, Long> lastHeartbeatEpochMsByService = new ConcurrentHashMap<>();

    /** 服务名 → 最近一次心跳里的环境名。空环境会清掉旧值。 */
    private final ConcurrentHashMap<String, String> envByService = new ConcurrentHashMap<>();

    /**
     * 记录一次心跳（不带环境名）。
     *
     * @param serviceName       服务名；空则忽略
     * @param heartbeatEpochMs  心跳时刻；{@code <=0} 时用当前时间
     */
    public void record(String serviceName, long heartbeatEpochMs) {
        record(serviceName, heartbeatEpochMs, null);
    }

    /**
     * 记录一次心跳，并记下这次带上的环境名。
     * 环境名为空时清掉该服务之前记住的环境，不抛异常。
     *
     * @param serviceName       服务名；空则忽略
     * @param heartbeatEpochMs  心跳时刻；{@code <=0} 时用当前时间
     * @param env               环境名；可空
     */
    public void record(String serviceName, long heartbeatEpochMs, String env) {
        String name = serviceName == null ? "" : serviceName.trim();
        if (name.isEmpty()) {
            return;
        }
        long ts = heartbeatEpochMs > 0L ? heartbeatEpochMs : System.currentTimeMillis();
        lastHeartbeatEpochMsByService.merge(name, ts, Math::max);
        String normalized = SpanEnv.normalize(env);
        if (normalized.isEmpty()) {
            envByService.remove(name);
        } else {
            envByService.put(name, normalized);
        }
    }

    /**
     * @param serviceName 服务名
     * @return 最近心跳里的环境名；没有则空串
     */
    public String envOf(String serviceName) {
        String name = serviceName == null ? "" : serviceName.trim();
        if (name.isEmpty()) {
            return "";
        }
        return envByService.getOrDefault(name, "");
    }

    /**
     * 查询某服务最近心跳。
     *
     * @param serviceName 服务名
     * @return 最近心跳 epoch ms；无记录为空
     */
    public OptionalLong getLastHeartbeatEpochMs(String serviceName) {
        String name = serviceName == null ? "" : serviceName.trim();
        if (name.isEmpty()) {
            return OptionalLong.empty();
        }
        Long v = lastHeartbeatEpochMsByService.get(name);
        return v == null ? OptionalLong.empty() : OptionalLong.of(v);
    }

    /**
     * @return 不可变快照：服务名 → 最近心跳 epoch ms
     */
    public Map<String, Long> snapshot() {
        return Map.copyOf(lastHeartbeatEpochMsByService);
    }
}
