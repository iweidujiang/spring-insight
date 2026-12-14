<template>
  <div class="si-page fade-in si-msg-page">
    <SiPageHeader title="消息" icon="Message">
      <SiFilterBar
        v-model:service="selectedService"
        v-model:window="observationWindow"
        :services="services"
        :loading="loading"
        service-id="messaging-service"
        hours-id="messaging-hours"
        @service-change="onFilterChange"
        @window-change="onWindowChange"
        @refresh="load"
      />
    </SiPageHeader>

    <p class="si-msg-hint">
      <el-icon class="me-1"><InfoFilled /></el-icon>
      分别统计 Rabbit 与 Kafka · {{ formatWindowLabel(observationWindow) }}
      <template v-if="selectedService"> · 服务 {{ selectedService }}</template>
    </p>

    <SiAlert v-if="loadError" tone="danger" class="si-msg__alert">{{ loadError }}</SiAlert>
    <template v-else>
      <SiAlert v-if="summary?.aggregated" tone="info" class="si-msg__alert">
        调用记录太多，这一页按目的地和操作汇总，没有把全部调用装进来。Rabbit 和 Kafka 仍分开。次数、错误和耗时仍可用；下面的样例只保留一部分。
      </SiAlert>
      <SiAlert v-if="focusDestination" tone="info" class="si-msg__alert">
        正在查看同类消息：
        <span v-if="focusSystem" class="si-msg-op-type">{{ systemLabel(focusSystem) }}</span>
        <code class="si-msg-focus" :title="focusDestination">{{ focusDestination }}</code>
        <template v-if="focusOperation">
          · <span class="si-msg-op-type">{{ focusOperation }}</span>
        </template>
        <el-button link type="primary" size="small" class="ms-1" @click="clearMessagingFocus">清除</el-button>
      </SiAlert>
    </template>

    <SiLoading v-if="loading" text="正在加载消息汇总…" />

    <template v-else-if="summary">
      <section class="si-msg-kpis" aria-label="关键指标">
        <div class="si-msg-kpi">
          <div class="si-msg-kpi__label">消息 Span</div>
          <div class="si-msg-kpi__value">{{ summary.kpis.spanCount }}</div>
        </div>
        <div class="si-msg-kpi">
          <div class="si-msg-kpi__label">错误</div>
          <div class="si-msg-kpi__value" :class="{ 'is-danger': summary.kpis.errorCount > 0 }">
            {{ summary.kpis.errorCount }}
          </div>
        </div>
        <div class="si-msg-kpi">
          <div class="si-msg-kpi__label">慢消息</div>
          <div class="si-msg-kpi__value" :class="{ 'is-warn': summary.kpis.slowCount > 0 }">
            {{ summary.kpis.slowCount }}
          </div>
        </div>
        <div class="si-msg-kpi">
          <div class="si-msg-kpi__label">平均 / p95 / 最大</div>
          <div class="si-msg-kpi__value si-msg-kpi__value--sm">
            {{ formatDuration(summary.kpis.avgMs) }}
            <span class="si-msg-kpi__sub">/ {{ formatDuration(summary.kpis.p95Ms) }}</span>
            <span class="si-msg-kpi__sub">/ {{ formatDuration(summary.kpis.maxMs) }}</span>
          </div>
        </div>
      </section>

      <SiEmpty v-if="summary.kpis.spanCount === 0" :icon="Message">
        <p class="si-msg-empty__text">{{ emptyInRangeShort(hours, '消息调用') }}</p>
        <p v-if="selectedService" class="si-msg-empty__hint">
          当前按业务服务「{{ selectedService }}」筛选。消息 Span 记在<strong>生产 / 消费的服务</strong>上。
          可改选实际发消息或收消息的服务，或选「全部服务」。
        </p>
        <p v-else class="si-msg-empty__hint">
          请在业务侧打开 <code>rabbit-tracing-enabled</code> 或 <code>kafka-tracing-enabled</code>。
          Rabbit 的交换机和队列在本页查看；Kafka 的 Topic 也会出现在服务拓扑里。
        </p>
        <el-button
          v-if="selectedService"
          type="primary"
          plain
          size="small"
          class="si-msg-empty__btn"
          @click="clearServiceFilter"
        >
          查看全部服务
        </el-button>
      </SiEmpty>

      <template v-else>
        <SiSection
          v-if="showRabbitSection"
          title="Rabbit"
          icon="Monitor"
          :count="rabbitDestinations.length"
          label="按交换机 / 队列"
        >
          <p v-if="rabbitDestinations.length === 0" class="si-msg-empty__hint">
            还没有 Rabbit 消息。请打开 <code>rabbit-tracing-enabled</code>。
          </p>
          <SiDataTable
            v-else
            :rows="rabbitDestinations"
            :columns="rabbitDestinationColumns"
            :row-key="destinationKey"
            :row-class="destinationRowClass"
          >
            <template #cell-destination="{ row }">
              {{ maskDestination(row.destination) || '—' }}
            </template>
          </SiDataTable>
        </SiSection>

        <SiSection
          v-if="showKafkaSection"
          title="Kafka"
          icon="Monitor"
          :count="kafkaDestinations.length"
          label="按 Topic"
        >
          <p v-if="kafkaDestinations.length === 0" class="si-msg-empty__hint">
            还没有 Kafka Topic。请打开 <code>kafka-tracing-enabled</code>。
          </p>
          <SiDataTable
            v-else
            :rows="kafkaDestinations"
            :columns="kafkaDestinationColumns"
            :row-key="destinationKey"
            :row-class="destinationRowClass"
          >
            <template #cell-destination="{ row }">
              {{ maskDestination(row.destination) || '—' }}
            </template>
          </SiDataTable>
        </SiSection>

        <SiSection
          title="按操作"
          icon="Collection"
          :count="displayedOperations.length"
          label="Rabbit 与 Kafka 分开汇总"
        >
          <p class="si-msg-op-hint">按发布 / 消费汇总次数与耗时；点击行或「样例链路」打开 Trace。</p>
          <ul v-if="operationBars.length" class="si-msg-op-bars" aria-label="操作次数分布">
            <li v-for="bar in operationBars" :key="bar.operation" class="si-msg-op-bar">
              <span class="si-msg-op-type">{{ bar.operation }}</span>
              <div class="si-msg-op-bar__track" :title="`${bar.callCount} 次`">
                <div class="si-msg-op-bar__fill" :style="{ width: bar.pct + '%' }" />
              </div>
              <span class="si-msg-op-bar__count">{{ bar.callCount }}</span>
            </li>
          </ul>
          <SiDataTable
            :rows="displayedOperations"
            :columns="operationColumns"
            :row-key="operationKey"
            :row-class="operationRowClass"
            clickable
            @row-click="onOperationClick"
          >
            <template #cell-operation="{ row }">
              <span class="si-msg-op-type">{{ systemLabel(row.system) }}</span>
              <span class="si-msg-op-type">{{ row.operation || '—' }}</span>
              <span v-if="row.sampleDestination" class="si-msg-op-sample-dest">{{ row.sampleDestination }}</span>
            </template>
            <template #cell-action="{ row }">
              <el-button
                type="primary"
                plain
                size="small"
                :disabled="!row.sampleTraceId"
                @click.stop="goTrace(row.sampleTraceId, row.sampleSpanId, row.sampleDestination || undefined, row.operation)"
              >
                样例链路
              </el-button>
            </template>
          </SiDataTable>
        </SiSection>

        <SiSection title="最近消息 Span" icon="List" :count="displayedRecent.length" label="最近消息">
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
            <template #cell-operation="{ row }">
              <span class="si-msg-op-type">{{ systemLabel(row.system) }}</span>
              <span v-if="row.operation" class="si-msg-op-type">{{ row.operation }}</span>
              {{ row.destination || '—' }}
              <span v-if="row.routingKey" class="si-msg-routing">{{ row.routingKey }}</span>
            </template>
            <template #cell-status="{ row }">
              <SiStatusBadge :tone="messagingFailed(row) ? 'danger' : 'success'">
                {{ row.statusCode || (row.success === false ? 'ERR' : 'OK') }}
              </SiStatusBadge>
            </template>
            <template #cell-traceId="{ row }">
              <code class="si-msg-cell--small">{{ shortId(row.traceId) }}</code>
            </template>
          </SiDataTable>
        </SiSection>
      </template>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { InfoFilled, Message } from '@element-plus/icons-vue'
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
import { loadPreviewPolicy, maskDestination } from '../utils/previewRedaction'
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

const route = useRoute()
const router = useRouter()

const observationWindow = ref<ObservationWindow>({ kind: 'rolling', hours: 24 })
const hours = computed(() => windowHours(observationWindow.value))
const selectedService = ref('')
const services = ref<string[]>([])
const loading = ref(true)
const loadError = ref('')
type MessagingSummary = Awaited<ReturnType<typeof ApiService.getMessagingSummary>>
type DestinationRow = MessagingSummary['byDestination'][number]
type OperationRow = MessagingSummary['byOperation'][number]
type RecentRow = MessagingSummary['recent'][number]

const summary = ref<MessagingSummary | null>(null)
/** 从链路「同类消息」或 URL 带入的目的地 / 操作聚焦 */
const focusDestination = ref('')
const focusOperation = ref('')
const focusSystem = ref('')

const matchesFocusSystem = (system?: string) =>
  !focusSystem.value || system === focusSystem.value

const displayedDestinations = computed(() => {
  const rows = (summary.value?.byDestination || []).filter((r) => matchesFocusSystem(r.system))
  const dest = focusDestination.value
  if (!dest) return rows
  return rows.filter((r) => r.destination === dest)
})

const displayedOperations = computed(() => {
  let rows = (summary.value?.byOperation || []).filter((r) => matchesFocusSystem(r.system))
  const op = focusOperation.value
  const dest = focusDestination.value
  if (op) {
    rows = rows.filter((r) => r.operation === op)
  }
  if (dest) {
    rows = rows.filter((r) => !r.sampleDestination || r.sampleDestination === dest)
  }
  return rows
})

const rabbitDestinations = computed(() =>
  displayedDestinations.value.filter((row) => row.system !== 'kafka')
)

const kafkaDestinations = computed(() =>
  displayedDestinations.value.filter((row) => row.system === 'kafka')
)

const showRabbitEmptyHint = computed(
  () => !focusDestination.value && rabbitDestinations.value.length === 0 && kafkaDestinations.value.length > 0
)

const showKafkaEmptyHint = computed(
  () => !focusDestination.value && kafkaDestinations.value.length === 0 && rabbitDestinations.value.length > 0
)

const showRabbitSection = computed(
  () => rabbitDestinations.value.length > 0 || showRabbitEmptyHint.value
)

const showKafkaSection = computed(
  () => kafkaDestinations.value.length > 0 || showKafkaEmptyHint.value
)

const displayedRecent = computed(() => {
  let rows = (summary.value?.recent || []).filter((r) => matchesFocusSystem(r.system))
  const dest = focusDestination.value
  const op = focusOperation.value
  if (dest) {
    rows = rows.filter((r) => r.destination === dest)
  }
  if (op) {
    rows = rows.filter((r) => r.operation === op)
  }
  return rows
})

const operationBars = computed(() => {
  const rows = displayedOperations.value
  if (!rows.length) return []
  const top = rows.slice(0, 8)
  const max = Math.max(...top.map((r) => r.callCount), 1)
  return top.map((r) => ({
    operation: `${systemLabel(r.system)} ${r.operation || '(unknown)'}`.trim(),
    callCount: r.callCount,
    pct: Math.max(4, Math.round((r.callCount / max) * 100))
  }))
})

const destinationMetricColumns = <T extends DestinationRow>(): SiColumn<T>[] => [
  { key: 'callCount', label: '次数', numeric: true },
  {
    key: 'errorCount',
    label: '错误',
    numeric: true,
    cellClass: (row) => (row.errorCount > 0 ? 'si-msg-cell--danger' : undefined)
  },
  {
    key: 'slowCount',
    label: '慢',
    numeric: true,
    cellClass: (row) => (row.slowCount > 0 ? 'si-msg-cell--warning' : undefined)
  },
  { key: 'avgMs', label: '平均', numeric: true, value: (row) => formatDuration(row.avgMs) },
  { key: 'maxMs', label: '最大', numeric: true, value: (row) => formatDuration(row.maxMs) }
]

const rabbitDestinationColumns: SiColumn<DestinationRow>[] = [
  {
    key: 'destination',
    label: '交换机 / 队列',
    truncate: true,
    title: (row) => row.destination
  },
  ...destinationMetricColumns<DestinationRow>()
]

const kafkaDestinationColumns: SiColumn<DestinationRow>[] = [
  {
    key: 'destination',
    label: 'Topic',
    truncate: true,
    title: (row) => row.destination
  },
  ...destinationMetricColumns<DestinationRow>()
]

const operationColumns: SiColumn<OperationRow>[] = [
  {
    key: 'operation',
    label: '操作',
    truncate: true,
    title: (row) => [row.operation, row.sampleDestination].filter(Boolean).join(' ') || undefined
  },
  { key: 'callCount', label: '次数', numeric: true },
  {
    key: 'errorCount',
    label: '错误',
    numeric: true,
    cellClass: (row) => (row.errorCount > 0 ? 'si-msg-cell--danger' : undefined)
  },
  {
    key: 'slowCount',
    label: '慢',
    numeric: true,
    cellClass: (row) => (row.slowCount > 0 ? 'si-msg-cell--warning' : undefined)
  },
  { key: 'p95Ms', label: 'p95', numeric: true, value: (row) => formatDuration(row.p95Ms) },
  { key: 'maxMs', label: '最大', numeric: true, value: (row) => formatDuration(row.maxMs) },
  { key: 'action', label: '', stopRowClick: true }
]

const recentColumns: SiColumn<RecentRow>[] = [
  { key: 'serviceName', label: '服务', value: (row) => row.serviceName || '—' },
  { key: 'operationName', label: '操作名' },
  {
    key: 'operation',
    label: '操作 / 目的地',
    truncate: true,
    title: (row) =>
      [row.operation, row.destination, row.routingKey].filter(Boolean).join(' ') || undefined
  },
  { key: 'durationMs', label: '耗时', numeric: true, value: (row) => formatDuration(row.durationMs) },
  { key: 'status', label: '状态' },
  { key: 'traceId', label: 'Trace' }
]

const shortId = (id: string) => {
  const s = String(id || '')
  return s.length > 12 ? `${s.slice(0, 8)}…` : s || '—'
}

const syncQueryToRoute = () => {
  persistWindow(observationWindow.value)
  router.replace({
    path: '/messaging',
    query: mergeQuery(route.query, {
      ...windowQueryPatch(observationWindow.value),
      service: selectedService.value || null,
      destination: focusDestination.value || null,
      operation: focusOperation.value || null,
      system: focusSystem.value || null
    })
  })
}

const applyFocusFromRoute = () => {
  const dest = route.query.destination
  const op = route.query.operation
  focusDestination.value = typeof dest === 'string' ? dest.trim() : ''
  focusOperation.value = typeof op === 'string' ? op.trim().toLowerCase() : ''
  const system = route.query.system
  const raw = typeof system === 'string' ? system.trim().toLowerCase() : ''
  focusSystem.value = raw === 'kafka' || raw === 'rabbitmq' ? raw : ''
}

const clearMessagingFocus = () => {
  focusDestination.value = ''
  focusOperation.value = ''
  focusSystem.value = ''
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

const messagingFailed = (row: RecentRow) => row.success === false || row.statusCode === 'ERROR'

const systemLabel = (system?: string) => (system === 'kafka' ? 'Kafka' : 'Rabbit')

const destinationKey = (row: DestinationRow) => `${row.system}:${row.destination}`

const operationKey = (row: OperationRow) => `${row.system}:${row.operation || '(unknown)'}`

const recentKey = (row: RecentRow, index: number) => `${row.spanId || row.traceId}-${index}`

const destinationRowClass = (row: DestinationRow) =>
  focusDestination.value &&
  row.destination === focusDestination.value &&
  matchesFocusSystem(row.system)
    ? 'si-msg-row--focus'
    : undefined

const operationRowClass = (row: OperationRow) =>
  focusOperation.value &&
  row.operation === focusOperation.value &&
  matchesFocusSystem(row.system)
    ? 'si-msg-row--focus'
    : undefined

const recentRowClass = (row: RecentRow) => {
  const destHit = focusDestination.value && row.destination === focusDestination.value
  const opHit = focusOperation.value && row.operation === focusOperation.value
  const systemHit = matchesFocusSystem(row.system)
  if (focusDestination.value || focusOperation.value) {
    if (systemHit && (!focusDestination.value || destHit) && (!focusOperation.value || opHit)) {
      return 'si-msg-row--focus'
    }
  }
  return undefined
}

const onOperationClick = (row: OperationRow) => {
  if (row.sampleTraceId) {
    goTrace(
      row.sampleTraceId,
      row.sampleSpanId,
      row.sampleDestination || undefined,
      row.operation,
      row.system
    )
  }
}

const onRecentClick = (row: RecentRow) => {
  goTrace(row.traceId, row.spanId, row.destination || undefined, row.operation || undefined, row.system)
}

const goTrace = (
  traceId: string,
  spanId?: string,
  destination?: string,
  operation?: string,
  system?: string
) => {
  if (!traceId) return
  const dest = (destination || focusDestination.value || '').trim()
  const op = (operation || focusOperation.value || '').trim().toLowerCase()
  const src = (system || focusSystem.value || '').trim().toLowerCase()
  const query = mergeQuery({}, {
    ...windowQueryPatch(observationWindow.value),
    ret: 'messaging',
    ...(spanId ? { span: spanId } : {}),
    ...(dest ? { destination: dest } : {}),
    ...(op ? { operation: op } : {}),
    ...(src === 'kafka' || src === 'rabbitmq' ? { system: src } : {})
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
    summary.value = await ApiService.getMessagingSummary(
      observationWindow.value,
      selectedService.value || undefined,
      50,
      resolveEnv(route.query)
    )
  } catch {
    summary.value = null
    loadError.value = loadFailedMessage('消息页')
  } finally {
    loading.value = false
  }
}

onMounted(async () => {
  await loadPreviewPolicy()
  observationWindow.value = resolveWindow(route.query, 24)
  selectedService.value =
    typeof route.query.service === 'string' ? route.query.service.trim() : ''
  applyFocusFromRoute()
  persistWindow(observationWindow.value)
  const q = route.query
  const hasWindowInUrl =
    (typeof q.hours === 'string' && q.hours !== '') ||
    (typeof q.from === 'string' && q.from !== '' && typeof q.to === 'string' && q.to !== '')
  if (!hasWindowInUrl || focusDestination.value || focusOperation.value) {
    syncQueryToRoute()
  }
  await loadServices()
  await load()
})

watch(
  () => resolveEnv(route.query),
  () => {
    if (route.path !== '/messaging') return
    void loadServices()
    void load()
  }
)

watch(
  () => [route.query.destination, route.query.operation],
  () => {
    applyFocusFromRoute()
  }
)
</script>

<style scoped>
.si-msg__alert {
  margin-bottom: 0.75rem;
}

.si-msg-focus {
  font-size: 0.82rem;
  word-break: break-all;
}

:deep(.si-msg-row--focus) {
  background: color-mix(in srgb, var(--si-brand-soft) 55%, transparent) !important;
}

.si-msg-empty__text {
  margin-bottom: 0.25rem;
}

.si-msg-empty__hint {
  font-size: 0.85rem;
  color: var(--si-muted);
  margin-bottom: 0.5rem;
}

.si-msg-empty__btn {
  margin-top: 0.25rem;
}

:deep(.si-msg-cell--small) {
  font-size: 0.84rem;
}

:deep(.si-msg-cell--danger) {
  color: var(--danger-color);
  font-weight: 600;
}

:deep(.si-msg-cell--warning) {
  color: var(--warning-color);
  font-weight: 600;
}

.si-msg-hint {
  margin: 0 0 1rem;
  font-size: 0.85rem;
  color: var(--si-muted);
}

.si-msg-kpis {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(9rem, 1fr));
  gap: 0.75rem;
  margin-bottom: 1rem;
}

.si-msg-kpi {
  padding: 0.85rem 1rem;
  border: 1px solid var(--card-border);
  border-radius: 0.5rem;
  background: var(--si-surface-1);
  box-shadow: var(--box-shadow);
}

.si-msg-kpi__label {
  font-size: 0.7rem;
  letter-spacing: 0.04em;
  text-transform: uppercase;
  color: var(--si-muted);
}

.si-msg-kpi__value {
  margin-top: 0.25rem;
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-size: 1.35rem;
  font-weight: 700;
  color: var(--si-ink);
  line-height: 1.2;
}

.si-msg-kpi__value--sm {
  font-size: 1.05rem;
}

.si-msg-kpi__value.is-danger {
  color: var(--danger-color);
}

.si-msg-kpi__value.is-warn {
  color: var(--warning-color);
}

.si-msg-kpi__sub {
  font-weight: 500;
  font-size: 0.9em;
  color: var(--si-muted);
}

.si-msg-op-type {
  display: inline-block;
  margin-right: 0.35rem;
  padding: 0.05rem 0.35rem;
  border-radius: 0.25rem;
  background: var(--si-brand-soft);
  font-size: 0.7rem;
  font-weight: 600;
}

.si-msg-op-hint {
  margin: 0 0 0.65rem;
  font-size: 0.82rem;
  color: var(--si-muted);
}

.si-msg-op-bars {
  list-style: none;
  margin: 0 0 0.85rem;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 0.35rem;
}

.si-msg-op-bar {
  display: grid;
  grid-template-columns: 5rem minmax(0, 1fr) 2.5rem;
  align-items: center;
  gap: 0.5rem;
}

.si-msg-op-bar__track {
  height: 0.45rem;
  border-radius: 999px;
  background: var(--si-surface-3, #f1f5f9);
  overflow: hidden;
}

.si-msg-op-bar__fill {
  height: 100%;
  border-radius: inherit;
  background: var(--si-brand);
  opacity: 0.85;
}

.si-msg-op-bar__count {
  font-family: var(--font-numeric);
  font-variant-numeric: tabular-nums;
  font-size: 0.8rem;
  color: var(--si-muted);
  text-align: right;
}

.si-msg-op-sample-dest {
  font-size: 0.82rem;
  color: var(--si-muted);
}

.si-msg-routing {
  margin-left: 0.35rem;
  font-size: 0.8rem;
  color: var(--si-muted);
}
</style>
