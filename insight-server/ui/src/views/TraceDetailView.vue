<template>
  <div class="si-page fade-in trace-detail-page">
    <div class="si-page__header">
      <div>
        <h2 class="page-title">
          <el-icon class="me-2"><Share /></el-icon>链路详情
        </h2>
        <p class="page-description si-trace-detail__desc">
          Trace ID：
          <button
            type="button"
            class="si-trace-detail__id"
            title="点击复制 Trace ID"
            aria-label="复制 Trace ID"
            @click="copyTraceId"
          >
            <code class="text-cyan">{{ traceId }}</code>
          </button>
          <el-button
            link
            type="primary"
            size="small"
            class="si-trace-detail__copy-btn"
            title="复制 Trace ID"
            aria-label="复制 Trace ID"
            @click="copyTraceId"
          >
            <el-icon><CopyDocument /></el-icon>
          </el-button>
        </p>
      </div>
      <div class="si-page__toolbar">
        <el-button
          v-if="timeline.errorCount > 0"
          type="danger"
          plain
          size="small"
          title="上一个异常 Span"
          @click="jumpError(-1)"
        >
          <el-icon class="me-1"><ArrowUp /></el-icon> 异常
        </el-button>
        <el-button
          v-if="timeline.errorCount > 0"
          type="danger"
          plain
          size="small"
          title="下一个异常 Span"
          @click="jumpError(1)"
        >
          异常 <el-icon class="ms-1"><ArrowDown /></el-icon>
        </el-button>
        <el-button
          size="small"
          :type="criticalOnly ? 'warning' : 'default'"
          :plain="!criticalOnly"
          :disabled="loading || spans.length === 0"
          title="只显示关键路径上的 Span，便于看清主耗时链"
          @click="toggleCriticalOnly"
        >
          {{ criticalOnly ? '全部 Span' : '仅关键路径' }}
        </el-button>
        <el-button size="small" @click="goBack">
          <el-icon class="me-1"><ArrowLeft /></el-icon>返回
        </el-button>
        <el-button
          size="small"
          :disabled="loading || spans.length === 0"
          title="复制脱敏 Context JSON，可粘贴到任意 LLM"
          @click="copyTraceContext"
        >
          <el-icon class="me-1"><MagicStick /></el-icon>复制 Context
        </el-button>
        <el-button
          size="small"
          :loading="exportingPack"
          :disabled="loading || exportingPack || spans.length === 0"
          title="下载脱敏排障包（Trace Context + 版本 + 时段摘要）"
          @click="downloadTroubleshootPack"
        >
          <el-icon v-if="!exportingPack" class="me-1"><Download /></el-icon>
          {{ exportingPack ? '导出中…' : '排障包' }}
        </el-button>
        <el-button
          type="info"
          plain
          size="small"
          :loading="explaining"
          :disabled="loading || explaining || spans.length === 0 || !aiStatus.invokeReady"
          :title="aiExplainTitle"
          @click="runExplain"
        >
          <el-icon v-if="!explaining" class="me-1"><Lightning /></el-icon>
          {{ explaining ? '解释中…' : 'AI 解释' }}
        </el-button>
        <el-button type="primary" size="small" :loading="loading" @click="load">
          <el-icon v-if="!loading" class="me-1"><Refresh /></el-icon>
          刷新
        </el-button>
      </div>
    </div>

    <SiAlert v-if="copyHint" tone="success" class="si-trace-detail-alert">{{ copyHint }}</SiAlert>
    <SiAlert v-if="explainHint" tone="warning" class="si-trace-detail-alert">{{ explainHint }}</SiAlert>
    <SiAlert v-if="loadError" tone="danger" class="si-trace-detail-alert">{{ loadError }}</SiAlert>
    <SiAlert v-if="deeplinkHint" tone="warning" class="si-trace-detail-alert">{{ deeplinkHint }}</SiAlert>

    <SiLoading v-if="loading" text="加载中..." />

    <template v-else>
      <SiEmpty v-if="spans.length === 0" :icon="InfoFilled">
        <p>{{ TRACE_NOT_FOUND }}</p>
        <p class="si-trace-empty-hint">{{ EMPTY_HINT_RELAX }}</p>
      </SiEmpty>

      <template v-else>
        <!-- 摘要细条：高度让给瀑布 -->
        <section class="trace-strip" aria-label="链路摘要">
          <div class="trace-strip__item">
            <span class="trace-strip__label">总耗时</span>
            <span class="trace-strip__value">{{ formatDuration(timeline.totalDurationMs) }}</span>
          </div>
          <div class="trace-strip__item">
            <span class="trace-strip__label">Span</span>
            <span class="trace-strip__value">{{ spans.length }}</span>
          </div>
          <div class="trace-strip__item">
            <span class="trace-strip__label">服务</span>
            <span class="trace-strip__value">{{ timeline.serviceCount }}</span>
          </div>
          <div class="trace-strip__item">
            <span class="trace-strip__label">异常</span>
            <span class="trace-strip__value" :class="{ 'is-danger': timeline.errorCount > 0 }">
              {{ timeline.errorCount }}
            </span>
          </div>
        </section>

        <!-- 主舞台：瀑布 + 右栏选中 Span -->
        <div class="trace-stage">
          <section class="trace-stage__main" aria-label="调用时间线">
            <div class="trace-stage__head">
              <h3 class="trace-stage__title">
                <el-icon class="me-2"><Operation /></el-icon>调用时间线
                <span v-if="spanFilterActive" class="trace-stage__badge">{{ spanFilterBadge }}</span>
              </h3>
              <span class="trace-waterfall-hint">
                点击聚焦后 ↑↓ 选 Span · 橙边=关键路径 · 红条脉冲=异常 · JDBC 行可看 SQL 预览
              </span>
            </div>

            <div class="trace-span-filter">
              <el-input
                v-model="opQuery"
                size="small"
                clearable
                placeholder="按操作名过滤"
                aria-label="按操作名过滤"
                class="trace-span-filter__op"
                @clear="onSpanFilterChange"
              />
              <el-button
                size="small"
                :type="errorsOnly ? 'danger' : 'default'"
                :plain="!errorsOnly"
                :disabled="timeline.errorCount === 0 && !errorsOnly"
                :title="timeline.errorCount === 0 ? '这条 Trace 没有错误 Span' : '只显示错误 Span'"
                @click="toggleErrorsOnly"
              >
                {{ errorsOnly ? '全部状态' : '只看错误' }}
              </el-button>
              <el-button
                v-if="opQuery.trim() || errorsOnly"
                size="small"
                @click="clearSpanFilters"
              >
                清空过滤
              </el-button>
            </div>

            <p v-if="visibleRows.length === 0" class="trace-waterfall-empty">
              没有匹配的 Span。清空操作名或关掉「只看错误」后会恢复。
            </p>

            <div
              v-show="visibleRows.length > 0"
              class="trace-waterfall"
              ref="waterfallEl"
              tabindex="0"
              role="listbox"
              aria-label="调用时间线，可用方向键选择 Span"
              @keydown="onWaterfallKeydown"
            >
              <div class="trace-waterfall__axis">
                <div class="trace-waterfall__axis-label"></div>
                <div class="trace-waterfall__axis-track">
                  <span
                    v-for="(t, i) in timeline.tickMarks"
                    :key="i"
                    class="trace-waterfall__tick"
                    :style="{ left: `${(i / (timeline.tickMarks.length - 1 || 1)) * 100}%` }"
                  >{{ formatDuration(t) }}</span>
                </div>
                <div class="trace-waterfall__axis-dur"></div>
              </div>

              <div
                v-for="(row, idx) in visibleRows"
                :key="row.span.spanId || idx"
                :data-span-id="row.span.spanId"
                class="trace-waterfall__row"
                role="option"
                :aria-selected="selectedSpanId === row.span.spanId"
                :class="{
                  'is-error': row.isError,
                  'is-active': selectedSpanId === row.span.spanId,
                  'is-critical': row.isOnCriticalPath
                }"
                :style="{ '--row-svc-color': row.color }"
                @click="onRowClick(row.span.spanId)"
              >
                <div class="trace-waterfall__meta" :style="{ paddingLeft: `${10 + row.depth * 14}px` }">
                  <div class="trace-waterfall__svc-row">
                    <span class="trace-waterfall__svc" :style="{ color: row.color }">{{ row.span.serviceName || '-' }}</span>
                    <span
                      v-if="normalizeSpanKind(row.span.spanKind)"
                      class="trace-waterfall__kind"
                      :class="'is-' + normalizeSpanKind(row.span.spanKind).toLowerCase()"
                    >{{ normalizeSpanKind(row.span.spanKind) }}</span>
                  </div>
                  <span class="trace-waterfall__op" :title="waterfallOpTitle(row)">{{ formatWaterfallOpLabel(row.span) }}</span>
                  <span
                    v-if="sqlPreviewFromSpan(row.span)"
                    class="trace-waterfall__sql"
                    :title="rawSqlFromSpan(row.span)"
                  >
                    <span v-if="sqlTypeFromSpan(row.span)" class="trace-waterfall__sql-type">{{ sqlTypeFromSpan(row.span) }}</span>
                    {{ maskSql(sqlPreviewFromSpan(row.span)) }}
                  </span>
                </div>
                <div class="trace-waterfall__track">
                  <div
                    class="trace-waterfall__bar"
                    :class="{ 'is-error': row.isError }"
                    :style="{
                      left: `${row.offsetPct}%`,
                      width: `${Math.min(row.widthPct, 100 - row.offsetPct)}%`,
                      background: row.isError ? 'var(--danger-color)' : row.color
                    }"
                    :title="barTitle(row)"
                  >
                    <span v-if="row.widthPct > 8" class="trace-waterfall__bar-label">{{ formatDuration(row.durationMs) }}</span>
                  </div>
                </div>
                <div class="trace-waterfall__dur">{{ formatDuration(row.durationMs) }}</div>
              </div>
            </div>
          </section>

          <aside class="trace-stage__aside" aria-label="选中 Span">
            <div class="trace-aside">
              <h3 class="trace-aside__title"><el-icon class="me-2"><InfoFilled /></el-icon>选中 Span</h3>

              <template v-if="selected">
                <el-tabs v-model="asideTab" class="trace-aside__tabs">
                  <el-tab-pane label="概要" name="summary">
                    <dl class="trace-selected">
                      <div><dt>服务</dt><dd>{{ selected.serviceName || '-' }}</dd></div>
                      <div><dt>操作</dt><dd>{{ selected.operationName || '-' }}</dd></div>
                      <div><dt>类型</dt><dd>{{ selected.spanKind || '-' }}</dd></div>
                      <div><dt>组件</dt><dd>{{ selected.component || '-' }}</dd></div>
                      <div><dt>端点</dt><dd>{{ selected.endpoint || '-' }}</dd></div>
                      <div><dt>耗时</dt><dd>{{ formatDuration(Number(selected.durationMs) || 0) }}</dd></div>
                      <div><dt>状态</dt><dd>{{ selected.statusCode || '-' }}</dd></div>
                      <div><dt>远端</dt><dd>{{ remoteLabel(selected) }}</dd></div>
                      <div v-if="selectedSql"><dt>SQL</dt><dd class="trace-selected__sql">{{ maskSql(selectedSql) }}</dd></div>
                      <div v-if="selectedMessagingDestination">
                        <dt>{{ selectedMessagingSystem === 'kafka' ? 'Topic' : '目的地' }}</dt>
                        <dd>{{ maskDestination(selectedMessagingDestination) }}</dd>
                      </div>
                      <div v-if="selectedMessagingOperation">
                        <dt>消息操作</dt>
                        <dd>{{ selectedMessagingOperation }}</dd>
                      </div>
                      <div v-if="selectedMongoCollection">
                        <dt>集合</dt>
                        <dd>{{ selectedMongoCollection }}</dd>
                      </div>
                      <div v-if="selectedMongoOperation">
                        <dt>文档库动作</dt>
                        <dd>{{ selectedMongoOperation }}</dd>
                      </div>
                      <div><dt>spanId</dt><dd><code>{{ selected.spanId }}</code></dd></div>
                      <div><dt>parent</dt><dd><code>{{ selected.parentSpanId || '(root)' }}</code></dd></div>
                    </dl>

                    <div v-if="selectedSql || selectedMessagingDestination || selectedMongoCollection" class="trace-aside__actions">
                      <el-button v-if="selectedSql" type="primary" plain size="small" @click="goSimilarSql">
                        <el-icon class="me-1"><Coin /></el-icon>同类 SQL
                      </el-button>
                      <el-button
                        v-if="selectedMessagingDestination"
                        type="primary"
                        plain
                        size="small"
                        @click="goSimilarMessaging"
                      >
                        <el-icon class="me-1"><Message /></el-icon>同类消息
                      </el-button>
                      <el-button
                        v-if="selectedMongoCollection"
                        type="primary"
                        plain
                        size="small"
                        @click="goSimilarMongo"
                      >
                        <el-icon class="me-1"><Coin /></el-icon>同类文档库
                      </el-button>
                    </div>
                  </el-tab-pane>

                  <el-tab-pane name="tags">
                    <template #label>
                      <span>Tags<span v-if="tagEntries.length" class="trace-aside__tab-count">{{ tagEntries.length }}</span></span>
                    </template>
                    <div v-if="tagEntries.length" class="trace-aside__tags">
                      <div class="trace-tags">
                        <span v-for="[k, v] in tagEntries" :key="k" class="trace-tag">
                          <em>{{ k }}</em>{{ v }}
                        </span>
                      </div>
                    </div>
                    <p v-else class="trace-aside__empty">这个 Span 没有额外 Tags</p>
                  </el-tab-pane>

                  <el-tab-pane name="hints">
                    <template #label>
                      <span>
                        排障提示
                        <span v-if="troubleshootHints.length" class="trace-aside__tab-count">{{ troubleshootHints.length }}</span>
                      </span>
                    </template>
                    <div
                      v-if="selected.errorCode || selected.errorMessage"
                      class="trace-error-box"
                    >
                      <div class="trace-error-box__title"><el-icon class="me-1"><WarningFilled /></el-icon>错误信息</div>
                      <div v-if="selected.errorCode"><strong>errorCode</strong>：{{ selected.errorCode }}</div>
                      <div v-if="selected.errorMessage" class="si-trace-error-msg">{{ selected.errorMessage }}</div>
                    </div>
                    <ul v-if="troubleshootHints.length" class="trace-hints">
                      <li v-for="(hint, index) in troubleshootHints" :key="index" class="trace-hints__item">
                        <strong>{{ hint.title }}</strong>
                        <p>{{ hint.detail }}</p>
                      </li>
                    </ul>
                    <p v-else class="trace-aside__empty">暂无突出排障线索，可先看概要或 Tags</p>
                  </el-tab-pane>
                </el-tabs>
              </template>

              <p v-else class="trace-aside__empty">点击瀑布行查看详情</p>
            </div>
          </aside>
        </div>

        <!-- AI 结果：不占首屏，有内容时出现在瀑布下方 -->
        <AiExplainPanel
          v-if="explainResult"
          :result="explainResult"
          title="AI 解释"
          :meta="explainMeta"
          @close="explainResult = null"
          @select-span="selectSpan"
        />

        <!-- Span 表：默认折叠 -->
        <details class="trace-span-fold">
          <summary class="trace-span-fold__summary">
            <el-icon class="me-2"><List /></el-icon>Span 列表（{{ spans.length }}）
          </summary>
          <SiDataTable
            :rows="timeline.rows"
            :columns="spanColumns"
            :row-key="spanRowKey"
            clickable
            :row-class="spanRowClass"
            empty-text=""
            @row-click="onSpanRowClick"
          >
            <template #cell-status="{ row }">
              <SiStatusBadge :tone="row.isError ? 'danger' : 'success'">
                {{ row.span.statusCode || (row.isError ? 'ERR' : 'OK') }}
              </SiStatusBadge>
            </template>
          </SiDataTable>
        </details>
      </template>
    </template>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, watch, nextTick } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  Share, CopyDocument, ArrowUp, ArrowDown, ArrowLeft, MagicStick,
  Download, Lightning, Refresh, InfoFilled, Operation, WarningFilled, List, Coin, Message
} from '@element-plus/icons-vue'
import { ApiService, type AiExplainResult } from '../services/ApiService'
import AiExplainPanel from '../components/AiExplainPanel.vue'
import SiAlert from '../components/SiAlert.vue'
import SiEmpty from '../components/SiEmpty.vue'
import SiLoading from '../components/SiLoading.vue'
import SiDataTable from '../components/SiDataTable.vue'
import SiStatusBadge from '../components/SiStatusBadge.vue'
import type { SiColumn } from '../components/siTable'
import {
  buildTraceTimeline,
  filterWaterfallRows,
  formatDuration,
  formatWaterfallOpLabel,
  normalizeSpanKind,
  rawSqlFromSpan,
  sqlPreviewFromSpan,
  sqlTypeFromSpan,
  type TraceSpanLike,
  type WaterfallRow
} from '../utils/traceTimeline'
import {
  deeplinkMissMessage,
  EMPTY_HINT_RELAX,
  loadFailedMessage,
  TRACE_NOT_FOUND
} from '../utils/timeRange'
import {
  mergeQuery,
  resolveHours,
  resolveWindow,
  windowQueryPatch
} from '../utils/insightQuery'
import { normalizeSqlFingerprint } from '../utils/sqlFingerprint'
import { loadPreviewPolicy, maskDestination, maskRedisKey, maskSql } from '../utils/previewRedaction'

const route = useRoute()
const router = useRouter()
const traceId = ref('')
const spans = ref<TraceSpanLike[]>([])
const loading = ref(true)
const selectedSpanId = ref<string | null>(null)
/** 侧栏 Tab：概要 / Tags / 排障提示 */
const asideTab = ref<'summary' | 'tags' | 'hints'>('summary')
const copyHint = ref('')
const explainHint = ref('')
const loadError = ref('')
const deeplinkHint = ref('')
const explainResult = ref<AiExplainResult | null>(null)
const explainMeta = ref('')
const explaining = ref(false)
const exportingPack = ref(false)
const aiStatus = ref({
  enabled: false,
  invokeReady: false,
  provider: '',
  model: '',
  baseUrl: '',
  statusLabel: '未启用',
  reason: ''
})
const waterfallEl = ref<HTMLElement | null>(null)
const criticalOnly = ref(false)
const opQuery = ref('')
const errorsOnly = ref(false)
let copyTimer: number | null = null

const aiExplainTitle = computed(() => {
  if (aiStatus.value.reason) return aiStatus.value.reason
  if (aiStatus.value.invokeReady) {
    return `调用 ${aiStatus.value.provider || 'AI'} / ${aiStatus.value.model || 'model'} 解释当前 Trace`
  }
  return 'AI 未就绪：请到「设置 → AI 解读」配置；也可「复制 Context」'
})

const timeline = computed(() => buildTraceTimeline(spans.value))

const visibleRows = computed(() => {
  let rows = filterWaterfallRows(timeline.value.rows, criticalOnly.value)
  const q = opQuery.value.trim().toLowerCase()
  if (q) {
    rows = rows.filter((row) => {
      const op = String(row.span.operationName || '').toLowerCase()
      const label = formatWaterfallOpLabel(row.span).toLowerCase()
      return op.includes(q) || label.includes(q)
    })
  }
  if (errorsOnly.value) {
    rows = rows.filter((row) => row.isError)
  }
  return rows
})

const spanFilterActive = computed(
  () => criticalOnly.value || !!opQuery.value.trim() || errorsOnly.value
)

const spanFilterBadge = computed(() => {
  const parts: string[] = []
  if (criticalOnly.value) parts.push('仅关键路径')
  if (opQuery.value.trim()) parts.push('操作名')
  if (errorsOnly.value) parts.push('只看错误')
  return `${parts.join(' · ')} · ${visibleRows.value.length}/${timeline.value.rows.length}`
})

const spanColumns: SiColumn<WaterfallRow>[] = [
  { key: 'service', label: '服务', value: (row) => row.span.serviceName },
  {
    key: 'operation',
    label: '操作',
    cellClass: 'trace-span-op',
    value: (row) => row.span.operationName,
    title: (row) => row.span.operationName
  },
  { key: 'kind', label: '类型', value: (row) => row.span.spanKind },
  { key: 'offset', label: '偏移', value: (row) => `+${formatDuration(row.offsetMs)}` },
  { key: 'duration', label: '耗时', value: (row) => formatDuration(row.durationMs) },
  { key: 'status', label: '状态' }
]

const spanRowKey = (row: WaterfallRow, index: number) => row.span.spanId || index

const spanRowClass = (row: WaterfallRow) => {
  const classes: string[] = []
  if (selectedSpanId.value === row.span.spanId) classes.push('si-trace-row--active')
  if (row.isError) classes.push('si-trace-row--danger')
  return classes.join(' ')
}

const onSpanRowClick = (row: WaterfallRow) => {
  selectSpan(row.span.spanId)
}

const errorSpanIds = computed(() =>
  visibleRows.value.filter((r) => r.isError && r.span.spanId).map((r) => r.span.spanId as string)
)

const selected = computed(() =>
  spans.value.find((s) => s.spanId === selectedSpanId.value) || null
)

const selectedRow = computed(() =>
  timeline.value.rows.find((r) => r.span.spanId === selectedSpanId.value) || null
)

/**
 * 根据选中 Span 生成可读的排障提示（错误 / 关键路径 / 慢 SQL / 消息等）。
 */
const troubleshootHints = computed(() => {
  const span = selected.value
  const row = selectedRow.value
  if (!span) return [] as Array<{ title: string; detail: string }>
  const hints: Array<{ title: string; detail: string }> = []
  const dur = Math.max(0, Number(span.durationMs) || 0)
  const total = Math.max(1, timeline.value.totalDurationMs || 1)
  const share = Math.round((dur / total) * 100)

  if (row?.isError || span.statusCode === 'ERROR' || span.success === false) {
    hints.push({
      title: '该 Span 标记为失败',
      detail: '先看错误信息与 Tags 里的异常字段；HTTP 可核对状态码，SQL / 消息可跳转同类入口对照。'
    })
  }
  if (row?.isOnCriticalPath) {
    hints.push({
      title: '落在关键路径上',
      detail: '缩短这一段通常会直接拉低整条 Trace 总耗时；可与两侧相邻 Span 对比。'
    })
  }
  if (share >= 40 && dur >= 50) {
    hints.push({
      title: `约占本 Trace ${share}%`,
      detail: `耗时 ${formatDuration(dur)}，是主要时间开销之一。`
    })
  }
  const slowSql = spanTagValue(span, 'db.slow')
  if (selectedSql.value && String(slowSql).toLowerCase() === 'true') {
    hints.push({
      title: '慢 SQL',
      detail: '已标记为慢查询。可用「同类 SQL」看同指纹历史；必要时到数据库页按指纹汇总。'
    })
  }
  if (selectedMessagingDestination.value) {
    const op = selectedMessagingOperation.value || '消息'
    const place = selectedMessagingSystem.value === 'kafka' ? 'Topic' : '目的地'
    hints.push({
      title: `消息 ${op}`,
      detail: `${place} ${selectedMessagingDestination.value}。可用「同类消息」回到消息页，只看这一处。`
    })
  }
  if (selectedMongoCollection.value) {
    const action = selectedMongoOperation.value || '调用'
    hints.push({
      title: `文档库 ${action}`,
      detail: `集合 ${selectedMongoCollection.value}。可用「同类文档库」回到数据库页，只看这一处。`
    })
  }
  const redisSlow = spanTagValue(span, 'redis.slow')
  if (
    String(span.component || '').toUpperCase() === 'REDIS' &&
    (String(redisSlow).toLowerCase() === 'true' || row?.isError)
  ) {
    hints.push({
      title: String(redisSlow).toLowerCase() === 'true' ? '慢 Redis 命令' : 'Redis 调用异常',
      detail: '可到缓存页按命令 / 实例查看分布；关注 WRONGTYPE 等错误。'
    })
  }
  return hints
})

const selectedSql = computed(() =>
  selected.value ? rawSqlFromSpan(selected.value) : ''
)

const selectedSqlFingerprint = computed(() => normalizeSqlFingerprint(selectedSql.value))

const spanTagValue = (span: TraceSpanLike | null | undefined, key: string): string => {
  const tags = span?.tags
  if (!tags || typeof tags !== 'object') return ''
  const v = (tags as Record<string, unknown>)[key]
  return v == null ? '' : String(v).trim()
}

const messagingSystemFromSpan = (span: TraceSpanLike | null | undefined): '' | 'kafka' | 'rabbitmq' => {
  const c = String(span?.component || '').trim().toUpperCase()
  if (c === 'KAFKA') return 'kafka'
  if (c === 'RABBITMQ') return 'rabbitmq'
  return ''
}

const isMessagingSpan = (span: TraceSpanLike | null | undefined): boolean =>
  messagingSystemFromSpan(span) !== ''

const messagingDestinationFromSpan = (span: TraceSpanLike | null | undefined): string => {
  if (!span || !isMessagingSpan(span)) return ''
  const tagged = spanTagValue(span, 'messaging.destination')
  if (tagged) return tagged
  return String(span.remoteService || '').trim()
}

const messagingOperationFromSpan = (span: TraceSpanLike | null | undefined): string => {
  if (!span || !isMessagingSpan(span)) return ''
  const tagged = spanTagValue(span, 'messaging.operation')
  if (tagged) return tagged.toLowerCase()
  const op = String(span.operationName || '').trim().toUpperCase()
  if (op.startsWith('RABBIT PRODUCE') || op.startsWith('KAFKA PRODUCE')) return 'publish'
  if (op.startsWith('RABBIT CONSUME') || op.startsWith('KAFKA CONSUME')) return 'process'
  return ''
}

const selectedMessagingSystem = computed(() => messagingSystemFromSpan(selected.value))

const selectedMessagingDestination = computed(() =>
  messagingDestinationFromSpan(selected.value)
)

const selectedMessagingOperation = computed(() =>
  messagingOperationFromSpan(selected.value)
)

const isMongoSpan = (span: TraceSpanLike | null | undefined): boolean => {
  const component = String(span?.component || '').trim().toUpperCase()
  if (component === 'MONGODB') return true
  return spanTagValue(span, 'db.system').toLowerCase() === 'mongodb'
}

const mongoCollectionFromSpan = (span: TraceSpanLike | null | undefined): string => {
  if (!span || !isMongoSpan(span)) return ''
  const tagged = spanTagValue(span, 'db.collection')
  if (tagged) return tagged
  const parsed = mongoNameParts(span)
  return parsed.collection
}

const mongoOperationFromSpan = (span: TraceSpanLike | null | undefined): string => {
  if (!span || !isMongoSpan(span)) return ''
  const tagged = spanTagValue(span, 'db.operation')
  if (tagged) return tagged
  return mongoNameParts(span).operation
}

/** 操作名形如「MONGODB insertOne orders」时，拆出动作和集合。 */
const mongoNameParts = (span: TraceSpanLike): { operation: string; collection: string } => {
  const op = String(span.operationName || '').trim()
  if (!op.toUpperCase().startsWith('MONGODB ')) {
    return { operation: '', collection: '' }
  }
  const rest = op.slice(8).trim()
  const space = rest.indexOf(' ')
  if (space < 0) return { operation: rest, collection: '' }
  return { operation: rest.slice(0, space), collection: rest.slice(space + 1).trim() }
}

const selectedMongoCollection = computed(() => mongoCollectionFromSpan(selected.value))

const selectedMongoOperation = computed(() => mongoOperationFromSpan(selected.value))

const tagEntries = computed(() => {
  const tags = selected.value?.tags
  if (!tags || typeof tags !== 'object') return [] as [string, string][]
  return Object.entries(tags)
    .filter(([k, v]) => {
      if (v == null || String(v).length === 0) return false
      // SQL / 消息字段已在上方单独展示，避免 Tags 重复堆叠
      if (k === 'db.sql' || k === 'sql') return false
      if (k === 'messaging.destination' || k === 'messaging.operation') return false
      if (selectedMongoCollection.value && (k === 'db.collection' || k === 'db.operation')) return false
      return true
    })
    .map(([k, v]) => {
      const text = String(v)
      if (k === 'redis.key') return [k, maskRedisKey(text)] as [string, string]
      return [k, text] as [string, string]
    })
    .sort((a, b) => a[0].localeCompare(b[0]))
})

const remoteLabel = (span: TraceSpanLike) => {
  const svc = span.remoteService || ''
  const ep = span.remoteEndpoint || ''
  if (!svc && !ep) return '-'
  if (svc && ep) return `${svc} · ${ep}`
  return svc || ep
}

const scrollSelectedIntoView = async () => {
  await nextTick()
  const id = selectedSpanId.value
  if (!id || !waterfallEl.value) return
  const el = waterfallEl.value.querySelector(`[data-span-id="${CSS.escape(id)}"]`) as HTMLElement | null
  el?.scrollIntoView({ block: 'nearest', behavior: 'smooth' })
}

const selectSpan = (id?: string | null) => {
  selectedSpanId.value = id || null
  scrollSelectedIntoView()
}

const onRowClick = (id?: string | null) => {
  selectSpan(id)
  waterfallEl.value?.focus({ preventScroll: true })
}

const ensureSelectionVisible = () => {
  const rows = visibleRows.value
  if (!rows.length) return
  const cur = selectedSpanId.value
  if (cur && rows.some((r) => r.span.spanId === cur)) return
  const prefer =
    rows.find((r) => r.isError)?.span.spanId ||
    rows.find((r) => r.isOnCriticalPath)?.span.spanId ||
    rows[0]?.span.spanId
  selectSpan(prefer)
}

const toggleCriticalOnly = () => {
  criticalOnly.value = !criticalOnly.value
  ensureSelectionVisible()
}

const onSpanFilterChange = () => {
  ensureSelectionVisible()
}

const toggleErrorsOnly = () => {
  errorsOnly.value = !errorsOnly.value
  ensureSelectionVisible()
}

const clearSpanFilters = () => {
  opQuery.value = ''
  errorsOnly.value = false
  ensureSelectionVisible()
}

const jumpVisible = (dir: 1 | -1) => {
  const rows = visibleRows.value.filter((r) => r.span.spanId)
  if (!rows.length) return
  const cur = selectedSpanId.value
  let idx = rows.findIndex((r) => r.span.spanId === cur)
  if (idx < 0) {
    idx = dir > 0 ? -1 : 0
  }
  const next = rows[(idx + dir + rows.length) % rows.length]
  selectSpan(next.span.spanId)
}

const onWaterfallKeydown = (e: KeyboardEvent) => {
  if (e.key === 'ArrowUp') {
    e.preventDefault()
    jumpVisible(-1)
    return
  }
  if (e.key === 'ArrowDown') {
    e.preventDefault()
    jumpVisible(1)
    return
  }
  if (e.key === 'Home') {
    e.preventDefault()
    const first = visibleRows.value.find((r) => r.span.spanId)
    if (first) selectSpan(first.span.spanId)
    return
  }
  if (e.key === 'End') {
    e.preventDefault()
    const list = visibleRows.value.filter((r) => r.span.spanId)
    const last = list[list.length - 1]
    if (last) selectSpan(last.span.spanId)
  }
}

const jumpError = (dir: 1 | -1) => {
  const ids = errorSpanIds.value
  if (!ids.length) return
  const cur = selectedSpanId.value
  let idx = ids.indexOf(cur || '')
  if (idx < 0) {
    idx = dir > 0 ? -1 : 0
  }
  const next = ids[(idx + dir + ids.length) % ids.length]
  selectSpan(next)
  waterfallEl.value?.focus({ preventScroll: true })
}

const copyTraceId = async () => {
  if (!traceId.value) return
  try {
    await navigator.clipboard.writeText(traceId.value)
    copyHint.value = `已复制 Trace ID：${traceId.value}`
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => {
      copyHint.value = ''
    }, 2500)
  } catch {
    copyHint.value = '复制失败，请手动选择 Trace ID'
  }
}

const copyTraceContext = async () => {
  if (!traceId.value) return
  try {
    const ctx = await ApiService.getTraceContext(traceId.value)
    if (!ctx) {
      copyHint.value = '未找到 Context（Trace 可能不存在）'
      return
    }
    await navigator.clipboard.writeText(JSON.stringify(ctx, null, 2))
    copyHint.value = '已复制 Trace Context（可粘贴到 LLM；AI 建议请以 Span 为准）'
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => {
      copyHint.value = ''
    }, 3000)
  } catch {
    copyHint.value = '复制 Context 失败'
  }
}

const downloadTroubleshootPack = async () => {
  if (!traceId.value || exportingPack.value) return
  exportingPack.value = true
  copyHint.value = ''
  try {
    const hours = resolveHours(route.query, 24)
    const pack = await ApiService.getTroubleshootPack(traceId.value, hours)
    if (!pack) {
      copyHint.value = '未找到排障包（Trace 可能不存在）'
      return
    }
    const blob = new Blob([JSON.stringify(pack, null, 2)], { type: 'application/json' })
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')
    const short = String(traceId.value).slice(0, 8)
    link.href = url
    link.download = `insight-troubleshoot-${short}-${stamp}.json`
    link.click()
    URL.revokeObjectURL(url)
    copyHint.value = '已下载脱敏排障包（含 Trace Context、Server 版本与时段摘要）'
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => {
      copyHint.value = ''
    }, 3000)
  } catch {
    copyHint.value = '导出排障包失败'
  } finally {
    exportingPack.value = false
  }
}

const runExplain = async () => {
  if (!traceId.value || explaining.value) return
  explaining.value = true
  explainHint.value = ''
  try {
    const res = await ApiService.explainTrace(traceId.value)
    if (!res) {
      explainHint.value = '解释请求失败（网络或鉴权）'
      return
    }
    explainResult.value = res
    explainMeta.value = [res.provider, res.model].filter(Boolean).join(' · ')
    if (res.degraded) {
      explainHint.value = res.message || '已降级：请检查 AI 配置或复制 Context'
    }
  } finally {
    explaining.value = false
  }
}

const waterfallOpTitle = (row: WaterfallRow) => {
  const kind = normalizeSpanKind(row.span.spanKind)
  const remote = String(row.span.remoteService || '').trim()
  const sql = rawSqlFromSpan(row.span)
  const bits = [
    row.span.operationName || '-',
    kind || null,
    remote ? `remote=${remote}` : null,
    sql || null
  ].filter(Boolean)
  return bits.join(' · ')
}

const barTitle = (row: WaterfallRow) => {
  const flags = [
    row.isOnCriticalPath ? '关键路径' : '',
    row.isError ? '异常' : ''
  ].filter(Boolean).join(' · ')
  const kind = normalizeSpanKind(row.span.spanKind)
  const label = formatWaterfallOpLabel(row.span)
  const sql = sqlPreviewFromSpan(row.span, 120)
  return `${row.span.serviceName}${kind ? ` [${kind}]` : ''} · ${label}\n偏移 +${formatDuration(row.offsetMs)} · 耗时 ${formatDuration(row.durationMs)}${flags ? `\n${flags}` : ''}${sql ? `\n${sql}` : ''}`
}

const load = async () => {
  const id = String(route.params.traceId || '')
  traceId.value = id
  selectedSpanId.value = null
  criticalOnly.value = false
  opQuery.value = ''
  errorsOnly.value = false
  loadError.value = ''
  deeplinkHint.value = ''
  if (!id) {
    spans.value = []
    loading.value = false
    return
  }
  loading.value = true
  try {
    spans.value = await ApiService.getTraceDetail(id)
    const spanFromQuery = String(route.query.span || '')
    const byQuery = spanFromQuery
      ? spans.value.find((s) => s.spanId === spanFromQuery)
      : null
    if (spanFromQuery && spans.value.length > 0 && !byQuery) {
      deeplinkHint.value = deeplinkMissMessage('span', spanFromQuery)
    }
    const firstError = spans.value.find((s) =>
      s.success === false || (s.statusCode && !['OK', '0', '200'].includes(String(s.statusCode).toUpperCase()))
    )
    const root = spans.value.find((s) => !s.parentSpanId) || spans.value[0]
    selectedSpanId.value = (byQuery || firstError || root)?.spanId || null
    await scrollSelectedIntoView()
  } catch (e) {
    console.error('加载链路详情失败:', e)
    spans.value = []
    loadError.value = loadFailedMessage('链路详情')
  } finally {
    loading.value = false
  }
}

const goSimilarSql = () => {
  const fp = selectedSqlFingerprint.value
  if (!fp) return
  const window = resolveWindow(route.query, 24)
  const service = String(selected.value?.serviceName || '').trim()
  router.push({
    path: '/jdbc',
    query: mergeQuery({}, {
      ...windowQueryPatch(window),
      fingerprint: fp,
      service: service || null
    })
  })
}

const goSimilarMongo = () => {
  const collection = selectedMongoCollection.value
  if (!collection) return
  const window = resolveWindow(route.query, 24)
  const service = String(selected.value?.serviceName || '').trim()
  router.push({
    path: '/jdbc',
    query: mergeQuery({}, {
      ...windowQueryPatch(window),
      collection,
      dbOp: selectedMongoOperation.value || null,
      service: service || null
    })
  })
}

const goSimilarMessaging = () => {
  const destination = selectedMessagingDestination.value
  if (!destination) return
  const window = resolveWindow(route.query, 24)
  const service = String(selected.value?.serviceName || '').trim()
  const operation = selectedMessagingOperation.value
  router.push({
    path: '/messaging',
    query: mergeQuery({}, {
      ...windowQueryPatch(window),
      destination,
      operation: operation || null,
      system: selectedMessagingSystem.value || null,
      service: service || null
    })
  })
}

const goBack = () => {
  if (route.query.ret === 'jdbc') {
    const window = resolveWindow(route.query, 24)
    const fingerprint =
      typeof route.query.fingerprint === 'string' ? route.query.fingerprint.trim() : ''
    const collection =
      typeof route.query.collection === 'string' ? route.query.collection.trim() : ''
    const dbOp = typeof route.query.dbOp === 'string' ? route.query.dbOp.trim() : ''
    router.push({
      path: '/jdbc',
      query: mergeQuery(route.query, {
        ...windowQueryPatch(window),
        ret: null,
        span: null,
        fingerprint: fingerprint || null,
        collection: collection || null,
        dbOp: dbOp || null
      })
    })
    return
  }
  if (route.query.ret === 'messaging') {
    const window = resolveWindow(route.query, 24)
    const destination =
      typeof route.query.destination === 'string' ? route.query.destination.trim() : ''
    const operation =
      typeof route.query.operation === 'string' ? route.query.operation.trim() : ''
    const system =
      typeof route.query.system === 'string' ? route.query.system.trim().toLowerCase() : ''
    router.push({
      path: '/messaging',
      query: mergeQuery(route.query, {
        ...windowQueryPatch(window),
        ret: null,
        span: null,
        destination: destination || null,
        operation: operation || null,
        system: system === 'kafka' || system === 'rabbitmq' ? system : null
      })
    })
    return
  }
  router.push({
    path: '/traces',
    query: mergeQuery(route.query, {
      ret: null,
      span: null,
      fingerprint: null,
      collection: null,
      dbOp: null,
      destination: null,
      operation: null,
      system: null
    })
  })
}

watch(opQuery, () => {
  ensureSelectionVisible()
})

watch(() => route.params.traceId, () => {
  explainResult.value = null
  explainHint.value = ''
  load()
})
onMounted(async () => {
  await loadPreviewPolicy()
  aiStatus.value = await ApiService.getAiStatus()
  await load()
})
</script>

<style scoped>
.si-trace-detail-alert {
  margin-bottom: 0.75rem;
}

.si-trace-detail__desc {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 90vw;
}

.si-trace-detail__id {
  display: inline;
  margin: 0;
  padding: 0;
  border: 0;
  background: transparent;
  cursor: pointer;
  font: inherit;
  vertical-align: baseline;
}

.si-trace-detail__id:hover code,
.si-trace-detail__id:focus-visible code {
  text-decoration: underline;
}

.si-trace-detail__copy-btn {
  margin-left: 0.5rem;
  vertical-align: baseline;
}

.si-trace-empty-hint {
  margin: 0.35rem 0 0;
  font-size: 0.8rem;
  color: var(--si-muted);
}

.si-trace-error-msg {
  margin-top: 0.25rem;
}

:deep(.si-trace-row--active) {
  background: var(--si-hover-brand) !important;
}

:deep(.si-trace-row--danger) {
  background: rgba(220, 53, 69, 0.08) !important;
}

.trace-ai-markdown {
  white-space: pre-wrap;
  word-break: break-word;
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 0.875rem;
  line-height: 1.55;
  margin: 0;
  padding: 0.75rem 1rem;
  border-radius: 8px;
  background: rgba(0, 0, 0, 0.04);
  border: 1px solid var(--card-border);
  max-height: 22rem;
  overflow: auto;
}

.text-cyan {
  color: var(--si-brand);
}

/* —— 摘要细条 —— */
.trace-strip {
  display: flex;
  flex-wrap: wrap;
  gap: 0.35rem 1.25rem;
  align-items: baseline;
  padding: 0.55rem 0.9rem;
  margin-bottom: 0.85rem;
  border-radius: 8px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
}

.trace-strip__item {
  display: inline-flex;
  align-items: baseline;
  gap: 0.4rem;
}

.trace-strip__label {
  font-size: 0.68rem;
  font-weight: 700;
  text-transform: uppercase;
  letter-spacing: 0.05em;
  color: var(--si-muted);
}

.trace-strip__value {
  font-family: var(--font-numeric);
  font-size: 1.05rem;
  font-weight: 700;
  color: var(--si-ink);
  font-variant-numeric: tabular-nums;
  line-height: 1.2;
}

.trace-strip__value.is-danger {
  color: var(--danger-color);
}

/* —— 主舞台：瀑布 + 右栏 —— */
.trace-stage {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(240px, 30%);
  gap: 0.85rem;
  align-items: start;
  margin-bottom: 0.85rem;
}

@media (max-width: 991px) {
  .trace-stage {
    grid-template-columns: 1fr;
  }
}

.trace-stage__main {
  min-width: 0;
  padding: 0.85rem 0.95rem 1rem;
  border-radius: 10px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
}

.trace-stage__head {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 0.35rem 0.75rem;
  margin-bottom: 0.65rem;
}

.trace-stage__title {
  margin: 0;
  font-size: 0.95rem;
  font-weight: 700;
  color: var(--si-ink);
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 0.35rem 0.55rem;
}

.trace-stage__badge {
  font-size: 0.68rem;
  font-weight: 700;
  letter-spacing: 0.02em;
  padding: 0.12rem 0.4rem;
  border-radius: 999px;
  color: var(--si-critical-color, #c2410c);
  background: color-mix(in srgb, var(--si-critical-color, #c2410c) 14%, transparent);
  border: 1px solid color-mix(in srgb, var(--si-critical-color, #c2410c) 35%, transparent);
}

.trace-waterfall-hint {
  font-size: 0.72rem;
  color: var(--si-muted);
}

.trace-span-filter {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.45rem 0.55rem;
  margin: 0 0 0.65rem;
}

.trace-span-filter__op {
  width: min(16rem, 100%);
}

.trace-waterfall-empty {
  margin: 0 0 0.35rem;
  padding: 0.7rem 0.75rem;
  border-radius: 6px;
  border: 1px dashed var(--si-table-border);
  color: var(--si-muted);
  font-size: 0.84rem;
}

.trace-stage__aside {
  min-width: 0;
}

@media (min-width: 992px) {
  .trace-aside {
    position: sticky;
    top: calc(var(--si-nav-offset, 4.5rem) + 0.75rem);
    max-height: calc(100vh - var(--si-nav-offset, 4.5rem) - 1.5rem);
    overflow: auto;
  }
}

.trace-aside {
  padding: 0.85rem 0.95rem 1rem;
  border-radius: 10px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
}

.trace-aside__title {
  margin: 0 0 0.75rem;
  font-size: 0.9rem;
  font-weight: 700;
  color: var(--si-ink);
}

.trace-aside__empty {
  margin: 0;
  padding: 1.25rem 0.25rem;
  text-align: center;
  font-size: 0.88rem;
  color: var(--si-muted);
}

.trace-aside__tags {
  margin-top: 0.85rem;
}

/* —— 瀑布 —— */
.trace-waterfall {
  display: flex;
  flex-direction: column;
  gap: 0.2rem;
  border: 1px solid var(--card-border);
  border-radius: 8px;
  background: var(--si-paper);
  padding: 0.55rem 0.65rem 0.7rem;
  overflow-x: auto;
  outline: none;
}

.trace-waterfall:focus-visible {
  box-shadow: 0 0 0 2px color-mix(in srgb, var(--si-brand) 45%, transparent);
}

.trace-waterfall__axis,
.trace-waterfall__row {
  display: grid;
  grid-template-columns: minmax(160px, 26%) 1fr 4.25rem;
  gap: 0.5rem;
  align-items: center;
  min-width: 560px;
}

.trace-waterfall__axis {
  padding-bottom: 0.25rem;
  margin-bottom: 0.1rem;
  border-bottom: 1px dashed var(--card-border);
}

.trace-waterfall__axis-track {
  position: relative;
  height: 1rem;
}

.trace-waterfall__tick {
  position: absolute;
  transform: translateX(-50%);
  font-size: 0.65rem;
  color: var(--si-muted);
  font-weight: 600;
  white-space: nowrap;
}

.trace-waterfall__tick:first-child {
  transform: translateX(0);
}

.trace-waterfall__tick:last-child {
  transform: translateX(-100%);
}

.trace-waterfall__row {
  padding: 0.18rem 0;
  border-radius: 5px;
  cursor: pointer;
  transition: background 0.15s ease;
}

.trace-waterfall__row:hover,
.trace-waterfall__row.is-active {
  background: var(--si-hover-brand);
}

.trace-waterfall__row.is-critical {
  box-shadow: inset 3px 0 0 var(--si-critical-color);
}

.trace-waterfall__row.is-error {
  animation: si-wf-error-pulse 1.6s ease-in-out infinite;
}

.trace-waterfall__row.is-error:hover,
.trace-waterfall__row.is-error.is-active {
  background: var(--si-error-row-bg);
}

@keyframes si-wf-error-pulse {
  0%,
  100% {
    box-shadow: inset 3px 0 0 var(--danger-color);
  }
  50% {
    box-shadow:
      inset 3px 0 0 var(--danger-color),
      0 0 0 4px color-mix(in srgb, var(--danger-color) 22%, transparent);
  }
}

.trace-waterfall__row.is-critical.is-error {
  animation: si-wf-error-critical-pulse 1.6s ease-in-out infinite;
}

@keyframes si-wf-error-critical-pulse {
  0%,
  100% {
    box-shadow: inset 3px 0 0 var(--si-critical-color);
  }
  50% {
    box-shadow:
      inset 3px 0 0 var(--danger-color),
      0 0 0 4px color-mix(in srgb, var(--danger-color) 22%, transparent);
  }
}

@media (prefers-reduced-motion: reduce) {
  .trace-waterfall__row.is-error,
  .trace-waterfall__row.is-critical.is-error {
    animation: none;
  }
}

.trace-waterfall__meta {
  display: flex;
  flex-direction: column;
  gap: 0.02rem;
  min-width: 0;
  border-radius: 4px;
  background: color-mix(in srgb, var(--row-svc-color, transparent) 9%, transparent);
  padding-top: 0.08rem;
  padding-bottom: 0.08rem;
  padding-right: 0.25rem;
}

.trace-waterfall__svc-row {
  display: flex;
  align-items: center;
  gap: 0.35rem;
  min-width: 0;
}

.trace-waterfall__svc {
  font-size: 0.68rem;
  font-weight: 700;
  letter-spacing: 0.02em;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.trace-waterfall__kind {
  flex: 0 0 auto;
  font-size: 0.58rem;
  font-weight: 700;
  letter-spacing: 0.04em;
  line-height: 1;
  padding: 0.14rem 0.28rem;
  border-radius: 3px;
  border: 1px solid transparent;
  color: var(--si-muted);
  background: var(--si-kind-bg);
}

.trace-waterfall__kind.is-server {
  color: var(--si-kind-server-color);
  border-color: var(--si-kind-server-border);
  background: var(--si-kind-server-bg);
}

.trace-waterfall__kind.is-client {
  color: var(--si-kind-client-color);
  border-color: var(--si-kind-client-border);
  background: var(--si-kind-client-bg);
}

.trace-waterfall__op {
  font-size: 0.78rem;
  color: var(--si-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.trace-waterfall__sql {
  display: block;
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 0.68rem;
  color: var(--si-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  line-height: 1.25;
}

.trace-waterfall__sql-type {
  display: inline-block;
  margin-right: 0.3rem;
  padding: 0.02rem 0.28rem;
  border-radius: 0.2rem;
  background: var(--si-brand-soft, color-mix(in srgb, var(--si-brand) 16%, transparent));
  color: var(--si-brand);
  font-size: 0.62rem;
  font-weight: 700;
  font-family: inherit;
}

.trace-waterfall__track {
  position: relative;
  height: 1.35rem;
  background: var(--si-waterfall-track-bg);
  border: 1px solid var(--si-waterfall-track-border);
  border-radius: 5px;
  overflow: hidden;
}

.trace-waterfall__bar {
  position: absolute;
  top: 2px;
  bottom: 2px;
  border-radius: 3px;
  min-width: 4px;
  display: flex;
  align-items: center;
  padding: 0 0.3rem;
  box-shadow: var(--si-waterfall-bar-shadow);
}

.trace-waterfall__bar-label {
  font-size: 0.62rem;
  font-weight: 700;
  color: #fff;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.trace-waterfall__dur {
  text-align: right;
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-size: 0.75rem;
  font-weight: 700;
  color: var(--si-ink-soft);
  font-variant-numeric: tabular-nums;
}

/* —— 选中 Span —— */
.trace-aside__tabs {
  margin-top: 0.15rem;
}

.trace-aside__tabs :deep(.el-tabs__header) {
  margin: 0 0 0.65rem;
}

.trace-aside__tabs :deep(.el-tabs__nav-wrap::after) {
  height: 1px;
  background: var(--si-table-cell-border);
}

.trace-aside__tabs :deep(.el-tabs__item) {
  font-size: 0.82rem;
  padding: 0 0.7rem;
  height: 2rem;
  line-height: 2rem;
}

.trace-aside__tab-count {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 1.1rem;
  margin-left: 0.28rem;
  padding: 0 0.28rem;
  border-radius: 999px;
  background: var(--si-surface-3, #F1F5F9);
  color: var(--si-muted);
  font-size: 0.68rem;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
}

.trace-hints {
  list-style: none;
  margin: 0.65rem 0 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 0.45rem;
}

.trace-hints__item {
  padding: 0.55rem 0.65rem;
  border-radius: 8px;
  background: var(--si-surface-2, #F8FAFC);
  border: 1px solid var(--si-table-cell-border);
}

.trace-hints__item strong {
  display: block;
  font-size: 0.82rem;
  color: var(--si-ink);
}

.trace-hints__item p {
  margin: 0.25rem 0 0;
  font-size: 0.78rem;
  line-height: 1.45;
  color: var(--si-muted);
}

.trace-selected {
  margin: 0;
  display: grid;
  grid-template-columns: 1fr;
  gap: 0.45rem 0;
}

.trace-selected > div {
  display: grid;
  grid-template-columns: 3.75rem 1fr;
  gap: 0.4rem;
  align-items: start;
}

.trace-selected dt {
  margin: 0;
  font-size: 0.68rem;
  font-weight: 700;
  text-transform: uppercase;
  letter-spacing: 0.04em;
  color: var(--si-muted);
}

.trace-selected dd {
  margin: 0;
  color: var(--si-ink);
  font-size: 0.84rem;
  word-break: break-all;
}

.trace-aside__actions {
  display: flex;
  flex-wrap: wrap;
  gap: 0.4rem;
  margin: 0.65rem 0 0.85rem;
}

.trace-selected__sql {
  font-family: var(--font-mono, ui-monospace, monospace);
  font-size: 0.78rem;
  line-height: 1.4;
  white-space: pre-wrap;
}

.trace-error-box {
  margin-top: 0.75rem;
  padding: 0.65rem 0.8rem;
  border-radius: 8px;
  background: var(--si-error-box-bg);
  border: 1px solid var(--si-error-box-border);
  color: var(--si-error-box-color);
  font-size: 0.84rem;
  word-break: break-word;
}

.trace-error-box__title {
  font-weight: 700;
  margin-bottom: 0.3rem;
  font-size: 0.75rem;
  text-transform: uppercase;
  letter-spacing: 0.04em;
}

.trace-tags-title {
  font-size: 0.68rem;
  font-weight: 700;
  text-transform: uppercase;
  letter-spacing: 0.04em;
  color: var(--si-muted);
  margin-bottom: 0.4rem;
}

.trace-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 0.35rem;
}

.trace-tag {
  display: inline-flex;
  gap: 0.3rem;
  align-items: baseline;
  max-width: 100%;
  padding: 0.15rem 0.45rem;
  border-radius: 5px;
  background: var(--si-tag-bg);
  border: 1px solid var(--si-tag-border);
  font-size: 0.74rem;
  color: var(--si-ink);
  word-break: break-all;
}

.trace-tag em {
  font-style: normal;
  font-weight: 700;
  color: var(--si-brand);
}

.trace-tag em::after {
  content: ':';
}

/* —— AI 面板（瀑布下方） —— */
.trace-ai-panel {
  margin-bottom: 0.85rem;
  padding: 0.85rem 0.95rem;
  border-radius: 10px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
}

.trace-ai-panel__head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 0.5rem;
  margin-bottom: 0.55rem;
}

.trace-ai-panel__title {
  margin: 0;
  font-size: 0.9rem;
  font-weight: 700;
}

/* —— Span 表折叠 —— */
.trace-span-fold {
  border-radius: 10px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
  padding: 0 0.95rem 0.85rem;
}

.trace-span-fold__summary {
  cursor: pointer;
  list-style: none;
  padding: 0.75rem 0;
  font-size: 0.9rem;
  font-weight: 700;
  color: var(--si-ink);
  user-select: none;
}

.trace-span-fold__summary::-webkit-details-marker {
  display: none;
}

:deep(.trace-span-op) {
  max-width: 280px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.trace-span-fold__summary::before {
  content: '';
  display: inline-block;
  width: 0;
  height: 0;
  border-left: 0.4rem solid var(--si-muted);
  border-top: 0.3rem solid transparent;
  border-bottom: 0.3rem solid transparent;
  margin-right: 0.45rem;
  transition: transform 0.15s ease;
  vertical-align: middle;
}

.trace-span-fold[open] > .trace-span-fold__summary::before {
  transform: rotate(90deg);
}
</style>
