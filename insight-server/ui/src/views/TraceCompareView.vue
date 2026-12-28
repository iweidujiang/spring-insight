<template>
  <div class="si-compare fade-in">
    <header class="si-compare__top">
      <div>
        <el-button link type="primary" size="small" class="si-compare__back" @click="goBack">
          <el-icon class="me-1"><ArrowLeft /></el-icon>返回列表
        </el-button>
        <h2 class="si-compare__title">
          <el-icon class="me-2"><Grid /></el-icon>Trace 对比
        </h2>
      </div>
    </header>

    <SiAlert v-if="hint" tone="warning" role="alert" class="si-compare__alert">{{ hint }}</SiAlert>
    <SiAlert v-if="loadError" tone="danger" class="si-compare__alert">{{ loadError }}</SiAlert>
    <SiAlert v-if="explainHint" :tone="explainResult?.degraded ? 'warning' : 'success'" class="si-compare__alert">
      {{ explainHint }}
    </SiAlert>

    <SiLoading v-if="loading" text="正在加载对比数据…" />

    <template v-else-if="leftSpans && rightSpans">
      <div class="si-compare__list-bar">
        <span class="si-compare__list-bar-label">并排瀑布</span>
        <div class="si-compare__actions">
          <el-button
            type="info"
            plain
            size="small"
            :loading="explaining"
            :disabled="loading || explaining || !canExplain"
            :title="aiExplainTitle"
            @click="runCompareExplain"
          >
            <el-icon v-if="!explaining" class="me-1"><Lightning /></el-icon>
            {{ explaining ? '解读中…' : 'AI 解读' }}
          </el-button>
          <el-button size="small" :disabled="!canSwap" @click="swapSides">
            <el-icon class="me-1"><Sort /></el-icon> 交换两侧
          </el-button>
          <el-button type="primary" size="small" :loading="loading" @click="load">
            <el-icon v-if="!loading" class="me-1"><Refresh /></el-icon>
            刷新
          </el-button>
        </div>
      </div>

      <AiExplainPanel
        v-if="explainResult"
        :result="explainResult"
        title="AI 对比解读"
        :meta="explainMeta"
        @close="explainResult = null"
      />

      <div class="si-compare__panels">
        <section class="si-compare__panel" aria-label="Trace A">
          <header class="si-compare__panel-head">
            <div>
              <span class="si-compare__side">A</span>
              <code class="si-compare__id" :title="traceA">{{ shortId(traceA) }}</code>
            </div>
            <el-button link type="primary" size="small" @click="openDetail(traceA)">详情</el-button>
          </header>
          <p class="si-compare__meta">
            {{ leftTimeline.serviceCount }} 服务 · {{ leftTimeline.rows.length }} Span ·
            总耗时 {{ formatDuration(leftTimeline.totalDurationMs) }}
            <span v-if="leftTimeline.errorCount" class="si-compare__text--danger"> · {{ leftTimeline.errorCount }} 错</span>
          </p>
          <CompactWaterfall :timeline="leftTimeline" />
        </section>
        <section class="si-compare__panel" aria-label="Trace B">
          <header class="si-compare__panel-head">
            <div>
              <span class="si-compare__side si-compare__side--b">B</span>
              <code class="si-compare__id" :title="traceB">{{ shortId(traceB) }}</code>
            </div>
            <el-button link type="primary" size="small" @click="openDetail(traceB)">详情</el-button>
          </header>
          <p class="si-compare__meta">
            {{ rightTimeline.serviceCount }} 服务 · {{ rightTimeline.rows.length }} Span ·
            总耗时 {{ formatDuration(rightTimeline.totalDurationMs) }}
            <span v-if="rightTimeline.errorCount" class="si-compare__text--danger"> · {{ rightTimeline.errorCount }} 错</span>
          </p>
          <CompactWaterfall :timeline="rightTimeline" />
        </section>
      </div>

      <div class="si-compare__diff-tools">
        <label class="si-compare__min-delta" title="隐藏耗时差小于该值的操作">
          <span>忽略小于</span>
          <el-input-number
            v-model="minDeltaMs"
            size="small"
            :min="0"
            :max="60000"
            :step="10"
            controls-position="right"
          />
          <span>ms</span>
        </label>
        <span v-if="hiddenDiffCount" class="si-compare__diff-hint">已隐藏 {{ hiddenDiffCount }} 条</span>
        <el-button size="small" :disabled="!leftSpans || !rightSpans" @click="downloadSummary">
          <el-icon class="me-1"><Download /></el-icon>导出摘要
        </el-button>
      </div>

      <section class="si-compare__topdiff" aria-label="差得最多">
        <div class="si-compare__topdiff-head">
          <h3 class="si-compare__topdiff-title">差得最多</h3>
          <span class="si-compare__diff-hint">耗时差最大的几段，不必先在整表里找</span>
        </div>
        <p v-if="topDiffs.length === 0" class="si-compare__topdiff-empty">{{ topDiffEmpty }}</p>
        <ol v-else class="si-compare__topdiff-list">
          <li
            v-for="(row, index) in topDiffs"
            :key="topDiffKey(row)"
            class="si-compare__topdiff-item"
            :class="alignRowClass(row)"
          >
            <span class="si-compare__topdiff-rank">{{ index + 1 }}</span>
            <div class="si-compare__topdiff-label" :title="`${row.serviceName} ${row.operationName}`">
              <span class="si-compare__topdiff-svc">{{ row.serviceName }}</span>
              <span class="si-compare__topdiff-op">{{ row.operationName }}</span>
            </div>
            <span class="si-compare__topdiff-ms">
              A {{ row.onlyRight ? '—' : formatDuration(row.leftMaxMs) }}
              ·
              B {{ row.onlyLeft ? '—' : formatDuration(row.rightMaxMs) }}
            </span>
            <span class="si-compare__topdiff-delta">{{ formatDelta(row.deltaMs, row) }}</span>
          </li>
        </ol>
      </section>

      <el-card
        v-if="diffRows.length"
        class="si-compare__diff si-compare__align"
        shadow="never"
        aria-label="按操作对齐"
      >
        <template #header>
          <div class="si-compare__diff-head">
            <span class="si-compare__diff-title">按操作对齐</span>
            <span class="si-compare__diff-hint">同一行是同一服务的同名操作。两条从左缘对齐，越长越慢；底色越暖表示 B 比 A 越慢</span>
          </div>
        </template>
        <ul class="si-align">
          <li
            v-for="(row, index) in diffRows"
            :key="diffRowKey(row, index)"
            class="si-align__row"
            :class="[alignRowClass(row), isTopDiff(row) ? 'is-top' : '']"
            :style="alignHeatStyle(row)"
          >
            <div class="si-align__label" :title="`${row.serviceName} ${row.operationName}`">
              <span class="si-align__svc">{{ row.serviceName }}</span>
              <span class="si-align__op">
                {{ row.operationName }}
                <el-tag v-if="isTopDiff(row)" type="warning" effect="plain" size="small" round class="ms-1">差得最多</el-tag>
              </span>
            </div>
            <div class="si-align__tracks">
              <div class="si-align__track">
                <span class="si-align__side">A</span>
                <div class="si-align__rail">
                  <div
                    v-if="!row.onlyRight"
                    class="si-align__bar si-align__bar--a"
                    :style="{ width: alignBarWidth(row.leftMaxMs) }"
                  />
                  <span v-else class="si-align__missing">仅 B 有</span>
                </div>
                <span class="si-align__ms">{{ row.onlyRight ? '—' : formatDuration(row.leftMaxMs) }}</span>
              </div>
              <div class="si-align__track">
                <span class="si-align__side si-align__side--b">B</span>
                <div class="si-align__rail">
                  <div
                    v-if="!row.onlyLeft"
                    class="si-align__bar si-align__bar--b"
                    :style="{ width: alignBarWidth(row.rightMaxMs) }"
                  />
                  <span v-else class="si-align__missing">仅 A 有</span>
                </div>
                <span class="si-align__ms">{{ row.onlyLeft ? '—' : formatDuration(row.rightMaxMs) }}</span>
              </div>
            </div>
            <span class="si-align__delta">{{ formatDelta(row.deltaMs, row) }}</span>
          </li>
        </ul>
      </el-card>

      <el-card class="si-compare__diff" shadow="never" aria-label="操作耗时差分">
        <template #header>
          <div class="si-compare__diff-head">
            <el-button
              link
              type="primary"
              size="small"
              class="si-compare__diff-toggle"
              :aria-expanded="diffExpanded"
              @click="diffExpanded = !diffExpanded"
            >
              <el-icon class="me-1"><ArrowDown v-if="diffExpanded" /><ArrowRight v-else /></el-icon>
              <span class="si-compare__diff-title">操作耗时差分（max，B − A）</span>
              <el-tag type="info" effect="plain" size="small" round class="ms-1">{{ diffRows.length }}</el-tag>
            </el-button>
            <span v-if="diffExpanded" class="si-compare__diff-hint">按 |Δ| 排序 · 绿=变快 · 橙=变慢</span>
          </div>
        </template>
        <div v-show="diffExpanded">
          <div v-if="diffRows.length === 0" class="si-compare__diff-empty">{{ diffEmptyText }}</div>
          <SiDataTable
            v-else
            class="si-compare__diff-table"
            :rows="diffRows"
            :columns="diffColumns"
            :row-key="diffRowKey"
            :row-class="diffRowClass"
          >
            <template #cell-operation="{ row }">
              {{ row.operationName }}
              <el-tag v-if="row.onlyLeft" type="info" effect="plain" size="small" round class="ms-1">仅 A</el-tag>
              <el-tag v-if="row.onlyRight" type="info" effect="plain" size="small" round class="ms-1">仅 B</el-tag>
            </template>
          </SiDataTable>
        </div>
      </el-card>
    </template>

    <SiEmpty v-else-if="!loadError" :icon="Grid">
      <p>{{ hint || '请从链路列表勾选两条 Trace 再对比' }}</p>
      <el-button type="primary" plain size="small" class="mt-2" @click="goBack">返回列表</el-button>
    </SiEmpty>
  </div>
</template>

<script setup lang="ts">
import { computed, defineComponent, h, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowLeft, Grid, Lightning, Sort, Refresh, ArrowDown, ArrowRight, Download } from '@element-plus/icons-vue'
import { ApiService, type AiCompareResult } from '../services/ApiService'
import AiExplainPanel from '../components/AiExplainPanel.vue'
import SiAlert from '../components/SiAlert.vue'
import SiEmpty from '../components/SiEmpty.vue'
import SiLoading from '../components/SiLoading.vue'
import SiDataTable from '../components/SiDataTable.vue'
import type { SiColumn } from '../components/siTable'
import {
  buildCompareSummaryExport,
  buildOpDurationDiff,
  buildTraceTimeline,
  filterOpDiffByMinDelta,
  formatDuration,
  formatWaterfallOpLabel,
  normalizeSpanKind,
  type OpDiffRow,
  type TraceSpanLike,
  type TraceTimelineModel,
  type WaterfallRow
} from '../utils/traceTimeline'
import { loadFailedMessage, TRACE_NOT_FOUND } from '../utils/timeRange'
import { resolveHours } from '../utils/insightQuery'

const CompactWaterfall = defineComponent({
  name: 'CompactWaterfall',
  props: {
    timeline: { type: Object as () => TraceTimelineModel, required: true }
  },
  setup(props) {
    return () => {
      const tl = props.timeline
      const ticks = tl.tickMarks || []
      return h('div', { class: 'si-cwf' }, [
        h('div', { class: 'si-cwf__axis' }, [
          h('div', { class: 'si-cwf__axis-track' },
            ticks.map((t, i) =>
              h('span', {
                key: i,
                class: 'si-cwf__tick',
                style: { left: `${(i / (ticks.length - 1 || 1)) * 100}%` }
              }, formatDuration(t))
            )
          )
        ]),
        ...tl.rows.map((row: WaterfallRow, idx: number) =>
          h('div', {
            key: row.span.spanId || idx,
            class: [
              'si-cwf__row',
              row.isError ? 'is-error' : '',
              row.isOnCriticalPath ? 'is-critical' : ''
            ]
          }, [
            h('div', {
              class: 'si-cwf__meta',
              style: { paddingLeft: `${6 + row.depth * 10}px` }
            }, [
              h('div', { class: 'si-cwf__svc-row' }, [
                h('span', { class: 'si-cwf__svc', style: { color: row.color } }, row.span.serviceName || '-'),
                normalizeSpanKind(row.span.spanKind)
                  ? h('span', {
                      class: ['si-cwf__kind', 'is-' + normalizeSpanKind(row.span.spanKind).toLowerCase()]
                    }, normalizeSpanKind(row.span.spanKind))
                  : null
              ]),
              h('span', { class: 'si-cwf__op', title: row.span.operationName }, formatWaterfallOpLabel(row.span))
            ]),
            h('div', { class: 'si-cwf__track' }, [
              h('div', {
                class: ['si-cwf__bar', row.isError ? 'is-error' : ''],
                style: {
                  left: `${row.offsetPct}%`,
                  width: `${Math.min(row.widthPct, 100 - row.offsetPct)}%`,
                  background: row.isError ? 'var(--danger-color)' : row.color
                },
                title: `${row.span.serviceName} · ${formatWaterfallOpLabel(row.span)}\n${formatDuration(row.durationMs)}`
              })
            ]),
            h('div', { class: 'si-cwf__dur' }, formatDuration(row.durationMs))
          ])
        )
      ])
    }
  }
})

const route = useRoute()
const router = useRouter()

const loading = ref(true)
const loadError = ref('')
const hint = ref('')
const explainHint = ref('')
const traceA = ref('')
const traceB = ref('')
const leftSpans = ref<TraceSpanLike[] | null>(null)
const rightSpans = ref<TraceSpanLike[] | null>(null)
/** 差分表默认收起，把视口留给瀑布 */
const diffExpanded = ref(false)
const explainResult = ref<AiCompareResult | null>(null)
const explainMeta = ref('')
const explaining = ref(false)
const aiStatus = ref({
  enabled: false,
  invokeReady: false,
  provider: '',
  model: '',
  baseUrl: '',
  statusLabel: '未启用',
  reason: ''
})

const COMPARE_MIN_DELTA_KEY = 'si.compare.minDeltaMs'

const readMinDelta = () => {
  try {
    const n = Number(localStorage.getItem(COMPARE_MIN_DELTA_KEY))
    if (!Number.isFinite(n) || n <= 0) return 0
    return Math.min(60_000, Math.round(n))
  } catch {
    return 0
  }
}

const minDeltaMs = ref(readMinDelta())
const effectiveMinDelta = computed(() => {
  const n = Number(minDeltaMs.value)
  if (!Number.isFinite(n) || n <= 0) return 0
  return Math.min(60_000, Math.round(n))
})

const leftTimeline = computed(() => buildTraceTimeline(leftSpans.value || []))
const rightTimeline = computed(() => buildTraceTimeline(rightSpans.value || []))
const allDiffRows = computed(() =>
  buildOpDurationDiff(leftSpans.value || [], rightSpans.value || [], 40)
)
const diffRows = computed(() => filterOpDiffByMinDelta(allDiffRows.value, effectiveMinDelta.value))
const hiddenDiffCount = computed(() => Math.max(0, allDiffRows.value.length - diffRows.value.length))
const TOP_DIFF_LIMIT = 3
const topDiffKey = (row: OpDiffRow) => `${row.serviceName}\0${row.operationName}`
const topDiffs = computed(() =>
  diffRows.value.filter((row) => row.onlyLeft || row.onlyRight || Math.abs(row.deltaMs) > 0).slice(0, TOP_DIFF_LIMIT)
)
const topDiffKeys = computed(() => new Set(topDiffs.value.map(topDiffKey)))
const isTopDiff = (row: OpDiffRow) => topDiffKeys.value.has(topDiffKey(row))
const topDiffEmpty = computed(() => {
  if (allDiffRows.value.length === 0) return '这两条 Trace 没有可对比的操作。'
  if (diffRows.value.length === 0) return `没有耗时差达到 ${effectiveMinDelta.value} ms 的操作。`
  return '这两条 Trace 的同名操作耗时没有差别。'
})
const diffEmptyText = computed(() => {
  if (allDiffRows.value.length === 0) return '无可对比操作'
  return `没有耗时差达到 ${effectiveMinDelta.value} ms 的操作`
})
const canSwap = computed(() => !!(traceA.value && traceB.value && !loading.value))
const canExplain = computed(
  () =>
    !!(
      aiStatus.value.invokeReady &&
      traceA.value &&
      traceB.value &&
      leftSpans.value?.length &&
      rightSpans.value?.length
    )
)
const aiExplainTitle = computed(() => {
  if (aiStatus.value.reason) return aiStatus.value.reason
  if (aiStatus.value.invokeReady) {
    return `调用 ${aiStatus.value.provider || 'AI'} / ${aiStatus.value.model || 'model'} 对比两条 Trace`
  }
  return 'AI 未就绪：请到「设置 → AI 解读」配置'
})

const shortId = (id: string) => {
  const s = String(id || '')
  return s.length > 14 ? `${s.slice(0, 10)}…` : s || '—'
}

const hoursForBack = () => {
  const h = resolveHours(route.query, 24)
  return String(h)
}

const goBack = () => {
  router.push({ path: '/traces', query: { hours: hoursForBack() } })
}

const openDetail = (id: string) => {
  if (!id) return
  router.push({
    name: 'trace-detail',
    params: { traceId: id },
    query: { hours: hoursForBack() }
  })
}

const swapSides = () => {
  if (!canSwap.value) return
  explainResult.value = null
  explainHint.value = ''
  router.replace({
    path: '/traces/compare',
    query: { a: traceB.value, b: traceA.value, hours: hoursForBack() }
  })
}

const runCompareExplain = async () => {
  if (!canExplain.value || explaining.value) return
  explaining.value = true
  explainHint.value = ''
  try {
    const res = await ApiService.compareTracesAi(traceA.value, traceB.value)
    if (!res) {
      explainHint.value = '对比解读请求失败（网络或鉴权）'
      return
    }
    explainResult.value = res
    explainMeta.value = [res.provider, res.model].filter(Boolean).join(' · ')
    if (res.degraded) {
      explainHint.value = res.message || res.reason || '已降级：请检查 AI 配置'
    }
  } finally {
    explaining.value = false
  }
}

watch(effectiveMinDelta, (ms) => {
  try {
    localStorage.setItem(COMPARE_MIN_DELTA_KEY, String(ms))
  } catch {
    /* 隐私模式等写不进去时仍可当次使用 */
  }
})

const downloadSummary = () => {
  if (!leftSpans.value || !rightSpans.value) return
  const body = buildCompareSummaryExport({
    traceA: {
      traceId: traceA.value,
      serviceCount: leftTimeline.value.serviceCount,
      spanCount: leftTimeline.value.rows.length,
      durationMs: Math.round(leftTimeline.value.totalDurationMs),
      errorCount: leftTimeline.value.errorCount
    },
    traceB: {
      traceId: traceB.value,
      serviceCount: rightTimeline.value.serviceCount,
      spanCount: rightTimeline.value.rows.length,
      durationMs: Math.round(rightTimeline.value.totalDurationMs),
      errorCount: rightTimeline.value.errorCount
    },
    ignoreBelowMs: effectiveMinDelta.value,
    omittedCount: hiddenDiffCount.value,
    rows: diffRows.value
  })
  const blob = new Blob([JSON.stringify(body, null, 2)], { type: 'application/json' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  const stamp = new Date().toISOString().slice(0, 19).replace(/[:T]/g, '-')
  link.href = url
  const fileId = (id: string) => String(id || 'trace').replace(/[^\w.-]+/g, '').slice(0, 10)
  link.download = `insight-compare-${fileId(traceA.value)}-${fileId(traceB.value)}-${stamp}.json`
  link.click()
  URL.revokeObjectURL(url)
}

const formatDelta = (delta: number, row: OpDiffRow) => {
  if (row.onlyLeft) return '仅 A'
  if (row.onlyRight) return '仅 B'
  if (delta === 0) return '0'
  const sign = delta > 0 ? '+' : '−'
  return `${sign}${formatDuration(Math.abs(delta))}`
}

const diffColumns: SiColumn<OpDiffRow>[] = [
  { key: 'service', label: '服务', value: (row) => row.serviceName },
  {
    key: 'operation',
    label: '操作',
    cellClass: 'si-compare__op',
    title: (row) => row.operationName
  },
  {
    key: 'leftMax',
    label: 'A max',
    value: (row) => (row.onlyRight ? '—' : formatDuration(row.leftMaxMs))
  },
  {
    key: 'rightMax',
    label: 'B max',
    value: (row) => (row.onlyLeft ? '—' : formatDuration(row.rightMaxMs))
  },
  {
    key: 'delta',
    label: 'Δ',
    cellClass: 'si-compare__delta',
    value: (row) => formatDelta(row.deltaMs, row)
  },
  { key: 'counts', label: '次数 A/B', value: (row) => `${row.leftCount} / ${row.rightCount}` }
]

const diffRowKey = (row: OpDiffRow, index: number) => `${row.serviceName}\0${row.operationName}\0${index}`

const diffRowClass = (row: OpDiffRow) => {
  if (row.onlyLeft || row.onlyRight) return 'si-compare__diff-muted'
  if (row.deltaMs > 20) return 'si-compare__diff-slow'
  if (row.deltaMs < -20) return 'si-compare__diff-fast'
  return ''
}

const alignScaleMs = computed(() => {
  let max = 1
  for (const row of diffRows.value) {
    if (row.leftMaxMs > max) max = row.leftMaxMs
    if (row.rightMaxMs > max) max = row.rightMaxMs
  }
  return max
})

const alignHeatMaxMs = computed(() => {
  let max = 1
  for (const row of diffRows.value) {
    if (row.onlyLeft || row.onlyRight) continue
    const abs = Math.abs(row.deltaMs)
    if (abs > max) max = abs
  }
  return max
})

const alignBarWidth = (ms: number) => {
  const pct = Math.max(0, Math.min(100, (ms / alignScaleMs.value) * 100))
  return `${pct}%`
}

const alignRowClass = (row: OpDiffRow) => {
  if (row.onlyLeft || row.onlyRight) return 'is-only'
  if (row.deltaMs > 20) return 'is-slow'
  if (row.deltaMs < -20) return 'is-fast'
  return ''
}

const alignHeatStyle = (row: OpDiffRow) => {
  if (row.onlyLeft || row.onlyRight || row.deltaMs === 0) return undefined
  const t = Math.min(1, Math.abs(row.deltaMs) / alignHeatMaxMs.value)
  return { '--si-align-heat': (0.14 + t * 0.5).toFixed(2) }
}

const load = async () => {
  const a = String(route.query.a || '').trim()
  const b = String(route.query.b || '').trim()
  traceA.value = a
  traceB.value = b
  leftSpans.value = null
  rightSpans.value = null
  loadError.value = ''
  hint.value = ''
  explainResult.value = null
  explainHint.value = ''

  if (!a || !b) {
    loading.value = false
    hint.value = '请从链路列表勾选两条 Trace 后点「对比」，或在地址栏提供 a、b 两个 traceId'
    return
  }
  if (a === b) {
    loading.value = false
    hint.value = 'A 与 B 不能是同一条 Trace'
    return
  }

  loading.value = true
  try {
    const [la, lb] = await Promise.all([
      ApiService.getTraceDetail(a),
      ApiService.getTraceDetail(b)
    ])
    if (!la?.length) {
      loadError.value = `${TRACE_NOT_FOUND}（A: ${shortId(a)}）`
      return
    }
    if (!lb?.length) {
      loadError.value = `${TRACE_NOT_FOUND}（B: ${shortId(b)}）`
      return
    }
    leftSpans.value = la
    rightSpans.value = lb
  } catch {
    loadError.value = loadFailedMessage('Trace 对比')
  } finally {
    loading.value = false
  }
}

watch(() => [route.query.a, route.query.b], () => load())
onMounted(async () => {
  aiStatus.value = await ApiService.getAiStatus()
  await load()
})
</script>

<style scoped>
.si-compare__alert {
  margin-bottom: 0.75rem;
}

.si-compare__top {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: flex-start;
  gap: 0.75rem 1rem;
  margin-bottom: 1rem;
}

.si-compare__title {
  margin: 0.15rem 0 0.2rem;
  font-size: 1.25rem;
  font-weight: 700;
  color: var(--si-ink);
}

.si-compare__back {
  color: var(--si-muted);
  text-decoration: none;
  font-size: 0.85rem;
}

.si-compare__list-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.45rem 0.75rem;
  margin-bottom: 0.5rem;
}

.si-compare__list-bar-label {
  font-size: 0.9rem;
  font-weight: 650;
  color: var(--si-ink);
}

.si-compare__actions {
  display: flex;
  gap: 0.45rem;
  align-items: center;
  flex-shrink: 0;
}

.si-compare__actions :deep(.el-button) {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  white-space: nowrap;
}

.si-compare__diff-toggle {
  display: inline-flex;
  align-items: center;
  gap: 0.4rem;
  color: var(--si-ink) !important;
}

.si-compare__text--danger {
  color: var(--danger-color);
}

.si-compare__panels {
  display: grid;
  grid-template-columns: 1fr;
  gap: 1rem;
  margin-bottom: 1rem;
}

@media (min-width: 992px) {
  .si-compare__panels {
    grid-template-columns: 1fr 1fr;
  }
}

.si-compare__panel {
  border: 1px solid var(--card-border);
  border-radius: 10px;
  background: var(--card-bg);
  padding: 0.7rem 0.75rem 0.85rem;
  box-shadow: var(--box-shadow);
  min-height: 100%;
}

.si-compare__panel-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 0.25rem;
}

.si-compare__side {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 1.25rem;
  height: 1.25rem;
  border-radius: 4px;
  font-size: 0.7rem;
  font-weight: 800;
  color: #fff;
  background: var(--si-brand);
  margin-right: 0.4rem;
}

.si-compare__side--b { background: var(--si-kind-client-color); }

.si-compare__id {
  font-size: 0.78rem;
  color: var(--si-ink);
}

.si-compare__meta {
  margin: 0 0 0.55rem;
  font-size: 0.75rem;
  color: var(--si-muted);
}

.si-compare__diff-table :deep(td),
.si-compare__diff-table :deep(th) {
  padding: 0.25rem;
}

:deep(.si-compare__op) {
  max-width: 280px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

:deep(.si-compare__diff-slow) { background: var(--si-error-row-bg); }
:deep(.si-compare__diff-fast) { background: var(--si-success-row-bg); }
:deep(.si-compare__diff-muted) { opacity: 0.85; }
:deep(.si-compare__delta) { font-weight: 600; }

.si-compare__topdiff {
  margin: 0 0 0.85rem;
  padding: 0.75rem 0.9rem 0.8rem;
  border-radius: 10px;
  border: 1px solid var(--card-border);
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
}

.si-compare__topdiff-head {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  justify-content: space-between;
  gap: 0.35rem 0.75rem;
  margin-bottom: 0.55rem;
}

.si-compare__topdiff-title {
  margin: 0;
  font-size: 0.95rem;
  font-weight: 700;
  color: var(--si-ink);
}

.si-compare__topdiff-empty {
  margin: 0;
  font-size: 0.84rem;
  color: var(--si-muted);
}

.si-compare__topdiff-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 0.4rem;
}

.si-compare__topdiff-item {
  display: grid;
  grid-template-columns: 1.4rem minmax(0, 1fr) auto auto;
  gap: 0.55rem;
  align-items: center;
  padding: 0.4rem 0.5rem;
  border-radius: 6px;
  background: var(--si-surface-2);
}

.si-compare__topdiff-item.is-slow {
  background: var(--si-error-row-bg);
}

.si-compare__topdiff-item.is-fast {
  background: var(--si-success-row-bg);
}

.si-compare__topdiff-rank {
  font-family: var(--font-numeric);
  font-weight: 800;
  color: var(--si-ink);
}

.si-compare__topdiff-label {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 0.05rem;
}

.si-compare__topdiff-svc {
  font-size: 0.72rem;
  font-weight: 700;
  color: var(--si-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.si-compare__topdiff-op {
  font-size: 0.86rem;
  color: var(--si-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.si-compare__topdiff-ms,
.si-compare__topdiff-delta {
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-size: 0.78rem;
  font-weight: 650;
  color: var(--si-ink-soft);
  white-space: nowrap;
}

.si-compare__topdiff-item.is-slow .si-compare__topdiff-delta {
  color: var(--si-chart-palette-7);
}

.si-compare__topdiff-item.is-fast .si-compare__topdiff-delta {
  color: var(--si-chart-palette-2);
}

.si-align__row.is-top {
  box-shadow: inset 3px 0 0 var(--si-chart-palette-7);
}

.si-compare__diff-tools {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.55rem 0.85rem;
  margin: 0.15rem 0 0.85rem;
}

.si-compare__min-delta {
  display: inline-flex;
  align-items: center;
  gap: 0.4rem;
  font-size: 0.82rem;
  color: var(--si-ink);
}

.si-compare__min-delta :deep(.el-input-number) {
  width: 7.2rem;
}

.si-compare__diff {
  margin-top: 1rem;
  border-radius: 10px;
  box-shadow: var(--box-shadow);
  --el-card-border-color: var(--card-border);
  --el-card-bg-color: var(--card-bg);
}

.si-align {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 0.35rem;
  max-height: 32rem;
  overflow: auto;
}

.si-align__row {
  display: grid;
  grid-template-columns: minmax(140px, 32%) minmax(180px, 1fr) 4.6rem;
  gap: 0.55rem;
  align-items: center;
  padding: 0.35rem 0.45rem;
  border-radius: 6px;
  background: var(--si-surface-2);
}

.si-align__row.is-slow {
  background: color-mix(in srgb, var(--si-chart-palette-7) calc(var(--si-align-heat, 0.2) * 100%), var(--si-surface-2));
}

.si-align__row.is-fast {
  background: color-mix(in srgb, var(--si-chart-palette-2) calc(var(--si-align-heat, 0.2) * 100%), var(--si-surface-2));
}

.si-align__label {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 0.05rem;
}

.si-align__svc {
  font-size: 0.72rem;
  font-weight: 700;
  color: var(--si-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.si-align__op {
  font-size: 0.82rem;
  color: var(--si-ink);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.si-align__tracks {
  display: flex;
  flex-direction: column;
  gap: 0.22rem;
  min-width: 0;
}

.si-align__track {
  display: grid;
  grid-template-columns: 1rem 1fr 3.4rem;
  gap: 0.35rem;
  align-items: center;
}

.si-align__side {
  font-size: 0.68rem;
  font-weight: 800;
  color: var(--si-brand);
}

.si-align__side--b {
  color: var(--si-kind-client-color);
}

.si-align__rail {
  position: relative;
  height: 0.72rem;
  border-radius: 3px;
  background: var(--si-track-bg);
  overflow: hidden;
}

.si-align__bar {
  position: absolute;
  left: 0;
  top: 0;
  bottom: 0;
  min-width: 2px;
  border-radius: 3px;
}

.si-align__bar--a {
  background: var(--si-brand);
}

.si-align__bar--b {
  background: var(--si-kind-client-color);
}

.si-align__missing {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  padding-left: 0.35rem;
  font-size: 0.68rem;
  color: var(--si-muted);
}

.si-align__ms,
.si-align__delta {
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-size: 0.75rem;
  font-weight: 650;
  color: var(--si-ink-soft);
  text-align: right;
  white-space: nowrap;
}

.si-align__row.is-slow .si-align__delta {
  color: var(--si-chart-palette-7);
}

.si-align__row.is-fast .si-align__delta {
  color: var(--si-chart-palette-2);
}

.si-compare__diff-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  flex-wrap: wrap;
  gap: 0.5rem;
  width: 100%;
}

.si-compare__diff-title {
  font-weight: 600;
}

.si-compare__diff-hint {
  font-size: 0.85rem;
  color: var(--si-muted);
}

.si-compare__diff-empty {
  padding: 0.75rem;
  color: var(--si-muted);
  font-size: 0.85rem;
}

/* compact waterfall */
:deep(.si-cwf) {
  display: flex;
  flex-direction: column;
  gap: 0.12rem;
  border: 1px solid var(--si-table-border);
  border-radius: 6px;
  background: var(--si-surface-1);
  padding: 0.4rem 0.45rem 0.5rem;
  overflow-x: auto;
}

:deep(.si-cwf__axis),
:deep(.si-cwf__row) {
  display: grid;
  grid-template-columns: minmax(148px, 38%) 1fr 3.6rem;
  gap: 0.4rem;
  align-items: center;
  min-width: 460px;
}

:deep(.si-cwf__row) {
  padding: 0.12rem 0;
}

:deep(.si-cwf__axis) {
  padding-bottom: 0.15rem;
  margin-bottom: 0.05rem;
  border-bottom: 1px dashed var(--si-table-border);
}

:deep(.si-cwf__axis-track) {
  position: relative;
  height: 0.9rem;
  grid-column: 2;
}

:deep(.si-cwf__tick) {
  position: absolute;
  transform: translateX(-50%);
  font-size: 0.68rem;
  color: var(--si-muted);
  font-weight: 600;
  white-space: nowrap;
}

:deep(.si-cwf__tick:first-child) { transform: translateX(0); }
:deep(.si-cwf__tick:last-child) { transform: translateX(-100%); }

:deep(.si-cwf__row.is-critical) {
  box-shadow: inset 2px 0 0 var(--si-critical-color);
}

:deep(.si-cwf__meta) {
  display: flex;
  flex-direction: column;
  gap: 0;
  min-width: 0;
}

:deep(.si-cwf__svc-row) {
  display: flex;
  align-items: center;
  gap: 0.25rem;
  min-width: 0;
}

:deep(.si-cwf__svc) {
  font-size: 0.78rem;
  font-weight: 700;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

:deep(.si-cwf__kind) {
  flex: 0 0 auto;
  font-size: 0.62rem;
  font-weight: 700;
  padding: 0.1rem 0.28rem;
  border-radius: 2px;
  border: 1px solid transparent;
  color: var(--si-muted);
}

:deep(.si-cwf__kind.is-server) {
  color: var(--si-kind-server-color);
  border-color: var(--si-kind-server-border);
  background: var(--si-kind-server-bg);
}

:deep(.si-cwf__kind.is-client) {
  color: var(--si-kind-client-color);
  border-color: var(--si-kind-client-border);
  background: var(--si-kind-client-bg);
}

:deep(.si-cwf__op) {
  font-size: 0.82rem;
  color: var(--si-ink);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

:deep(.si-cwf__track) {
  position: relative;
  height: 0.85rem;
  background: var(--si-track-bg);
  border-radius: 3px;
}

:deep(.si-cwf__bar) {
  position: absolute;
  top: 0;
  bottom: 0;
  border-radius: 3px;
  min-width: 2px;
}

:deep(.si-cwf__dur) {
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-size: 0.78rem;
  font-weight: 600;
  color: var(--si-ink-soft);
  text-align: right;
}
</style>
