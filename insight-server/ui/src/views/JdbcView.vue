<template>
  <div class="si-page fade-in si-jdbc-page">
    <SiPageHeader title="数据库" icon="Coin">
      <SiFilterBar
        v-model:service="selectedService"
        v-model:window="observationWindow"
        :services="services"
        :loading="loading"
        service-id="jdbc-service"
        hours-id="jdbc-hours"
        @service-change="onFilterChange"
        @window-change="onWindowChange"
        @refresh="load"
      />
    </SiPageHeader>

    <p class="si-jdbc-hint">
      <el-icon class="me-1"><InfoFilled /></el-icon>
      统计 SQL 与文档库 · {{ formatWindowLabel(observationWindow) }}
      <template v-if="selectedService"> · 服务 {{ selectedService }}</template>
    </p>

    <SiAlert v-if="loadError" tone="danger" class="si-jdbc__alert">{{ loadError }}</SiAlert>
    <SiAlert v-else-if="focusFingerprint" tone="info" class="si-jdbc__alert">
      正在查看同类 SQL：
      <code class="si-jdbc-focus-fp" :title="focusFingerprint">{{ focusFingerprintShort }}</code>
      <el-button link type="primary" size="small" class="ms-1" @click="clearFingerprintFocus">清除</el-button>
    </SiAlert>
    <SiAlert v-else-if="focusCollection" tone="info" class="si-jdbc__alert">
      正在查看同类文档库：
      <code class="si-jdbc-focus-fp" :title="focusCollection">{{ focusCollection }}</code>
      <template v-if="focusDbOp"> · {{ focusDbOp }}</template>
      <el-button link type="primary" size="small" class="ms-1" @click="clearMongoFocus">清除</el-button>
    </SiAlert>

    <SiLoading v-if="loading" text="正在加载数据库汇总…" />

    <template v-else-if="summary">
      <SiAlert v-if="summary.aggregated || mongoSummary?.aggregated" tone="info" class="si-jdbc__alert">
        调用记录太多，这一页按语句指纹、库实例和文档库集合汇总，没有把全部调用装进来。次数、错误和耗时仍可用；下面的样例只保留一部分。
      </SiAlert>
      <section class="si-jdbc-kpis" aria-label="关键指标">
        <div class="si-jdbc-kpi">
          <div class="si-jdbc-kpi__label">JDBC Span</div>
          <div class="si-jdbc-kpi__value">{{ summary.kpis.spanCount }}</div>
        </div>
        <div class="si-jdbc-kpi">
          <div class="si-jdbc-kpi__label">错误</div>
          <div class="si-jdbc-kpi__value" :class="{ 'is-danger': summary.kpis.errorCount > 0 }">
            {{ summary.kpis.errorCount }}
          </div>
        </div>
        <div class="si-jdbc-kpi">
          <div class="si-jdbc-kpi__label">慢查询</div>
          <div class="si-jdbc-kpi__value" :class="{ 'is-warn': summary.kpis.slowCount > 0 }">
            {{ summary.kpis.slowCount }}
          </div>
        </div>
        <div class="si-jdbc-kpi">
          <div class="si-jdbc-kpi__label">平均 / p95 / 最大</div>
          <div class="si-jdbc-kpi__value si-jdbc-kpi__value--sm">
            {{ formatDuration(summary.kpis.avgMs) }}
            <span class="si-jdbc-kpi__sub">/ {{ formatDuration(summary.kpis.p95Ms) }}</span>
            <span class="si-jdbc-kpi__sub">/ {{ formatDuration(summary.kpis.maxMs) }}</span>
          </div>
        </div>
      </section>

      <SiEmpty v-if="summary.kpis.spanCount === 0" :icon="Coin">
        <p class="si-jdbc-empty__text">{{ emptyInRangeShort(hours, 'JDBC 调用') }}</p>
        <p v-if="selectedService" class="si-jdbc-empty__hint">
          当前按业务服务「{{ selectedService }}」筛选。JDBC Span 记在<strong>执行 SQL 的服务</strong>上
          （例如 Consumer 调 <code>/call-jdbc-slow</code> 时，库调用在 Provider）。
          可改选 Provider，或选「全部服务」。
        </p>
        <p v-else class="si-jdbc-empty__hint">
          请确认业务已启用 <code>jdbc-tracing-enabled</code> 并上报到 insight-server；拓扑图不再显示库节点。
        </p>
        <el-button
          v-if="selectedService"
          type="primary"
          plain
          size="small"
          class="si-jdbc-empty__btn"
          @click="clearServiceFilter"
        >
          查看全部服务
        </el-button>
      </SiEmpty>

      <template v-else>
        <SiSection title="按数据库" icon="Monitor" :count="summary.byRemote.length" label="按库聚合">
          <SiDataTable
            :rows="summary.byRemote"
            :columns="remoteColumns"
            row-key="remoteService"
          />
        </SiSection>

        <SiSection
          title="SQL 指纹"
          icon="Document"
          :count="displayedFingerprints.length"
          label="按语句形态聚合"
        >
          <p class="si-jdbc-fp-hint">参数已归一化为 ?；点击行或「样例链路」打开 Trace。</p>
          <SiDataTable
            :rows="displayedFingerprints"
            :columns="fingerprintColumns"
            :row-key="fingerprintKey"
            :row-class="fingerprintRowClass"
            clickable
            @row-click="onFingerprintClick"
          >
            <template #cell-fingerprint="{ row }">
              <span v-if="row.sqlType" class="si-jdbc-sql-type">{{ row.sqlType }}</span>
              {{ row.fingerprint || '—' }}
            </template>
            <template #cell-action="{ row }">
              <el-button
                type="primary"
                plain
                size="small"
                :disabled="!row.sampleTraceId"
                @click.stop="goTrace(row.sampleTraceId, row.sampleSpanId, row.fingerprint)"
              >
                样例链路
              </el-button>
            </template>
          </SiDataTable>
          <p v-if="focusFingerprint && displayedFingerprints.length === 0" class="si-jdbc-fp-miss">
            当前时间窗内没有匹配该指纹的聚合行，可扩大时间范围或清除筛选。
          </p>
        </SiSection>

        <SiSection title="最近 JDBC Span" icon="List" :count="displayedRecent.length" label="最近 JDBC">
          <SiDataTable
            :rows="displayedRecent"
            :columns="recentColumns"
            :row-key="recentKey"
            :row-class="recentRowClass"
            clickable
            @row-click="onRecentClick"
          >
            <template #cell-operationName="{ row }">
              {{ row.operationName || '—' }}
              <SiStatusBadge v-if="row.slow" class="ms-1" tone="warn">慢</SiStatusBadge>
            </template>
            <template #cell-sql="{ row }">
              <span v-if="row.sqlType" class="si-jdbc-sql-type">{{ row.sqlType }}</span>
              {{ maskSql(row.sql) || '—' }}
            </template>
            <template #cell-status="{ row }">
              <SiStatusBadge :tone="jdbcFailed(row) ? 'danger' : 'success'">
                {{ row.statusCode || (row.success === false ? 'ERR' : 'OK') }}
              </SiStatusBadge>
            </template>
            <template #cell-traceId="{ row }">
              <code class="si-jdbc-cell--small">{{ shortId(row.traceId) }}</code>
            </template>
            <template #cell-action="{ row }">
              <el-button
                type="primary"
                plain
                size="small"
                :disabled="!row.traceId"
                @click.stop="goTrace(row.traceId, row.spanId, normalizeSqlFingerprint(row.sql))"
              >
                打开链路
              </el-button>
            </template>
          </SiDataTable>
        </SiSection>
      </template>

      <div id="mongo" class="si-jdbc-mongo">
      <SiSection
        title="文档库"
        icon="Coin"
        :count="sortedMongoRows.length"
        label="按集合和动作聚合"
      >
        <SiEmpty v-if="!mongoSummary || mongoSummary.kpis.spanCount === 0" :icon="Coin">
          <p class="si-jdbc-empty__text">{{ emptyInRangeShort(hours, '文档库调用') }}</p>
          <p class="si-jdbc-empty__hint">
            请确认业务已打开文档库追踪（默认关闭）并上报到监测中心。没有文档库驱动时不会采集。
          </p>
        </SiEmpty>
        <template v-else>
          <p class="si-jdbc-fp-hint">点击行或「样例链路」打开 Trace。返回后仍停在这个集合。</p>
          <div class="si-jdbc-mongo-sort" role="group" aria-label="文档库排序">
            <span>排序</span>
            <el-button
              size="small"
              :type="mongoSort === 'callCount' ? 'primary' : 'default'"
              plain
              @click="mongoSort = 'callCount'"
            >
              次数
            </el-button>
            <el-button
              size="small"
              :type="mongoSort === 'errorCount' ? 'primary' : 'default'"
              plain
              @click="mongoSort = 'errorCount'"
            >
              错误
            </el-button>
            <el-button
              size="small"
              :type="mongoSort === 'avgMs' ? 'primary' : 'default'"
              plain
              @click="mongoSort = 'avgMs'"
            >
              平均耗时
            </el-button>
          </div>
          <SiDataTable
            :rows="sortedMongoRows"
            :columns="mongoColumns"
            :row-key="mongoKey"
            :row-class="mongoRowClass"
            clickable
            @row-click="onMongoClick"
          >
            <template #cell-action="{ row }">
              <el-button
                type="primary"
                plain
                size="small"
                :disabled="!row.sampleTraceId"
                @click.stop="goMongoTrace(row)"
              >
                样例链路
              </el-button>
            </template>
          </SiDataTable>
          <p v-if="focusCollection && sortedMongoRows.length === 0" class="si-jdbc-fp-miss">
            当前时间窗内没有匹配该集合的聚合行，可扩大时间范围或清除筛选。
          </p>
        </template>
      </SiSection>
      </div>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { InfoFilled, Coin } from '@element-plus/icons-vue'
import SiAlert from '../components/SiAlert.vue'
import SiDataTable from '../components/SiDataTable.vue'
import SiEmpty from '../components/SiEmpty.vue'
import SiFilterBar from '../components/SiFilterBar.vue'
import SiLoading from '../components/SiLoading.vue'
import SiPageHeader from '../components/SiPageHeader.vue'
import SiSection from '../components/SiSection.vue'
import SiStatusBadge from '../components/SiStatusBadge.vue'
import type { SiColumn } from '../components/siTable'
import { ApiService } from '../services/ApiService'
import { formatDuration } from '../utils/traceTimeline'
import {
  emptyInRangeShort,
  formatWindowLabel,
  loadFailedMessage
} from '../utils/timeRange'
import {
  mergeQuery,
  persistWindow,
  resolveEnv,
  resolveWindow,
  windowHours,
  windowQueryPatch,
  type ObservationWindow
} from '../utils/insightQuery'
import { normalizeSqlFingerprint } from '../utils/sqlFingerprint'
import { loadPreviewPolicy, maskSql } from '../utils/previewRedaction'

const route = useRoute()
const router = useRouter()

const observationWindow = ref<ObservationWindow>({ kind: 'rolling', hours: 24 })
const hours = computed(() => windowHours(observationWindow.value))
const selectedService = ref('')
const services = ref<string[]>([])
const loading = ref(true)
const loadError = ref('')
type JdbcSummary = Awaited<ReturnType<typeof ApiService.getJdbcSummary>>
type MongoSummary = Awaited<ReturnType<typeof ApiService.getMongoSummary>>
type RemoteRow = JdbcSummary['byRemote'][number]
type FingerprintRow = JdbcSummary['byFingerprint'][number]
type RecentRow = JdbcSummary['recent'][number]
type MongoRow = MongoSummary['byCollection'][number]
type MongoSort = 'callCount' | 'errorCount' | 'avgMs'

const summary = ref<JdbcSummary | null>(null)
const mongoSummary = ref<MongoSummary | null>(null)
const mongoSort = ref<MongoSort>('callCount')
/** 从链路「同类 SQL」或 URL 带入的指纹聚焦 */
const focusFingerprint = ref('')
/** 从链路「同类文档库」或 URL 带入的集合 / 动作聚焦 */
const focusCollection = ref('')
const focusDbOp = ref('')

const focusFingerprintShort = computed(() => {
  const s = focusFingerprint.value
  if (s.length <= 72) return s
  return `${s.slice(0, 71)}…`
})

const displayedFingerprints = computed(() => {
  const rows = summary.value?.byFingerprint || []
  const fp = focusFingerprint.value
  if (!fp) return rows
  return rows.filter((r) => r.fingerprint === fp)
})

const displayedRecent = computed(() => {
  const rows = summary.value?.recent || []
  const fp = focusFingerprint.value
  if (!fp) return rows
  return rows.filter((r) => normalizeSqlFingerprint(r.sql) === fp)
})

const sortedMongoRows = computed(() => {
  let rows = [...(mongoSummary.value?.byCollection || [])]
  const collection = focusCollection.value
  const op = focusDbOp.value
  if (collection) {
    rows = rows.filter((row) => row.collection === collection)
  }
  if (op) {
    rows = rows.filter((row) => row.operation === op)
  }
  const key = mongoSort.value
  rows.sort((left, right) => Number(right[key]) - Number(left[key]))
  return rows
})

const remoteColumns: SiColumn<RemoteRow>[] = [
  {
    key: 'remoteService',
    label: '库（remoteService）',
    truncate: true,
    title: (row) => row.remoteService
  },
  { key: 'callCount', label: '次数', numeric: true },
  {
    key: 'errorCount',
    label: '错误',
    numeric: true,
    cellClass: (row) => (row.errorCount > 0 ? 'si-jdbc-cell--danger' : undefined)
  },
  {
    key: 'slowCount',
    label: '慢',
    numeric: true,
    cellClass: (row) => (row.slowCount > 0 ? 'si-jdbc-cell--warning' : undefined)
  },
  { key: 'avgMs', label: '平均', numeric: true, value: (row) => formatDuration(row.avgMs) },
  { key: 'maxMs', label: '最大', numeric: true, value: (row) => formatDuration(row.maxMs) }
]

const fingerprintColumns: SiColumn<FingerprintRow>[] = [
  {
    key: 'fingerprint',
    label: '指纹',
    truncate: true,
    title: (row) => row.sampleSql || row.fingerprint || undefined
  },
  {
    key: 'remoteService',
    label: '库',
    truncate: true,
    title: (row) => row.remoteService || undefined,
    value: (row) => row.remoteService || '—'
  },
  { key: 'callCount', label: '次数', numeric: true },
  {
    key: 'errorCount',
    label: '错误',
    numeric: true,
    cellClass: (row) => (row.errorCount > 0 ? 'si-jdbc-cell--danger' : undefined)
  },
  {
    key: 'p95Ms',
    label: 'p95',
    numeric: true,
    value: (row) => formatDuration(row.p95Ms)
  },
  { key: 'maxMs', label: '最大', numeric: true, value: (row) => formatDuration(row.maxMs) },
  { key: 'action', label: '', stopRowClick: true }
]

const recentColumns: SiColumn<RecentRow>[] = [
  { key: 'serviceName', label: '服务', value: (row) => row.serviceName || '—' },
  { key: 'operationName', label: '操作' },
  {
    key: 'remoteService',
    label: '库',
    truncate: true,
    title: (row) => row.remoteService || undefined,
    value: (row) => row.remoteService || '—'
  },
  {
    key: 'sql',
    label: 'SQL',
    truncate: true,
    title: (row) => row.sql || undefined
  },
  { key: 'durationMs', label: '耗时', numeric: true, value: (row) => formatDuration(row.durationMs) },
  { key: 'status', label: '状态' },
  { key: 'traceId', label: 'Trace' },
  { key: 'action', label: '', stopRowClick: true }
]

const mongoColumns: SiColumn<MongoRow>[] = [
  {
    key: 'collection',
    label: '集合',
    truncate: true,
    title: (row) => row.collection || undefined,
    value: (row) => row.collection || '—'
  },
  { key: 'operation', label: '动作', value: (row) => row.operation || '—' },
  {
    key: 'remoteService',
    label: '实例',
    truncate: true,
    title: (row) => row.remoteService || undefined,
    value: (row) => row.remoteService || '—'
  },
  { key: 'callCount', label: '次数', numeric: true },
  {
    key: 'errorCount',
    label: '错误',
    numeric: true,
    cellClass: (row) => (row.errorCount > 0 ? 'si-jdbc-cell--danger' : undefined)
  },
  {
    key: 'slowCount',
    label: '慢',
    numeric: true,
    cellClass: (row) => (row.slowCount > 0 ? 'si-jdbc-cell--warning' : undefined)
  },
  { key: 'avgMs', label: '平均', numeric: true, value: (row) => formatDuration(row.avgMs) },
  { key: 'p95Ms', label: 'p95', numeric: true, value: (row) => formatDuration(row.p95Ms) },
  { key: 'maxMs', label: '最大', numeric: true, value: (row) => formatDuration(row.maxMs) },
  { key: 'action', label: '', stopRowClick: true }
]

const shortId = (id: string) => {
  const s = String(id || '')
  return s.length > 12 ? `${s.slice(0, 8)}…` : s || '—'
}

const syncQueryToRoute = () => {
  persistWindow(observationWindow.value)
  // 不写 session 服务名：避免「全部服务」冲掉链路/拓扑记住的入口服务
  router.replace({
    path: '/jdbc',
    query: mergeQuery(route.query, {
      ...windowQueryPatch(observationWindow.value),
      service: selectedService.value || null,
      fingerprint: focusFingerprint.value || null,
      collection: focusCollection.value || null,
      dbOp: focusDbOp.value || null
    }),
    hash: route.hash
  })
}

const applyFingerprintFromRoute = () => {
  const raw = route.query.fingerprint
  focusFingerprint.value = typeof raw === 'string' ? raw.trim() : ''
}

const applyMongoFocusFromRoute = () => {
  const collection = route.query.collection
  const op = route.query.dbOp
  focusCollection.value = typeof collection === 'string' ? collection.trim() : ''
  focusDbOp.value = typeof op === 'string' ? op.trim() : ''
}

const clearFingerprintFocus = () => {
  focusFingerprint.value = ''
  syncQueryToRoute()
}

const clearMongoFocus = () => {
  focusCollection.value = ''
  focusDbOp.value = ''
  syncQueryToRoute()
}

const onWindowChange = () => {
  syncQueryToRoute()
  load()
}

const onFilterChange = () => {
  syncQueryToRoute()
  load()
}

const clearServiceFilter = () => {
  selectedService.value = ''
  onFilterChange()
}

const jdbcFailed = (row: RecentRow) => row.success === false || row.statusCode === 'ERROR'

const recentKey = (row: RecentRow, index: number) => `${row.spanId || row.traceId}-${index}`

const fingerprintKey = (row: FingerprintRow, index: number) =>
  `${row.fingerprint}-${row.remoteService}-${index}`

const mongoKey = (row: MongoRow, index: number) =>
  `${row.collection}-${row.operation}-${row.remoteService}-${index}`

const fingerprintRowClass = (row: FingerprintRow) =>
  focusFingerprint.value && row.fingerprint === focusFingerprint.value
    ? 'si-jdbc-row--focus'
    : undefined

const mongoRowClass = (row: MongoRow) =>
  focusCollection.value &&
  row.collection === focusCollection.value &&
  (!focusDbOp.value || row.operation === focusDbOp.value)
    ? 'si-jdbc-row--focus'
    : undefined

const recentRowClass = (row: RecentRow) =>
  focusFingerprint.value && normalizeSqlFingerprint(row.sql) === focusFingerprint.value
    ? 'si-jdbc-row--focus'
    : undefined

const onFingerprintClick = (row: FingerprintRow) => {
  goTrace(row.sampleTraceId, row.sampleSpanId, row.fingerprint)
}

const onRecentClick = (row: RecentRow) => {
  goTrace(row.traceId, row.spanId, normalizeSqlFingerprint(row.sql))
}

const onMongoClick = (row: MongoRow) => {
  goMongoTrace(row)
}

const goMongoTrace = (row: MongoRow) => {
  if (!row.sampleTraceId) return
  router.push({
    name: 'trace-detail',
    params: { traceId: row.sampleTraceId },
    query: mergeQuery({}, {
      ...windowQueryPatch(observationWindow.value),
      ret: 'jdbc',
      ...(row.sampleSpanId ? { span: row.sampleSpanId } : {}),
      collection: row.collection || focusCollection.value || null,
      dbOp: row.operation || focusDbOp.value || null
    })
  })
}

const goTrace = (traceId: string, spanId?: string, fingerprint?: string) => {
  if (!traceId) return
  const fp = (fingerprint || focusFingerprint.value || '').trim()
  const query = mergeQuery({}, {
    ...windowQueryPatch(observationWindow.value),
    ret: 'jdbc',
    ...(spanId ? { span: spanId } : {}),
    ...(fp ? { fingerprint: fp } : {})
  })
  router.push({
    name: 'trace-detail',
    params: { traceId },
    query
  })
}

const loadServices = async () => {
  try {
    services.value = await ApiService.getServiceNames(resolveEnv(route.query))
  } catch {
    services.value = []
  }
}

const load = async () => {
  loading.value = true
  loadError.value = ''
  try {
    const env = resolveEnv(route.query)
    const service = selectedService.value || undefined
    const [jdbc, mongo] = await Promise.all([
      ApiService.getJdbcSummary(observationWindow.value, service, 50, env),
      ApiService.getMongoSummary(observationWindow.value, service, env)
    ])
    summary.value = jdbc
    mongoSummary.value = mongo
  } catch {
    summary.value = null
    mongoSummary.value = null
    loadError.value = loadFailedMessage('数据库页')
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await loadPreviewPolicy()
  observationWindow.value = resolveWindow(route.query, 24)
  // 仅 URL 显式带 service 时筛选；不沿用链路/拓扑的 session 服务（常为入口 Consumer）
  selectedService.value =
    typeof route.query.service === 'string' ? route.query.service.trim() : ''
  applyFingerprintFromRoute()
  applyMongoFocusFromRoute()
  persistWindow(observationWindow.value)
  const q = route.query
  const hasWindowInUrl =
  (typeof q.hours === 'string' && q.hours !== '') ||
  (typeof q.from === 'string' && q.from !== '' && typeof q.to === 'string' && q.to !== '')
  if (!hasWindowInUrl || focusFingerprint.value || focusCollection.value) {
    syncQueryToRoute()
  }
  await loadServices()
  await load()
  await scrollToMongoHash()
})

watch(
  () => route.hash,
  () => {
    void scrollToMongoHash()
  }
)

/** 从仪表盘文档库卡片进来时，滚到文档库一段 */
async function scrollToMongoHash() {
  if (route.hash !== '#mongo') return
  await nextTick()
  document.getElementById('mongo')?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

watch(
  () => resolveEnv(route.query),
  () => {
    if (route.path !== '/jdbc') return
    void loadServices()
    void load()
  }
)

watch(
  () => route.query.fingerprint,
  () => {
    applyFingerprintFromRoute()
  }
)

watch(
  () => [route.query.collection, route.query.dbOp],
  () => {
    applyMongoFocusFromRoute()
  }
)
</script>

<style scoped>
.si-jdbc__alert {
  margin-bottom: 0.75rem;
}

.si-jdbc-focus-fp {
  font-size: 0.82rem;
  word-break: break-all;
}

.si-jdbc-fp-miss {
  margin: 0.5rem 0 0;
  font-size: 0.8rem;
  color: var(--si-muted, #6b7f76);
}

:deep(.si-jdbc-row--focus) {
  background: color-mix(in srgb, var(--si-brand-soft) 55%, transparent) !important;
}

.si-jdbc-empty__text {
  margin-bottom: 0.25rem;
}

.si-jdbc-empty__hint {
  font-size: 0.85rem;
  color: var(--si-muted);
  margin-bottom: 0.5rem;
}

.si-jdbc-empty__btn {
  margin-top: 0.25rem;
}

:deep(.si-jdbc-cell--small) {
  font-size: 0.84rem;
}

:deep(.si-jdbc-cell--danger) {
  color: var(--danger-color);
  font-weight: 600;
}

:deep(.si-jdbc-cell--warning) {
  color: var(--warning-color);
  font-weight: 600;
}

.si-jdbc-mongo {
  scroll-margin-top: 1rem;
}

.si-jdbc-hint {
  margin: 0 0 1rem;
  font-size: 0.85rem;
  color: var(--si-muted, #6b7f76);
}

.si-jdbc-fp-hint {
  margin: 0 0 0.65rem;
  font-size: 0.8rem;
  color: var(--si-muted, #6b7f76);
}

.si-jdbc-mongo-sort {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.4rem;
  margin: 0 0 0.65rem;
  font-size: 0.8rem;
  color: var(--si-muted, #6b7f76);
}

.si-jdbc-kpis {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(9rem, 1fr));
  gap: 0.75rem;
  margin-bottom: 1rem;
}

.si-jdbc-kpi {
  padding: 0.85rem 1rem;
  border: 1px solid var(--card-border);
  border-radius: 0.5rem;
  background: var(--card-bg);
  box-shadow: var(--box-shadow);
}

.si-jdbc-kpi__label {
  font-size: 0.7rem;
  letter-spacing: 0.04em;
  text-transform: uppercase;
  color: var(--si-muted, #6b7f76);
}

.si-jdbc-kpi__value {
  margin-top: 0.25rem;
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-size: 1.35rem;
  font-weight: 700;
  color: var(--si-ink, #15241f);
  line-height: 1.2;
}

.si-jdbc-kpi__value--sm {
  font-size: 1.05rem;
}

.si-jdbc-kpi__value.is-danger {
  color: #b91c1c;
}

.si-jdbc-kpi__value.is-warn {
  color: #b45309;
}

.si-jdbc-kpi__sub {
  font-weight: 500;
  font-size: 0.9em;
  color: var(--si-muted, #6b7f76);
}

.si-jdbc-sql-type {
  display: inline-block;
  margin-right: 0.35rem;
  padding: 0.05rem 0.35rem;
  border-radius: 0.25rem;
  background: var(--si-brand-soft);
  font-size: 0.7rem;
  font-weight: 600;
}

</style>
