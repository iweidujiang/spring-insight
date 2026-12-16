package io.github.iweidujiang.springinsight.agent.autoconfigure;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Spring Insight 配置属性（{@code spring.insight.*}）。
 * <p>
 * 优先级（由高到低）：{@code application.yml} / 环境变量 &gt;
 * {@code @EnableSpringInsight} 注解桥接 &gt; 代码默认值。
 * {@code service-name} 若仍为空，会在装配时回退到 {@code spring.application.name}。
 * </p>
 *
 * @author 苏渡苇
 * @since 2026/1/9
 */
@Data
@ConfigurationProperties(prefix = "spring.insight")
public class InsightProperties {

    /**
     * 是否启用 Spring Insight；默认 true（与 Agent Starter 自动配置一致）
     */
    private boolean enabled = true;

    /**
     * Insight Server 根地址。配置后走 HTTP 上报，例如 {@code http://localhost:9966}。
     */
    private String serverUrl;

    /**
     * 控制台 SPA URL 前缀（embedded 模式）；Server 模式控制台在 9966 根路径，此项可忽略。
     */
    private String uiBasePath = "/spring-insight";

    /**
     * 服务名称。可空：装配时回退 {@code spring.application.name}。
     * <p>不再默认写死 {@code test-service}，避免多服务都叫同一个名字污染拓扑。</p>
     */
    private String serviceName;

    /**
     * 服务实例标识；可空，默认 {@code localhost:{server.port}}
     */
    private String serviceInstance;

    /**
     * 环境名，例如 {@code dev}、{@code test}、{@code prod}。
     * <p>空则不上报。有值时写入心跳和 Span / JVM 批次；监测中心会把该值记到 Span 标签。按环境筛选尚未提供。</p>
     */
    private String env;

    /**
     * @return 去掉首尾空白后的环境名；空或过长时返回空串或截断到 64 字符
     */
    public String normalizedEnv() {
        if (!StringUtils.hasText(env)) {
            return "";
        }
        String value = env.trim();
        if (value.length() <= 64) {
            return value;
        }
        return value.substring(0, 64);
    }

    /**
     * 采样率（0.0 - 1.0）。头部采样：本地根 Trace 按此概率记录；入站 {@code traceparent} 跟随上游 flags；子 Span 继承父。
     * <p>默认 1.0（全采）；0 表示成功调用不上报。未采样 Span 仍可能创建，出站 flags 写 {@code 00}。
     * 错误 Span 是否仍上报见 {@link #alwaysSampleErrors}。</p>
     */
    private double sampleRate = 1.0;

    /**
     * 头部采样未命中时，错误 Span 是否仍上报。
     * <p>默认 true。成功 Span 仍只按 {@link #sampleRate} 上报；采样率为 1 时本项没有额外流量。
     * 设为 false 则未采样 Span（含错误）一律丢弃。</p>
     */
    private boolean alwaysSampleErrors = true;

    /**
     * 是否在本地新链路过多时自动降低成功采样。默认关。
     * <p>
     * 只影响本进程新建的根链路；上游带来的采样决定保持不变。
     * 错误是否仍上报见 {@link #alwaysSampleErrors}。
     * </p>
     */
    private boolean adaptiveSamplingEnabled = false;

    /**
     * 每秒新建的本地根链路超过该数量后，成功采样按比例下降。默认 50。
     * <p>{@code <=0} 表示不因流量降低采样。成功采样最低保留 1%（配置本身更低时不抬高）。</p>
     */
    private double adaptiveSamplingTargetPerSecond = 50d;

    /**
     * 匹配则不上报的 Ant 模式（操作名、{@code http.path} 或操作名中的路径）。
     * <p>默认空，不改变采样。命中后连错误一并丢弃，并优先于 {@link #sampleForcePatterns}。
     * 例：{@code /internal/**}、{@code GET /health}、{@code DB *}。</p>
     */
    private String[] sampleDropPatterns = {};

    /**
     * 匹配则强制上报的 Ant 模式（操作名、{@code http.path} 或操作名中的路径）。
     * <p>默认空，不改变采样。命中后即使头部采样未抽中也会上报成功调用。
     * 与 {@link #sampleDropPatterns} 同时命中时以丢弃为准。</p>
     */
    private String[] sampleForcePatterns = {};

    /**
     * 是否启用 HTTP 请求追踪
     */
    private boolean httpTracingEnabled = true;

    /**
     * 是否把 Trace 上下文透传到 {@code @Async} / {@link org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor} 工作线程。
     * <p>默认 true；若与其它 TaskDecorator 冲突可关闭。</p>
     */
    private boolean contextPropagationEnabled = true;

    /**
     * 是否在 HTTP 出入站透传 W3C {@code traceparent}（跨服务共享 TraceId）。
     * <p>
     * 与 {@link #contextPropagationEnabled}（进程内线程池）独立；默认 true。
     * 已覆盖：Servlet / WebFlux 入站、RestTemplate/RestClient/OpenFeign/WebClient/Gateway 出站。
     * </p>
     */
    private boolean httpTracePropagationEnabled = true;

    /**
     * 是否把当前链路编号写进日志上下文（{@code traceId}、{@code spanId}）。
     * <p>默认开。日志里要看见，还需在日志格式中加上 {@code %X{traceId}}。关掉后不再写入。</p>
     */
    private boolean mdcEnabled = true;

    /**
     * 是否启用 JDBC 出站 CLIENT Span（DataSource 包装；默认关）。
     * <p>
     * 错误始终上报；成功仅当耗时 ≥ {@link #jdbcSlowThresholdMs}（阈值为 0 时成功也全报）。
     * 兼容旧开关 {@code spring.insight.db-metrics.enabled=true}（见自动配置条件）。
     * </p>
     */
    private boolean jdbcTracingEnabled = false;

    /**
     * JDBC 慢 SQL 阈值（毫秒）。成功且耗时低于阈值时不上报；{@code <=0} 表示成功也上报。
     * <p>默认 500；错误不受此限制。</p>
     */
    private long jdbcSlowThresholdMs = 500L;

    /**
     * 是否启用 Redis 出站 CLIENT Span（包装 {@code RedisConnectionFactory}；默认关）。
     * <p>
     * 错误始终上报；成功仅当耗时 ≥ {@link #redisSlowThresholdMs}（阈值为 0 时成功也全报）。
     * 覆盖 {@code RedisTemplate} / {@code StringRedisTemplate} 等走连接工厂的同步调用；不含 Reactive。
     * </p>
     */
    private boolean redisTracingEnabled = false;

    /**
     * Redis 慢命令阈值（毫秒）。成功且耗时低于阈值时不上报；{@code <=0} 表示成功也上报。
     * <p>默认 500；错误不受此限制。</p>
     */
    private long redisSlowThresholdMs = 500L;

    /**
     * 是否启用 Mongo 同步访问的 CLIENT Span（包装容器中的 {@code MongoClient}；默认关）。
     * <p>
     * 有对应驱动类才装配。错误始终上报；成功仅当耗时 ≥ {@link #mongoSlowThresholdMs}
     * （阈值为 0 时成功也全报）。只记录集合和动作，不记录文档或查询条件原文。
     * 同步与响应式共用本开关；没有响应式驱动时不装配响应式包装。
     * </p>
     */
    private boolean mongoTracingEnabled = false;

    /**
     * Mongo 慢查询阈值（毫秒）。成功且耗时低于阈值时不上报；{@code <=0} 表示成功也上报。
     * <p>默认 500；错误不受此限制。</p>
     */
    private long mongoSlowThresholdMs = 500L;

    /**
     * 是否启用 RabbitMQ 生产 / 消费追踪（默认关）。
     * <p>
     * 生产：包装 {@code RabbitTemplate} 打 CLIENT Span；错误始终上报；成功仅当耗时 ≥
     * {@link #rabbitSlowThresholdMs}（阈值为 0 时成功也全报）；开启透传时向消息头写 {@code traceparent}。
     * 消费：挂接 Listener 容器工厂 advice 打 CONSUMER Span（压栈）；开启透传时从消息头延续 Trace。
     * </p>
     */
    private boolean rabbitTracingEnabled = false;

    /**
     * Rabbit 生产端慢发布阈值（毫秒）。成功且耗时低于阈值时不上报；{@code <=0} 表示成功也上报。
     * <p>默认 0（开启追踪时成功发布也上报）；错误不受此限制。消费端入口不受此阈值限制。</p>
     */
    private long rabbitSlowThresholdMs = 0L;

    /**
     * 是否启用 Kafka 生产 / 消费追踪（默认关）。
     * <p>
     * 生产：包装 {@code KafkaTemplate} 的发送方法打 CLIENT Span；错误始终上报；成功仅当耗时 ≥
     * {@link #kafkaSlowThresholdMs}（阈值为 0 时成功也全报）。开启透传时向消息头写 {@code traceparent}。
     * 消费：挂接 Listener 容器工厂打 CONSUMER Span（压栈）。按条消费时每条一个入口，可从消息头延续同一条 Trace；
     * 按批消费时整批一个入口，仅当本批每条记录都属于同一条 Trace 才延续，否则新开一条。
     * </p>
     */
    private boolean kafkaTracingEnabled = false;

    /**
     * Kafka 生产端慢发送阈值（毫秒）。成功且耗时低于阈值时不上报；{@code <=0} 表示成功也上报。
     * <p>默认 0（开启追踪时成功发送也上报）；错误不受此限制。</p>
     */
    private long kafkaSlowThresholdMs = 0L;

    /**
     * 是否为 {@code @Scheduled} 建立根 Span（默认关）。
     * <p>
     * 开启后包装容器中的 {@link org.springframework.scheduling.TaskScheduler}。
     * 错误始终上报；成功仅当耗时 ≥ {@link #scheduledSlowThresholdMs}（阈值 ≤ 0 时成功也上报）。
     * 操作名形如 {@code SCHEDULED 类名.方法名}，可在链路列表里搜索。
     * Agent 自己的心跳 / JVM 上报任务不记录。
     * </p>
     */
    private boolean scheduledTracingEnabled = false;

    /**
     * 定时任务慢调用阈值（毫秒）。成功且低于阈值不上报；{@code <=0} 表示成功也上报。
     * <p>默认 0（开启追踪时成功也会出现在链路列表）；错误不受此限制。</p>
     */
    private long scheduledSlowThresholdMs = 0L;

    /**
     * 是否将 Span / 上报队列指标桥接到宿主 {@code MeterRegistry}（Actuator / Prometheus）。
     * <p>仅当 classpath 存在 Micrometer 且容器中有 MeterRegistry 时生效；默认 true。</p>
     */
    private boolean micrometerEnabled = true;

    /**
     * 不创建 HTTP Span 的路径模式
     */
    private String[] excludePatterns = {
            "/actuator/**",
            "/health",
            "/prometheus",
            "/assets/**",
            "/vite.svg",
            "/favicon.ico",
            "/api/v1/**"
    };

    /**
     * 是否输出 Insight 诊断级日志
     */
    private boolean diagnosticLogs = false;

    /**
     * 上报到 insight-server 的共享 Token（可选）。
     * <p>非空时请求携带 {@code X-Insight-Token}；Server 开启 ingest 鉴权后须与之匹配。</p>
     */
    private String ingestToken = "";

    /**
     * @return 规范化后的 ingest token；未配置返回空串
     */
    public String normalizedIngestToken() {
        return ingestToken == null ? "" : ingestToken.trim();
    }

    /**
     * HTTP 追踪排除路径：配置项 + 自动追加的 UI 前缀。
     *
     * @return 排除 pattern 数组
     */
    public String[] resolveExcludePatterns() {
        List<String> list = new ArrayList<>(Arrays.asList(excludePatterns));
        String normalized = normalizeUiBasePath();
        if (!normalized.isEmpty()) {
            list.add(normalized + "/**");
        }
        return list.toArray(String[]::new);
    }

    /**
     * 规范化 UI 前缀；未配置返回空串。
     *
     * @return 不以 {@code /} 结尾的前缀，或空串
     */
    public String normalizeUiBasePath() {
        if (uiBasePath == null) {
            return "";
        }
        String p = uiBasePath.trim();
        if (p.isEmpty()) {
            return "";
        }
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    /**
     * 规范化 Server 根地址：去空白与末尾 {@code /}。
     *
     * @return 根 URL 或空串，从不返回 null
     */
    public String normalizeServerUrl() {
        if (serverUrl == null) {
            return "";
        }
        String u = serverUrl.trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        return u;
    }

    /**
     * @return 是否已配置远程 Insight Server
     */
    public boolean hasServerUrl() {
        return !normalizeServerUrl().isEmpty();
    }

    /**
     * 若 {@link #serviceName} 仍为空，则用 {@code spring.application.name} 填充。
     *
     * @param environment Spring Environment
     */
    public void resolveServiceNameFromEnvironment(Environment environment) {
        if (StringUtils.hasText(serviceName)) {
            return;
        }
        if (environment == null) {
            return;
        }
        String appName = environment.getProperty("spring.application.name");
        if (StringUtils.hasText(appName)) {
            this.serviceName = appName.trim();
        }
    }

    /**
     * 检查启用状态下是否已解析到服务名。
     * <p>
     * 须在 {@link #resolveServiceNameFromEnvironment(Environment)} 之后调用。
     * 未解析到服务名时<strong>不抛异常</strong>，将 {@link #enabled} 置为 false，由调用方打 WARN，避免未配置时拖垮宿主启动。
     * </p>
     *
     * @return {@code true} 表示可以采集；{@code false} 表示已关闭或缺少服务名
     */
    public boolean validate() {
        if (!enabled) {
            return false;
        }
        if (!StringUtils.hasText(serviceName)) {
            // 只引入 Starter、未配 service-name / application.name 时允许启动
            this.enabled = false;
            return false;
        }
        return true;
    }
}
