<template>
  <div class="si-page fade-in si-about">
    <SiPageHeader class="si-about__header" title="关于" icon="InfoFilled">
      <el-tag type="info" effect="plain" size="small" round>
        <el-icon class="si-about__icon--me-1"><Clock /></el-icon>{{ currentTime }}
      </el-tag>
    </SiPageHeader>

    <div class="si-about__info">
      <el-card class="si-about__card" shadow="never" aria-label="项目信息">
        <template #header>
          <h3 class="si-about__card-title"><el-icon><Box /></el-icon>项目信息</h3>
        </template>
        <dl class="si-about__dl">
          <div>
            <dt>项目名称</dt>
            <dd>Spring Insight</dd>
          </div>
          <div>
            <dt>版本</dt>
            <dd class="si-about__versions">
              <span class="si-about__ver"><b>{{ serverVersion }}</b><em>Server</em></span>
              <span class="si-about__ver"><b>{{ agentVersion }}</b><em>推荐 Agent</em></span>
            </dd>
          </div>
          <div>
            <dt>描述</dt>
            <dd>面向 Spring 微服务的轻量分布式监测中心（Agent + Server）</dd>
          </div>
          <div>
            <dt>技术栈</dt>
            <dd>
              <ul class="si-about__tags">
                <li v-for="tag in techTags" :key="tag">
                  <el-tag size="small" effect="plain" type="success" round>{{ tag }}</el-tag>
                </li>
              </ul>
            </dd>
          </div>
        </dl>
      </el-card>
      <el-card class="si-about__card" shadow="never" aria-label="系统信息">
        <template #header>
          <h3 class="si-about__card-title"><el-icon><Monitor /></el-icon>系统信息</h3>
        </template>
        <dl class="si-about__dl">
          <div>
            <dt>界面</dt>
            <dd>Vue 3 + TypeScript + Vite</dd>
          </div>
          <div>
            <dt>默认端口</dt>
            <dd class="si-about__num">9966</dd>
          </div>
          <div>
            <dt>存储模式</dt>
            <dd>
              <span>{{ storageModeLabel }}</span>
              <p v-if="storageHint" class="si-about__storage-hint">{{ storageHint }}</p>
            </dd>
          </div>
          <div>
            <dt>已存 Span</dt>
            <dd class="si-about__num">{{ storedSpansLabel }}</dd>
          </div>
          <div>
            <dt>已淘汰 Span</dt>
            <dd class="si-about__num">{{ evictedSpansLabel }}</dd>
          </div>
          <div>
            <dt>页面加载时间</dt>
            <dd>{{ pageLoadTime }}</dd>
          </div>
          <div>
            <dt>GitHub</dt>
            <dd>
              <a href="https://github.com/iweidujiang/spring-insight" target="_blank" rel="noopener noreferrer">
                <el-icon class="si-about__icon--me-1"><Link /></el-icon>iweidujiang/spring-insight
              </a>
            </dd>
          </div>
          <div>
            <dt>接口</dt>
            <dd class="si-about__links">
              <a href="/v3/api-docs" target="_blank" rel="noopener noreferrer">/v3/api-docs</a>
              <a href="/swagger-ui.html" target="_blank" rel="noopener noreferrer">Swagger UI</a>
            </dd>
          </div>
        </dl>
      </el-card>
    </div>

    <el-card class="si-about__compat" shadow="never" aria-label="版本配套">
      <template #header>
        <div class="si-about__demo-head">
          <h5 class="si-about__demo-title"><el-icon class="si-about__icon--me-2"><Warning /></el-icon>版本配套</h5>
          <span class="si-about__demo-sub">监测中心与业务侧 Agent</span>
        </div>
      </template>
      <SiAlert
        v-if="compatSummary"
        :tone="compatAlertTone"
        class="si-about__compat-alert"
      >
        {{ compatSummary }}
      </SiAlert>
      <p v-if="compatHint" class="si-about__compat-hint">{{ compatHint }}</p>
      <div v-if="reportedAgents.length > 0" class="si-about__compat-table-wrap">
        <table class="si-about__compat-table">
          <thead>
            <tr>
              <th>服务</th>
              <th>环境</th>
              <th>上报 Agent</th>
              <th>协议</th>
              <th>状态</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="row in reportedAgents" :key="String(row.service_name)">
              <td>{{ row.service_name }}</td>
              <td>{{ row.env || '—' }}</td>
              <td class="si-about__num">{{ row.agent_version || '—' }}</td>
              <td>{{ row.protocol || '—' }}</td>
              <td>
                <el-tag size="small" effect="plain" round :type="compatTagType(row.compat)">
                  {{ compatLabel(row.compat) }}
                </el-tag>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p v-else class="si-about__compat-empty">尚无业务服务上报版本。接入并启动后，心跳或链路上报会显示在此。</p>
    </el-card>

    <el-card id="setup" class="si-about__setup" shadow="never" aria-label="业务服务接入">
      <template #header>
        <div class="si-about__demo-head">
          <h5 class="si-about__demo-title"><el-icon class="si-about__icon--me-2"><Connection /></el-icon>业务服务接入</h5>
          <span class="si-about__demo-sub">详细步骤与可复制片段</span>
        </div>
      </template>
      <ol class="si-about__setup-list">
        <li>
          <strong>引入 Starter</strong>
          <pre class="si-about__code"><code>&lt;dependency&gt;
  &lt;groupId&gt;io.github.iweidujiang&lt;/groupId&gt;
  &lt;artifactId&gt;spring-insight-agent-starter&lt;/artifactId&gt;
  &lt;version&gt;{{ agentVersionForSnippet }}&lt;/version&gt;
&lt;/dependency&gt;</code></pre>
          <el-button size="small" plain @click="copyMaven">复制依赖</el-button>
        </li>
        <li>
          <strong>配置监测中心地址</strong>
          <pre class="si-about__code"><code>spring:
  application:
    name: my-service
  insight:
    server-url: http://localhost:9966</code></pre>
          <el-button size="small" plain @click="copyYaml">复制配置</el-button>
        </li>
        <li>
          <strong>造流量并刷新控制台</strong>
          <span>启动业务服务，访问几个接口后回到仪表盘或拓扑点击刷新。</span>
        </li>
      </ol>
      <p v-if="copyHint" class="si-about__copy-hint" role="status">{{ copyHint }}</p>
    </el-card>

    <el-card class="si-about__demo" shadow="never" aria-label="演示路径">
      <template #header>
        <div class="si-about__demo-head">
          <h5 class="si-about__demo-title"><el-icon class="si-about__icon--me-2"><VideoPlay /></el-icon>三分钟演示路径</h5>
          <span class="si-about__demo-sub">配套 Agent 开启 JDBC / Redis 追踪更完整</span>
        </div>
      </template>
      <ol class="si-about__demo-list">
        <li v-for="(step, i) in demoSteps" :key="i">
          <RouterLink v-if="step.to" :to="step.to" class="si-about__demo-link">{{ step.label }}</RouterLink>
          <strong v-else>{{ step.label }}</strong>
          <span>{{ step.hint }}</span>
        </li>
      </ol>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, onMounted, onUnmounted, watch } from 'vue'
import { RouterLink, useRoute } from 'vue-router'
import { Clock, Box, Monitor, Link, VideoPlay, Connection, Warning } from '@element-plus/icons-vue'
import axios from 'axios'
import SiPageHeader from '../components/SiPageHeader.vue'
import SiAlert from '../components/SiAlert.vue'

type ReportedAgentRow = {
  service_name?: string
  env?: string | null
  agent_version?: string | null
  protocol?: string | null
  compat?: string | null
}

const route = useRoute()
const currentTime = ref('')
const pageLoadTime = ref('')
const serverVersion = ref('…')
const agentVersion = ref('…')
const storageMode = ref('')
const storedSpans = ref<number | null>(null)
const evictedSpans = ref<number | null>(null)
const copyHint = ref('')
const compatSummary = ref('')
const compatHint = ref('')
const mismatchCount = ref(0)
const reportedAgents = ref<ReportedAgentRow[]>([])
let timeInterval: number | null = null
let hintTimer: number | null = null

const storageModeNorm = computed(() => String(storageMode.value || '').trim().toLowerCase())

const storageModeLabel = computed(() => {
  const m = storageModeNorm.value
  if (!m) return '—'
  if (m === 'sqlite') return 'sqlite（推荐持久化）'
  if (m === 'file') return 'file（JSON 落盘）'
  if (m === 'memory') return 'memory（重启清空）'
  return m
})

const storageHint = computed(() => {
  const m = storageModeNorm.value
  if (m === 'sqlite') {
    return 'Compose / Docker 默认推荐此模式；换模式不会自动迁移已有数据。'
  }
  if (m === 'file') {
    return '仍可用。新部署推荐改为 sqlite；已有 spans.json 不会自动迁入数据库。'
  }
  if (m === 'memory') {
    return '适合临时试用。需要重启后仍保留链路时，请改用 sqlite（见 Compose / README）。'
  }
  return ''
})

function formatSpanCount(n: number | null): string {
  return n == null ? '—' : n.toLocaleString('zh-CN')
}

const storedSpansLabel = computed(() => formatSpanCount(storedSpans.value))
const evictedSpansLabel = computed(() => formatSpanCount(evictedSpans.value))

const agentVersionForSnippet = computed(() => {
  const v = agentVersion.value.trim()
  return !v || v === '…' || v === 'unknown' ? '0.8.0-SNAPSHOT' : v
})

const compatAlertTone = computed<'info' | 'warning' | 'success'>(() => {
  if (mismatchCount.value > 0) return 'warning'
  if (reportedAgents.value.length > 0) return 'success'
  return 'info'
})

function compatLabel(compat: string | null | undefined): string {
  switch (String(compat || '').toLowerCase()) {
    case 'ok':
      return '一致'
    case 'mismatch':
      return '不一致'
    default:
      return '未知'
  }
}

function compatTagType(compat: string | null | undefined): 'success' | 'warning' | 'info' {
  switch (String(compat || '').toLowerCase()) {
    case 'ok':
      return 'success'
    case 'mismatch':
      return 'warning'
    default:
      return 'info'
  }
}

const techTags = ['Spring Boot 3.5', 'Java 17+', 'Vue 3', 'TypeScript', 'ECharts']

const demoSteps = [
  { to: '/', label: '仪表盘', hint: '看 KPI、时段摘要、库/缓存卡片与最近请求' },
  { to: '/topology', label: '拓扑图', hint: '确认服务依赖边' },
  { to: '/jdbc', label: '数据库', hint: '开启 jdbc-tracing-enabled 后看慢 SQL / 错误' },
  { to: '/redis', label: '缓存', hint: '开启 redis-tracing-enabled 后看慢命令 / 错误' },
  { to: '/messaging', label: '消息', hint: '开启 rabbit 或 kafka 追踪后，分开看交换机 / 队列和 Topic' },
  { to: '/traces', label: '链路详情', hint: '打开一条 Trace →「排障包」下载；换一台监测中心时，到设置 → 存储导入' },
  { to: '/settings?section=ai', label: '设置 · AI', hint: '看就绪态 / 模型 / 失败原因；未配齐时按钮灰显有提示' }
]

const updateCurrentTime = () => {
  currentTime.value = new Date().toTimeString().split(' ')[0]
}

/**
 * 从 health 读取 Server / 推荐 Agent 版本与配套说明。
 */
async function loadServerMeta() {
  try {
    const { data } = await axios.get('/api/v1/health', { timeout: 8000 })
    serverVersion.value = data?.serverVersion || data?.version || 'unknown'
    agentVersion.value =
      data?.recommendedAgentVersion || data?.agentVersion || 'unknown'
    storageMode.value = data?.storageMode || ''
    storedSpans.value = Number.isFinite(Number(data?.storedSpans)) ? Number(data.storedSpans) : null
    evictedSpans.value = Number.isFinite(Number(data?.evictedSpans)) ? Number(data.evictedSpans) : null
    const compat = data?.compatibility
    compatSummary.value = String(compat?.summary || '')
    compatHint.value = String(compat?.hint || '')
    mismatchCount.value = Number(compat?.mismatchCount || 0)
    const rows = Array.isArray(compat?.reportedAgents)
      ? compat.reportedAgents
      : Array.isArray(data?.reportedAgents)
        ? data.reportedAgents
        : []
    reportedAgents.value = rows as ReportedAgentRow[]
  } catch {
    serverVersion.value = 'unknown'
    agentVersion.value = 'unknown'
    storedSpans.value = null
    evictedSpans.value = null
    compatSummary.value = ''
    compatHint.value = ''
    mismatchCount.value = 0
    reportedAgents.value = []
  }
}

function flashHint(text: string) {
  copyHint.value = text
  if (hintTimer != null) window.clearTimeout(hintTimer)
  hintTimer = window.setTimeout(() => {
    copyHint.value = ''
    hintTimer = null
  }, 2000)
}

async function copyText(text: string, okMsg: string) {
  try {
    await navigator.clipboard.writeText(text)
    flashHint(okMsg)
  } catch {
    flashHint('复制失败，请手动选择上方代码')
  }
}

function copyMaven() {
  const snippet = `<dependency>
  <groupId>io.github.iweidujiang</groupId>
  <artifactId>spring-insight-agent-starter</artifactId>
  <version>${agentVersionForSnippet.value}</version>
</dependency>`
  void copyText(snippet, '已复制 Maven 依赖')
}

function copyYaml() {
  const snippet = `spring:
  application:
    name: my-service
  insight:
    server-url: http://localhost:9966`
  void copyText(snippet, '已复制 YAML 配置')
}

async function scrollToSetupHash() {
  if (route.hash !== '#setup') return
  await nextTick()
  document.getElementById('setup')?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

onMounted(() => {
  pageLoadTime.value = new Date().toLocaleString('zh-CN')
  updateCurrentTime()
  timeInterval = window.setInterval(updateCurrentTime, 1000)
  void loadServerMeta().then(() => scrollToSetupHash())
})

watch(
  () => route.hash,
  () => {
    void scrollToSetupHash()
  }
)

onUnmounted(() => {
  if (timeInterval) clearInterval(timeInterval)
  if (hintTimer != null) window.clearTimeout(hintTimer)
})
</script>

<style scoped>
.si-about__header {
  margin-bottom: 0.5rem;
}

.si-about__icon--me-1 {
  margin-right: 0.25rem;
}

.si-about__icon--me-2 {
  margin-right: 0.5rem;
}

.si-about__info {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 0.75rem;
  align-items: stretch;
}

.si-about__card {
  margin: 0;
  border-radius: 10px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
  --el-card-border-color: var(--card-border);
  --el-card-bg-color: var(--card-bg);
  --el-card-padding: 1.05rem 1.15rem 1.15rem;
}

.si-about__card :deep(.el-card__header) {
  padding: 1.05rem 1.15rem 0;
  border-bottom: none;
}

.si-about__card :deep(.el-card__body) {
  padding: 0.85rem 1.15rem 1.15rem;
}

.si-about__card-title {
  display: flex;
  align-items: center;
  gap: 0.45rem;
  margin: 0;
  font-size: 1rem;
  font-weight: 700;
  line-height: 1.3;
  color: var(--si-ink);
}

.si-about__card-title .el-icon {
  color: var(--si-brand);
  font-size: 0.95rem;
}

.si-about__dl {
  margin: 0;
  display: flex;
  flex-direction: column;
  gap: 0.72rem;
}

.si-about__dl > div {
  display: grid;
  grid-template-columns: 4.75rem minmax(0, 1fr);
  gap: 0.75rem;
  align-items: start;
}

.si-about__dl dt {
  margin: 0;
  padding-top: 0.08rem;
  font-size: 0.84rem;
  font-weight: 600;
  line-height: 1.45;
  color: var(--si-ink-soft);
}

.si-about__storage-hint {
  margin: 0.35rem 0 0;
  font-size: 0.78rem;
  font-weight: 500;
  line-height: 1.45;
  color: var(--si-muted);
}

.si-about__dl dd {
  margin: 0;
  font-size: 0.9rem;
  line-height: 1.45;
  color: var(--si-ink);
}

.si-about__versions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.3rem 0.9rem;
}

.si-about__ver {
  display: inline-flex;
  align-items: baseline;
  gap: 0.3rem;
}

.si-about__ver b {
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-weight: 700;
  letter-spacing: -0.02em;
}

.si-about__ver em {
  font-style: normal;
  font-size: 0.78rem;
  font-weight: 600;
  color: var(--si-ink-soft);
}

.si-about__num {
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-weight: 700;
  letter-spacing: -0.02em;
}

.si-about__tags {
  display: flex;
  flex-wrap: wrap;
  gap: 0.35rem;
  margin: 0;
  padding: 0;
  list-style: none;
}

.si-about__tags li {
  display: inline-flex;
  line-height: 1;
}

.si-about__links {
  display: flex;
  flex-wrap: wrap;
  gap: 0.2rem 0.75rem;
}

.si-about__dl a {
  color: var(--si-brand);
  text-decoration: none;
}

.si-about__dl a:hover {
  text-decoration: underline;
}

@media (max-width: 800px) {
  .si-about__info {
    grid-template-columns: 1fr;
  }
}

.si-about__setup,
.si-about__demo,
.si-about__compat {
  margin-top: 0.75rem;
  border-radius: 14px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
  --el-card-border-color: var(--card-border);
  --el-card-bg-color: var(--card-bg);
  scroll-margin-top: 1rem;
}

.si-about__setup :deep(.el-card__header),
.si-about__demo :deep(.el-card__header),
.si-about__compat :deep(.el-card__header) {
  padding: 1rem 1.1rem 0;
  border-bottom: none;
}

.si-about__setup :deep(.el-card__body),
.si-about__demo :deep(.el-card__body),
.si-about__compat :deep(.el-card__body) {
  padding: 0.75rem 1.1rem 1.15rem;
}

.si-about__compat-alert {
  margin-bottom: 0.65rem;
}

.si-about__compat-hint {
  margin: 0 0 0.75rem;
  font-size: 0.82rem;
  line-height: 1.5;
  color: var(--si-muted);
}

.si-about__compat-empty {
  margin: 0;
  font-size: 0.86rem;
  line-height: 1.5;
  color: var(--si-muted);
}

.si-about__compat-table-wrap {
  overflow-x: auto;
}

.si-about__compat-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 0.86rem;
  color: var(--si-ink);
}

.si-about__compat-table th,
.si-about__compat-table td {
  padding: 0.45rem 0.5rem;
  text-align: left;
  border-bottom: 1px solid var(--card-border);
}

.si-about__compat-table th {
  font-size: 0.78rem;
  font-weight: 650;
  color: var(--si-ink-soft);
}

.si-about__setup-list {
  margin: 0;
  padding-left: 1.25rem;
  display: flex;
  flex-direction: column;
  gap: 0.95rem;
  color: var(--si-ink);
  font-size: 0.9rem;
  line-height: 1.5;
}

.si-about__setup-list li {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 0.45rem;
}

.si-about__setup-list li > span {
  color: var(--si-muted);
  font-size: 0.86rem;
}

.si-about__code {
  margin: 0;
  width: 100%;
  box-sizing: border-box;
  padding: 0.65rem 0.75rem;
  border-radius: 8px;
  border: 1px solid var(--si-form-border, var(--card-border));
  background: var(--si-surface-2, var(--si-paper-deep));
  overflow-x: auto;
  font-size: 0.78rem;
  line-height: 1.45;
  color: var(--si-ink);
}

.si-about__code code {
  font-family: var(--font-mono, ui-monospace, monospace);
  white-space: pre;
}

.si-about__copy-hint {
  margin: 0.65rem 0 0;
  font-size: 0.82rem;
  color: var(--success-color, #10b981);
}

.si-about__demo-list {
  margin: 0;
  padding-left: 1.25rem;
  display: flex;
  flex-direction: column;
  gap: 0.55rem;
  color: var(--si-ink);
  font-size: 0.9rem;
  line-height: 1.45;
}

.si-about__demo-list li {
  display: flex;
  flex-wrap: wrap;
  gap: 0.35rem 0.65rem;
  align-items: baseline;
}

.si-about__demo-list li > span {
  flex: 1 1 12rem;
  color: var(--si-muted);
  font-size: 0.82rem;
}

.si-about__demo-link {
  font-weight: 650;
  color: var(--si-brand);
  text-decoration: none;
}

.si-about__demo-link:hover {
  text-decoration: underline;
}

.si-about__demo-note {
  margin: 0;
  font-size: 0.8rem;
  line-height: 1.5;
  color: var(--si-muted);
}

.si-about__demo-head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 0.75rem;
  color: var(--si-ink);
}

.si-about__demo-title {
  margin: 0;
  font-size: 0.95rem;
  font-weight: 700;
  display: flex;
  align-items: center;
}

.si-about__demo-sub {
  font-size: 0.75rem;
  color: var(--si-muted);
}
</style>
