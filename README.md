# Spring Insight（Spring Boot 2.7）

面向 **Spring Boot 2.7 / Java 8+** 的轻量监测 Agent：业务侧加一个 Starter，把 Span 上报到监测中心，即可查看服务拓扑与调用链路。

- 仓库分支：`2.7.x`
- 当前版本：**`0.9.0-SNAPSHOT`**（与主线 Boot3 Agent 同号；Maven Central 最近已发布版仍是 **`0.8.0`**）
- 监测中心（Docker / jar）请使用同仓库 **`main`** 发布的 `insight-server`（推荐 **`≥ 2.1.0`**；心跳 / 版本配套需较新控制台；JVM 曲线需 Server 2.0.0+）

---

## 快速开始

### 1. 依赖

```xml
<dependency>
  <groupId>io.github.iweidujiang</groupId>
  <artifactId>spring-insight-agent-starter-boot2</artifactId>
  <version>0.9.0-SNAPSHOT</version>
</dependency>
```

| GAV | 说明 |
|-----|------|
| `spring-insight-agent-starter-boot2` | **业务请只依赖这个** |
| `insight-agent-boot2` | 采集核心（Starter 传递依赖） |

> 旧包版本仍可能带 `-boot2` 后缀（如 `0.3.0-boot2`）；自 `0.3.2` 起与主线数字一致。

### 2. 配置

```yaml
spring:
  application:
    name: my-boot2-app
  insight:
    server-url: http://localhost:9966
```

未配置 `spring.application.name` / `spring.insight.service-name` 时不会中断启动，仅打 WARN 并跳过采集；未配置 `server-url` 时 WARN，Span 不上报。

| 配置项 | 默认 | 说明 |
|--------|------|------|
| `spring.insight.enabled` | `true` | 总开关 |
| `spring.insight.server-url` | — | 监测中心根地址 |
| `spring.insight.service-name` | 回退 `spring.application.name` | 上报服务名 |
| `spring.insight.http-tracing-enabled` | `true` | MVC / WebFlux SERVER；WebClient / Gateway CLIENT |
| `spring.insight.http-trace-propagation-enabled` | `true` | W3C `traceparent` 跨服务透传（Servlet 入站；RestTemplate / OpenFeign / WebClient 出站） |
| `spring.insight.jdbc-tracing-enabled` | `false` | JDBC 追踪（包装 DataSource）；错误始终上报，成功仅慢 SQL |
| `spring.insight.jdbc-slow-threshold-ms` | `500` | 慢 SQL 阈值（毫秒）；`<=0` 表示成功也上报 |
| `spring.insight.redis-tracing-enabled` | `false` | Redis 追踪（包装 RedisConnectionFactory）；错误始终上报，成功仅慢命令 |
| `spring.insight.redis-slow-threshold-ms` | `500` | 慢命令阈值（毫秒）；`<=0` 表示成功也上报 |
| `spring.insight.rabbit-tracing-enabled` | `false` | Rabbit 生产 / 消费；生产错误始终上报，消费可接上同一条链路 |
| `spring.insight.kafka-tracing-enabled` | `false` | Kafka 生产 / 消费；按批消费时整批一条 |
| `spring.insight.kafka-slow-threshold-ms` | `0` | 生产慢发送阈值（毫秒）；`<=0` 表示成功也上报 |
| `spring.insight.scheduled-tracing-enabled` | `false` | 定时任务入口；错误始终上报 |
| `spring.insight.env` | 空 | 环境名，随心跳和链路上报 |
| `spring.insight.adaptive-sampling-enabled` | `false` | 每秒新链路过多时少报成功；错误仍优先 |
| `spring.insight.mdc-enabled` | `true` | 把链路编号写入日志上下文；格式需包含 `traceId` |
| `spring.insight.jvm-metrics.enabled` | `false` | JVM 指标采集上报（堆 / GC / 线程）；需 Server ≥ 2.0.0 |
| `spring.insight.jvm-metrics.report-interval` | `30000` | JVM 上报间隔（毫秒） |
| `spring.insight.heartbeat.enabled` | `true` | 存活心跳；需已配置 `server-url` |
| `spring.insight.heartbeat.interval-ms` | `60000` | 心跳间隔（毫秒） |
| `spring.insight.drop-stats.enabled` | `true` | 心跳是否附带队列丢弃 / 深度 |
| `spring.insight.reporter.queue-capacity` | `10000` | 上报队列容量；联调背压可临时调低 |
| `spring.insight.sample-rate` | `1` | 头部采样率（0～1）；未采样不上报、出站 flags=`00` |
| `spring.insight.micrometer-enabled` | `true` | 桥接宿主 MeterRegistry |
| `spring.insight.diagnostic-logs` | `false` | 请求级诊断日志 |

### 3. 启动监测中心

```bash
docker run --rm -p 9966:9966 \
  ghcr.io/iweidujiang/spring-insight-server:2.0.0
```

或从 [Releases](https://github.com/iweidujiang/spring-insight/releases) 下载 `insight-server-2.0.0.jar`，JDK 17+ 执行 `java -jar`。

---

## 能力

Servlet MVC SERVER Span、OpenFeign CLIENT（`remoteService` 优先 `@FeignClient` name）、RestTemplate CLIENT（须 `RestTemplateBuilder`）、可选 JDBC / Redis / Rabbit / Kafka（默认关）、定时任务（默认关）、OkHttp 与 JDK HTTP 客户端（交给容器时）、SQL 可带 Mapper 方法名、日志上下文里的链路编号、可选环境名与自适应采样、可选 JVM 指标上报（默认关）、存活心跳与版本/丢弃统计、HttpURLConnection 批量上报、可选 Micrometer（`spring.insight.*`）、WebFlux 入口、WebClient / Gateway 出站 CLIENT。

---

## 构建

```bash
# 建议 JDK 8 或 11（也可用更高 JDK 交叉编译到 1.8）
mvn -DskipTests install
```

发布干跑（PowerShell 给 `-D` 加引号）：

```powershell
mvn -Prelease clean verify "-DskipTests" "-Dgpg.skip=true"
```

---

## 冒烟演示

同级工程示例：`spring-insight-boot2-demo`。

```bash
mvn -DskipTests install
# 另开终端启动 insight-server:9966 后启动 demo，访问业务接口，刷新控制台
```

发版说明见 [CHANGELOG.md](CHANGELOG.md)。
