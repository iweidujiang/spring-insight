<h1 align="center">
  <img src="assets/brand/spring-insight-mark.png" alt="" width="64" align="absmiddle" />
  Spring Insight
</h1>

<p align="center">
  <a href="https://opensource.org/licenses/Apache-2.0"><img src="https://img.shields.io/badge/license-Apache%202.0-blue.svg" alt="License" /></a>
  <a href="https://www.oracle.com/java/"><img src="https://img.shields.io/badge/Agent-JDK%2017%2B-orange" alt="Java" /></a>
  <a href="https://spring.io/projects/spring-boot"><img src="https://img.shields.io/badge/Spring%20Boot-3.x%20%2F%202.7-brightgreen" alt="Spring Boot" /></a>
  <a href="https://github.com/iweidujiang/spring-insight/releases/tag/v2.6.0"><img src="https://img.shields.io/badge/Server-2.6.0-green.svg" alt="Server" /></a>
  <a href="https://central.sonatype.com/artifact/io.github.iweidujiang/spring-insight-agent-starter/0.10.0"><img src="https://img.shields.io/badge/Agent-0.10.0-blue.svg" alt="Agent" /></a>
</p>

<p align="center"><b>Lightweight APM / distributed tracing for Spring Boot.</b></p>

<p align="center">Spring Boot 轻量链路追踪与性能观测：业务侧一个 Starter，旁边一个监测中心，自带控制台。适合本地开发、联调排查与小规模微服务。</p>

---

## 为什么需要 Spring Insight

SkyWalking、Zipkin、Micrometer Tracing 等方案能力很强，但往往要先搞定采集器、存储和多组件版本对齐。

Spring Insight 更轻：

- **两步上手**：Starter 上报 + 一个 `insight-server`（Docker / jar）
- **链路与拓扑**：谁调了谁、哪段慢、哪里错，点进瀑布图就能看
- **排障闭环**：统一时间窗、错误分析、数据库 / 缓存页、告警可点回控制台
- **个人 / 小团队友好**：不必上重型 APM 也能把请求看清楚

当前发版：**Server `2.6.0`** + **Agent / Starter `0.10.0`**。数据库页能按集合看文档库，拓扑把文档库画成数据依赖，缓存页把响应式 Redis 命令和同步命令放在一起。文档库追踪默认关闭，需要 Agent **`≥ 0.10.0`**。响应式 Redis 沿用现有缓存追踪，不另开开关。没有对应驱动时不会装配。仍用 **`0.9.x`**、或不打开这些开关时，原来的 JDBC 和 Redis 追踪不变。可直接升级监测中心，不新发 Agent。调用记录太多时，数据库、缓存、消息和服务详情仍能看次数、错误和耗时。Kafka 与环境名仍可用。Rabbit 消息观测仍需 Agent **`≥ 0.8.0`** 并开启 `rabbit-tracing-enabled`。变更详见 [CHANGELOG](CHANGELOG.md)。

---

## 快速开始（两步）

### 1. 启动监测中心

**Docker（推荐）**

```bash
docker run --rm -p 9966:9966 \
  -e SPRING_INSIGHT_SERVER_STORAGE_MODE=sqlite \
  -e SPRING_INSIGHT_SERVER_STORAGE_SQLITE_PATH=/data/insight.db \
  -v spring-insight-data:/data \
  ghcr.io/iweidujiang/spring-insight-server:2.6.0
```

或在仓库根目录：`docker compose up -d`（默认镜像与上表版本一致；持久化默认 **sqlite**）。

**可执行 jar**

从 [Releases](https://github.com/iweidujiang/spring-insight/releases) 下载 `insight-server-2.6.0.jar`（需 JDK 17+）：

```bash
java -jar insight-server-2.6.0.jar \
  --spring.insight.server.storage.mode=sqlite \
  --spring.insight.server.storage.sqlite.path=./data/insight.db
```

不设 `storage.mode` 时 jar 默认为内存（重启清空），适合临时试用。

浏览器打开 <http://localhost:9966/>。

- 官方 `compose.yaml` 默认**不**开控制台登录；持久化推荐 **sqlite**（可用 `INSIGHT_STORAGE_MODE=file` 继续用旧 JSON 落盘）
- 本地开发用 `compose.dev.yaml` 时默认 `admin` / `1`（可用 `.env` 改密码或关闭鉴权），另有只读账号 `viewer` / `1`，只能看、不能改设置或清库
- 官方编排和直接跑 jar 默认没有只读账号。需要时再打开，并另配一套用户名和密码。关掉只读开关并重启，就回到只有管理员
- 告警、AI、SLO 等在控制台 **设置** 页配置
- 上报口令和控制台登录在「设置 → 安全」里保存，立刻生效，重启还在。用 Docker 或 jar 都不用改配置文件。口令只存校验值，页面不显示原文。业务侧仍填原来的口令
- **换存储模式不会自动迁移数据**（`spans.json` 与 `insight.db` 互不相通）；关于页 / 设置页也会提示推荐与注意

### 2. 业务服务接入

```xml
<dependency>
  <groupId>io.github.iweidujiang</groupId>
  <artifactId>spring-insight-agent-starter</artifactId>
  <version>0.10.0</version>
</dependency>
```

```yaml
spring:
  application:
    name: my-service
  insight:
    server-url: http://localhost:9966
```

造几笔跨服务调用，等几秒后刷新控制台即可。链路详情页可一键复制 Trace ID。

**可选能力（默认关闭）**

```yaml
spring:
  insight:
    # env: prod                         # 环境名，随心跳和链路上报；不填则不带。控制台顶栏可按它筛选
    jdbc-tracing-enabled: true          # 慢 SQL / 错误进「数据库」页；应用有 MyBatis 时，SQL 链路会带上 Mapper 方法名
    # jdbc-slow-threshold-ms: 500
    # redis-tracing-enabled: true       # 慢命令 / 错误进「缓存」页；同步和响应式命令共用这个开关
    # mongo-tracing-enabled: true       # 文档库追踪，默认关；需要 Agent 0.10.0 及以上。同步和响应式共用
    # mongo-slow-threshold-ms: 500      # 成功且快于该毫秒数的文档库调用不上报；错误总会留下
    # rabbit-tracing-enabled: true      # Rabbit 生产/消费 → 链路瀑布与「消息」页（不进服务拓扑）
    # kafka-tracing-enabled: true       # Kafka 生产/消费 →「消息」页按 Topic 汇总，并在服务拓扑里显示为消息节点（默认关；不计入热点依赖）
    # scheduled-tracing-enabled: true   # @Scheduled → 链路列表可搜 SCHEDULED 类名.方法名（默认关；失败总会上报，成功可按 scheduled-slow-threshold-ms 过滤）
    # adaptive-sampling-enabled: true   # 每秒新链路过多时少报成功；错误仍优先。默认关，目标默认 50 条/秒
    # HTTP 追踪默认开。OkHttp 或 JDK HttpClient 交给 Spring 容器时，出站调用会出现在链路里
    # mdc-enabled: true                  # 默认开：处理请求时把链路编号放进日志上下文。关掉则不再写入
    jvm-metrics:
      enabled: true                     # 服务详情看堆 / GC / 线程曲线
```

文档库要 Agent / Starter **`0.10.0`** 及以上，并打开 `mongo-tracing-enabled`。业务里已有 Spring Data MongoDB 或对应的同步、响应式驱动时才会采集；没有驱动就跳过。同步和响应式用同一个开关。只记录集合和动作，例如 `find`、`insertOne`，不记录文档或查询条件原文。出错总会留下；成功的调用默认只留下慢于 500 毫秒的。

测过的范围：联调用的是 Spring Boot **3.5.9** 带上的 Spring Data MongoDB **4.5** 和 Mongo 驱动 **5.5**，示例走同步访问。Boot **2.7.18** 带上的驱动 **4.6**，在 Agent 单测里覆盖了同步和响应式包装。Boot 2.7 用 Boot2 坐标，开关相同。其它驱动版本只要有对应的类也会尝试装配，但不在这次测过的范围里。

打开后，链路瀑布能看到这些调用。数据库页按集合和动作汇总，拓扑上把文档库画成数据依赖。

响应式 Redis 不另开开关。打开已有的 `redis-tracing-enabled` 后，响应式命令和同步命令一样进入链路；缓存页把它们按命令放在一起。仍用 **`0.9.x`** 时，同步 Redis 追踪保持原样，响应式命令不会开始采集。

业务日志要看见和链路详情相同的编号，保持上面的开关为开，并加上：

```yaml
logging:
  pattern:
    level: "%5p [traceId=%X{traceId:-}]"
```

同一条请求里的日志编号与控制台链路详情一致。关掉后不再写入。

完整联调可参考示例仓 [spring-insight-sca-demo](https://github.com/iweidujiang/spring-insight-sca-demo)：

```bash
# 网关造数（需 demo 已起 RabbitMQ；控制台看侧栏「消息」和链路瀑布）
curl "http://localhost:8080/call-rabbit-roundtrip"
```

其它常用造数：`/order/create`、`/call-jdbc-slow`、`/call-redis-mix`、`/call-redis-reactive`、`/call-mongo-note`。详见该仓 README。

Spring Boot **2.7.x** 请使用 Boot2 坐标（`spring-insight-agent-starter-boot2` / `insight-agent-boot2`，版本同为 `0.10.0`），见 Central 与 [CHANGELOG](CHANGELOG.md) Agent 章节。

---

## 放到 HTTPS 后面

监测中心自己只监听 HTTP `9966`，证书放在前面的 Nginx 或 Caddy 上，不在 Server 里配证书。控制台在网站根路径，反代整站即可，不要挂到子目录。

浏览器打开对外的 `https://你的域名/`。业务服务的 `server-url` 继续写内网地址（例如 `http://insight-server:9966`），上报不必绕到公网。告警消息里的链接要指向对外地址时，在控制台「设置」里把控制台地址写成这个 HTTPS 根地址。

监测中心在代理后面时，加上环境变量 `SERVER_FORWARD_HEADERS_STRATEGY=framework`，让它知道外面是 HTTPS。

### 本机先看一眼

监测中心已经在 `9966` 时，在仓库里执行：

```powershell
cd deploy\reverse-proxy
docker compose up -d
```

浏览器打开 <https://localhost:8443/>。这是 Caddy 的本机临时证书，Edge / Chrome 会提示不受信任，选继续访问即可。页面应和 <http://localhost:9966/> 一样。看完可在该目录执行 `docker compose down`，监测中心不用停。

### Caddy（正式域名）

域名已解析到这台机器，且 80 / 443 对公网开放时，Caddy 会自己申请证书：

```
insight.example.com {
	reverse_proxy 127.0.0.1:9966
}
```

### Nginx

示例在 `deploy/reverse-proxy/nginx.conf`。把证书路径和域名换成你的，再重载 Nginx。请求体示例放宽到 8m，避免上报或导入排障包被代理截断。

---

## 核心能力

<img width="2341" height="530" alt="Spring Insight 控制台一览" src="https://github.com/user-attachments/assets/80bbebee-1397-4ebd-abcf-d09d598f0a16" />

| 能力 | 说明 |
|------|------|
| HTTP 采集 | Feign、WebClient、Gateway、RestTemplate、RestClient 等；跨服务透传 Trace |
| 仪表盘 | KPI、时段摘要、健康 / 慢服务、库与缓存卡片、最近请求；无数据时有接入引导。明细太多或已被清掉时，可在设置里打开分钟汇总，错误率和 p95 仍能看，并标明是汇总 |
| 服务拓扑 | 依赖关系与健康分着色；可选环形 / 力导向 / 层次布局，可按调用量过滤弱边；JDBC、缓存和 Rabbit 目的地不进拓扑，Kafka Topic 以消息节点显示，文档库按实例显示为数据依赖 |
| 链路追踪 | 列表筛选、瀑布图（关键路径、SQL 预览、异常高亮）；可复制含筛选的分享链接；可对比两条 Trace、下载脱敏排障包。设置 → 存储可以把排障包导入这台监测中心，再打开那条链路；单个文件有大小和条数上限 |
| 数据库 / 缓存 / 消息 | JDBC / Redis / 文档库 / Rabbit / Kafka 追踪（默认关）；SQL 指纹、文档库按集合、缓存按命令汇总，同步和响应式 Redis 命令放在一起；侧栏「消息」分开看 Rabbit 目的地和 Kafka Topic；均可与链路互相跳转 |
| 错误与告警 | 错误分析；告警历史（同一条在恢复前反复触发时累加次数）；钉钉 / 飞书 / 企微 / 邮件 / Webhook，消息可带深链回控制台 |
| 服务与 JVM | 服务列表 / 详情（列表写出环境名）；在线 / 沉默（可合并心跳）；关于页可见推荐 Agent 版本；可选 JVM 运行时曲线 |
| 体验 | 统一时间窗（近 N 小时或自定义起止）；顶栏可按环境筛选，仪表盘、拓扑和链路一起变；亮 / 暗 / 跟随系统主题 |

---

## 长什么样

### 仪表盘

KPI、时段摘要、健康 / 慢服务、库与缓存、最近请求。

<img width="2315" height="837" alt="仪表盘" src="https://github.com/user-attachments/assets/fb6113f8-74e5-4eff-ba49-13f8f8ee3091" />

### 服务拓扑

调用关系、健康分图例；可切换布局并过滤弱边。

<img width="2287" height="661" alt="服务拓扑" src="https://github.com/user-attachments/assets/e451660f-ec3c-409c-9f76-3fd97b04ecf9" />

### 数据库

按库汇总、SQL 指纹与最近 JDBC；文档库按集合和动作分开汇总。可打开样例链路，并从集合回到对应链路。

<img width="2214" height="486" alt="数据库" src="https://github.com/user-attachments/assets/030d71c0-2b02-4c8b-bd74-ce52319df075" />

### 缓存

侧栏「缓存」：Redis KPI、按实例聚合与最近命令。同步和响应式命令按 GET / SET 等放在一起。

### 链路追踪

请求列表与瀑布详情；可只看关键路径、预览 SQL。

<img width="2281" height="294" alt="链路列表" src="https://github.com/user-attachments/assets/28a87049-c5f9-40bd-9dcf-7621dde343e5" />

<img width="2298" height="677" alt="链路瀑布" src="https://github.com/user-attachments/assets/5bd0ff90-9655-4bc0-a9bd-b768e30bc7c4" />

### 错误分析

按服务与错误类型汇总，便于下钻到链路。

<img width="2300" height="782" alt="错误分析" src="https://github.com/user-attachments/assets/8f408da0-071c-4772-a791-70bcb606207c" />

---

## 架构与版本

```text
业务微服务 × N  ── Starter ──►  埋点、异步批量上报
独立进程 × 1    ── Docker / jar ──►  insight-server :9966（存储 + API + 控制台）
```

| 模块 | 角色 | 当前版本 |
|------|------|----------|
| `spring-insight-agent-starter` | 业务侧依赖（Boot3） | `0.10.0`（Maven Central） |
| `insight-server` | 监测中心（含控制台） | `2.6.0`（GHCR / Release jar） |

Agent 与 Server **分线发版**：控制台与查询能力升 Server 即可；只有埋点 / 协议变更才需要升 Agent。升级说明见 [CHANGELOG](CHANGELOG.md)。

---

## 文档与社区

| 文档 | 说明 |
|------|------|
| [CHANGELOG](CHANGELOG.md) | Server / Agent 版本说明与升级注意 |
| [CONTRIBUTING](CONTRIBUTING.md) | 如何改 Agent / Server / UI、提 Issue / PR |
| [Releases](https://github.com/iweidujiang/spring-insight/releases) | 镜像 tag 与可执行 jar |
| [sca-demo](https://github.com/iweidujiang/spring-insight-sca-demo) | 多服务联调造数示例 |

文章：[掘金专栏](https://juejin.cn/column/7593077945015926811) · [CSDN 专栏](https://blog.csdn.net/iweidujiang/category_13115295.html?fromshare=blogcolumn&sharetype=blogcolumn&sharerId=13115295&sharerefer=PC&sharesource=iweidujiang&sharefrom=from_link) · [微信公众号](https://mp.weixin.qq.com/mp/appmsgalbum?__biz=MzI1MDU1MjkxOQ==&action=getalbum&album_id=4333089336431689750&scene=126&sessionid=#wechat_redirect)

---

## 许可

[Apache License 2.0](LICENSE)

欢迎 Star；问题与建议请开 [Issue](https://github.com/iweidujiang/spring-insight/issues)（请选用模板）。
