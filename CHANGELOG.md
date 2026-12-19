# Changelog

## [Unreleased]

## [0.10.0] — 2026-12-19

### 新增
- 文档库访问可以记到链路里（默认关）。同步和响应式共用一个开关。能看出集合和动作；出错总会留下；慢查询可以按时间过滤。文档内容不会记下来
- 响应式 Redis 命令纳入现有缓存追踪，不另开开关。同步命令行为不变。出错总会留下，成功可以按慢命令时间过滤

### 说明
- 与主线 Agent 同号；这一版一起发到 Central。Java 8 没有 JDK HTTP 客户端，该项不生效

### 坐标
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.10.0` |
| Agent | `io.github.iweidujiang:insight-agent-boot2:0.10.0` |

## [0.9.0] — 2026-12-09

### 新增
- **Kafka 生产与消费**（默认关）：生产出错总会上报，成功可按慢阈值过滤；开启透传时消费端可以接上同一条链路。按批消费时整批一条，各条链路不一致时另开一条
- **定时任务**：失败可以出现在链路列表（默认关）。只使用容器里的任务调度器；自己新建线程池、不交给容器的任务看不到
- **环境名**：可随心跳和链路上报。旧监测中心会忽略这个字段
- **流量高时少报成功链路**（默认关）：错误仍优先。已经从上游带来的链路不会被改掉
- **SQL 语句名**：开启数据库追踪且使用 MyBatis 时，SQL 链路可带上 Mapper 方法名。没有 MyBatis 时行为不变
- **OkHttp 与 JDK HTTP 客户端**：交给 Spring 容器时，出站调用会出现在链路里。直接新建且不交给容器的看不到。Java 8 没有 JDK HTTP 客户端，这一项不生效
- **日志里的链路编号**（默认开）：处理请求时写入日志上下文。日志格式加上 `traceId` 才能看见

### 说明
- 与主线 Boot3 Agent **`0.9.0`** 同号；本分支只发 Boot2 坐标
- 可直接升 Agent，不要求先升监测中心。Kafka、定时任务、OkHttp 的调用可在现有链路瀑布里看到。Java 8 没有 JDK HTTP 客户端，该项不生效
- 按 Topic 汇总和按环境筛选要等下一版监测中心。旧监测中心会忽略环境名这个新字段
- Kafka 需业务侧引入 Spring Kafka；定时任务、OkHttp、MyBatis 同样只在真正使用时生效

### 坐标
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.9.0` |
| Agent | `io.github.iweidujiang:insight-agent-boot2:0.9.0` |

## [0.8.0] — 2026-11-30

### 新增
- **低采样率仍上报错误**：把 `spring.insight.sample-rate` 调低后，成功调用仍按比例上报，出错的调用默认仍会进入监测中心；可用 `spring.insight.always-sample-errors=false` 恢复「未抽中则连错误一起丢弃」。出站是否继续采样仍按原来的采样决定，不会因为本地出错就把下游整条链路改成全量采集
- **可按路径或操作名决定是否上报**：`spring.insight.sample-drop-patterns` 与 `spring.insight.sample-force-patterns` 默认都为空，不改变现有采样。丢弃名单命中的调用（含错误）不再上报；强制名单命中的调用即使没被抽中也会上报。同一条两边都命中时以丢弃为准
- **消息生产 / 消费追踪**（默认关）：业务侧引入 Spring AMQP 后，可开启 Rabbit 采集。生产端出错总会上报，成功可按慢阈值过滤；开启透传时向消息头写入 `traceparent`。消费端会创建入口 Span，并可从消息头延续同一条链路，便于生产→消费串在一起查看

### 说明
- 与主线 Boot3 Agent **`0.8.0`** 同号；本分支只发 Boot2 坐标
- 采样与路径开关不依赖新 Server；Rabbit Span 可在现有监测中心链路瀑布中查看；侧栏「消息」页与消息拓扑需 Server **≥ 2.2.0**

### 坐标
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.8.0` |
| Agent | `io.github.iweidujiang:insight-agent-boot2:0.8.0` |

---

## [0.7.0] — 2026-11-23

### 新增
- **存活心跳**：配置了监测中心地址后，默认约每分钟上报一次「还活着」信号（与主线 Boot3 对齐）；可用 `spring.insight.heartbeat.enabled` / `interval-ms` 关闭或调间隔
- **上报带版本与协议号**：链路批次、心跳、JVM 指标会携带 Agent 版本与协议号，便于监测中心识别配套关系
- **队列丢弃随心跳上报**：默认在心跳中附带上报队列丢弃累计与深度；可用 `spring.insight.drop-stats.enabled` 关闭；联调可用 `spring.insight.reporter.queue-capacity` 临时调低容量

### 说明
- 需配套能接收心跳、版本与丢弃字段的 Server（主线 **`≥ 2.1.0` 的后续 SNAPSHOT / 下一正式版**；已发 **2.1.0** 可收心跳与版本，丢弃提示需带该能力的控制台）
- 与主线 Boot3 Agent **`0.7.0`** 同号；本分支只发 Boot2 坐标
- 旧 Server 会忽略未知字段，不影响业务上报

### 坐标
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.7.0` |
| Agent | `io.github.iweidujiang:insight-agent-boot2:0.7.0` |

---

## [0.6.0] — 2026-11-11

### 新增
- **JVM 指标上报**：开启后定时采集堆 / GC / 线程等并批量发到监测中心（与主线 0.6.0 对齐；默认关闭）

### 修复
- **缓存追踪兼容**：Lettuce 异步命令在完成后再结束调用记录，回调中可保留原请求上下文；Jedis 连接池借出的连接可被正确追踪，归还后清理包装状态
- **Reactive 工厂**：包装同步工厂时仍保留 Reactive 接口，Reactive 连接本身不包装（与原先「不含 Reactive」一致）
- **数据库追踪**：多层 DataSource 包装时不再因代理嵌套导致栈溢出

### 说明
- 需配套 Server **`≥ 2.0.0`** 才可在服务详情看到 JVM 曲线
- 与主线 Boot3 Agent **`0.6.0`** 同号；本分支只发 Boot2 坐标

### 坐标
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.6.0` |
| Agent | `io.github.iweidujiang:insight-agent-boot2:0.6.0` |

---

## [0.5.0] — 2026-10-12

### 新增
- **JDBC 追踪**（默认关）：包装 Spring `DataSource`，出站 CLIENT Span；错误始终上报，成功仅当耗时 ≥ `spring.insight.jdbc-slow-threshold-ms`（默认 500ms，`<=0` 则成功也上报）。配置 `spring.insight.jdbc-tracing-enabled=true`；兼容旧键 `spring.insight.db-metrics.enabled`
- **Redis 追踪**（默认关）：包装 `RedisConnectionFactory`，出站 CLIENT Span（`component=REDIS`）；错误始终上报，成功仅当耗时 ≥ `spring.insight.redis-slow-threshold-ms`（默认 500）。覆盖 `RedisTemplate` 等同步用法；不含 Reactive

### 修复
- **JDBC `remoteService` 短名**：`jdbc:h2:mem:…` → `h2:mem:…`；本机 IP 库改为 `mysql:<库名>` 等，避免拓扑落成整段 JDBC URL 或 `127.0.0.1`

### 坐标
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.5.0` |
| Agent | `io.github.iweidujiang:insight-agent-boot2:0.5.0` |

---

## [0.4.2] — 2026-10-11

### 修复
- **Servlet 入站残留栈清理**：`HttpRequestInterceptor.preHandle` 发现 ThreadLocal 栈未空时强制 `clear()` 再开新 Trace；`afterCompletion` 以 `finally` 清栈。避免异步派发/异常导致多次 HTTP 请求合并成同一 TraceId（列表只显示一行）

### 坐标
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.4.2` |
| Agent | `io.github.iweidujiang:insight-agent-boot2:0.4.2` |

## [0.4.1] — 2026-10-09

### 修复
- **Servlet 入口 SERVER Span 必上报**：`HttpRequestInterceptor.afterCompletion` 以请求属性上的 Span 结束并快照上报，不再仅依赖 ThreadLocal `endSpan`（异步派发 / 栈漂移时不再丢失入口操作名，导致列表与瀑布根落成出站 CLIENT）

### 坐标
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.4.1` |
| Agent | `io.github.iweidujiang:insight-agent-boot2:0.4.1` |

## [0.4.0] — 2026-09-30

### 新增
- **W3C `traceparent` 跨服务透传**：Servlet / WebFlux 入站提取；RestTemplate / OpenFeign / WebClient / Gateway 出站注入；`spring.insight.http-trace-propagation-enabled`（默认 true）
- **头部采样真正生效**：`spring.insight.sample-rate`（0～1，默认 1）；本地根按概率，入站跟随 flags，子 Span 继承；未采样不上报且出站 flags=`00`
- **CLIENT `remoteService` 规范化**：优先 `lb://` / Feign Target / 非 IP Host 头，避免拓扑边落成 `127.0.0.1`
- TraceId / SpanId 改为 W3C 长度（32 / 16 hex）

### 坐标（已发 Central）
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.4.0` |
| Agent | `io.github.iweidujiang:insight-agent-boot2:0.4.0` |

## [0.3.2] — 待发 / 已与主线数字对齐

### 变更
- 版本号与主线同为 `0.3.2`（不再使用 `0.3.2-boot2`）
- 本分支独立为仓库根工程（`2.7.x`），父 POM `spring-insight-boot2-parent`
- 未配置 service-name / server-url 时的 WARN 行为与主线一致

### 坐标
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.3.2` |
| Agent | `io.github.iweidujiang:insight-agent-boot2:0.3.2` |

## [0.3.0-boot2] — 已发 Central

### 亮点
- RestTemplate 出站 CLIENT Span（须走 `RestTemplateBuilder`）
- 与同期监测中心协议对齐

### 坐标
| 项 | 值 |
|----|-----|
| Starter | `io.github.iweidujiang:spring-insight-agent-starter-boot2:0.3.0-boot2` |

## [0.2.0-boot2] / [0.1.0-boot2]

早期 Boot 2.7 Agent 发版；细节见历史 tag。
