<template>
  <div class="si-page fade-in si-alerts-page">
    <SiPageHeader title="告警历史" icon="Bell">
      <template #description>
        最近触发、恢复、升级与冷却结束记录（进程内保留，重启后清空）。同一条告警在恢复前反复触发时只累加次数，恢复后再记新的一行。可按服务、时间窗与事件类型筛选；地址栏可分享。
      </template>
      <SiFilterBar
        v-model:service="selectedService"
        v-model:window="observationWindow"
        :services="serviceNames"
        :loading="loading"
        service-id="alert-filter-service"
        hours-id="alert-filter-hours"
        @service-change="onFilterChange"
        @window-change="onFilterChange"
        @refresh="load"
      >
        <template #leading>
          <label class="visually-hidden" for="alert-filter-event">事件类型</label>
          <el-select
            id="alert-filter-event"
            v-model="eventFilter"
            class="si-alerts__event-select"
            size="small"
            aria-label="事件类型"
            @change="onFilterChange"
          >
            <el-option label="全部事件" value="all" />
            <el-option label="触发" value="fire" />
            <el-option label="恢复" value="recover" />
            <el-option label="升级" value="escalate" />
            <el-option label="冷却结束" value="cooldown_end" />
          </el-select>
        </template>
        <el-button size="small" @click="goSettings">告警设置</el-button>
      </SiFilterBar>
    </SiPageHeader>

    <SiAlert v-if="loadError" tone="danger" class="si-alerts__alert">{{ loadError }}</SiAlert>
    <SiLoading v-if="loading" text="正在加载告警历史…" />

    <template v-else>
      <SiEmpty v-if="rows.length === 0" :icon="Bell">
        <p class="si-alerts__empty-text">{{ emptyTitle }}</p>
        <p class="si-alerts__empty-hint">{{ emptyHint }}</p>
        <el-button v-if="hasActiveFilters" size="small" @click="resetFilters">重置筛选</el-button>
        <el-button v-else type="primary" plain size="small" @click="goSettings">去设置告警</el-button>
      </SiEmpty>

      <section v-else class="si-alerts__panel" aria-label="告警历史">
        <SiDataTable
          class="si-alerts__table"
          :rows="rows"
          :columns="columns"
          row-key="id"
          clickable
          @row-click="goPrimary"
        >
          <template #cell-event="{ row }">
            <SiStatusBadge :tone="eventTone(row.event)">{{ eventLabel(row.event) }}</SiStatusBadge>
          </template>
          <template #cell-service="{ row }">
            <span class="si-alerts__svc">{{ row.serviceName || '—' }}</span>
          </template>
          <template #cell-links="{ row }">
            <div class="si-alerts__links" @click.stop>
              <el-button
                v-if="isErrorMetric(row.metric)"
                link
                type="primary"
                size="small"
                @click="goTraces(row)"
              >
                错误链路
              </el-button>
              <el-button link type="primary" size="small" @click="goService(row)">
                服务详情
              </el-button>
            </div>
          </template>
        </SiDataTable>
      </section>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Bell } from '@element-plus/icons-vue'
import { ApiService } from '../services/ApiService'
import SiAlert from '../components/SiAlert.vue'
import SiDataTable from '../components/SiDataTable.vue'
import SiEmpty from '../components/SiEmpty.vue'
import SiFilterBar from '../components/SiFilterBar.vue'
import SiLoading from '../components/SiLoading.vue'
import SiPageHeader from '../components/SiPageHeader.vue'
import SiStatusBadge from '../components/SiStatusBadge.vue'
import type { SiColumn } from '../components/siTable'
import {
  mergeQuery,
  persistService,
  persistWindow,
  resolveService,
  resolveWindow,
  windowQueryPatch,
  type ObservationWindow
} from '../utils/insightQuery'
import { loadFailedMessage } from '../utils/timeRange'

type AlertHistoryRow = {
  id: string
  event: string
  serviceName: string
  metric: string
  value: number | null
  threshold: number | null
  at: string
  atEpochMs: number
  durationMinutes: number | null
  fireCount: number | null
  firstAtEpochMs: number | null
  delivered: boolean
  windowMinutes?: number | null
  hours?: number | null
  tracesPath?: string | null
  servicePath?: string | null
}

type EventFilter = 'all' | 'fire' | 'recover' | 'escalate' | 'cooldown_end'

const route = useRoute()
const router = useRouter()
const loading = ref(true)
const loadError = ref('')
const rows = ref<AlertHistoryRow[]>([])
const serviceNames = ref<string[]>([])
const selectedService = ref('')
const observationWindow = ref<ObservationWindow>({ kind: 'rolling', hours: 24 })
const eventFilter = ref<EventFilter>('all')
let syncingFromRoute = false

const hasActiveFilters = computed(() => {
  if (selectedService.value.trim()) return true
  if (eventFilter.value !== 'all') return true
  if (observationWindow.value.kind === 'absolute') return true
  return observationWindow.value.kind === 'rolling' && observationWindow.value.hours !== 24
})

const emptyTitle = computed(() => (hasActiveFilters.value ? '没有匹配的告警记录' : '暂无告警历史'))

const emptyHint = computed(() =>
  hasActiveFilters.value
    ? '可放宽服务、事件类型或时间范围后再试。'
    : '开启告警并触发阈值后，推送成功与恢复事件会出现在此。'
)

const eventLabel = (event: string) => {
  switch (String(event || '').toLowerCase()) {
    case 'fire':
      return '触发'
    case 'recover':
      return '恢复'
    case 'escalate':
      return '升级'
    case 'cooldown_end':
      return '冷却结束'
    default:
      return event || '—'
  }
}

const eventTone = (event: string): 'danger' | 'success' | 'warn' | 'neutral' => {
  switch (String(event || '').toLowerCase()) {
    case 'fire':
      return 'danger'
    case 'recover':
      return 'success'
    case 'escalate':
      return 'warn'
    case 'cooldown_end':
      return 'neutral'
    default:
      return 'neutral'
  }
}

const isErrorMetric = (metric: string) => {
  const m = String(metric || '').trim().toLowerCase()
  return m === 'error_rate' || m === 'error_count'
}

const formatWhen = (row: AlertHistoryRow) => {
  if (row.atEpochMs > 0) {
    try {
      return new Date(row.atEpochMs).toLocaleString()
    } catch {
      /* fall through */
    }
  }
  return row.at || '—'
}

const formatValue = (row: AlertHistoryRow) => {
  if (row.value == null) return '—'
  const v = Number(row.value)
  if (!Number.isFinite(v)) return '—'
  return Number.isInteger(v) ? String(v) : v.toFixed(2)
}

const fireCountOf = (row: AlertHistoryRow) => {
  const n = Number(row.fireCount)
  return Number.isFinite(n) && n >= 1 ? Math.floor(n) : 1
}

const hoursOf = (row: AlertHistoryRow) => {
  const h = Number(row.hours)
  if (Number.isFinite(h) && h >= 1) return Math.floor(h)
  const wm = Number(row.windowMinutes)
  if (Number.isFinite(wm) && wm > 0) return Math.max(1, Math.ceil(wm / 60))
  return 1
}

const columns: SiColumn<AlertHistoryRow>[] = [
  {
    key: 'event',
    label: '事件',
    cellClass: 'si-alerts__col-event',
    value: (row) => eventLabel(row.event)
  },
  {
    key: 'service',
    label: '服务',
    value: (row) => row.serviceName,
    title: (row) => row.serviceName
  },
  { key: 'metric', label: '指标', value: (row) => row.metric || '—' },
  { key: 'value', label: '值', value: (row) => formatValue(row) },
  {
    key: 'threshold',
    label: '阈值',
    value: (row) => (row.threshold == null ? '—' : String(row.threshold))
  },
  {
    key: 'duration',
    label: '持续',
    value: (row) =>
      row.durationMinutes == null ? '—' : `${Math.floor(row.durationMinutes)} 分`
  },
  {
    key: 'count',
    label: '次数',
    value: (row) => (String(row.event || '').toLowerCase() === 'fire' ? String(fireCountOf(row)) : '—'),
    title: (row) => {
      if (String(row.event || '').toLowerCase() !== 'fire' || fireCountOf(row) <= 1) return undefined
      const first = row.firstAtEpochMs && row.firstAtEpochMs > 0
        ? new Date(row.firstAtEpochMs).toLocaleString()
        : ''
        return first ? `首次 ${first}` : `已触发 ${fireCountOf(row)} 次`
    }
  },
  {
    key: 'when',
    label: '时间',
    value: (row) => formatWhen(row),
    title: (row) => (fireCountOf(row) > 1 ? '最近一次触发' : undefined)
  },
  { key: 'links', label: '深链', cellClass: 'si-alerts__col-links' }
]

const goSettings = () => {
  void router.push({ path: '/settings', query: { section: 'alert' } })
}

const pushPathOrRoute = (path: string | null | undefined, fallback: () => void) => {
  const p = String(path || '').trim()
  if (p.startsWith('/')) {
    void router.push(p)
    return
  }
  fallback()
}

const goTraces = (row: AlertHistoryRow) => {
  const name = String(row.serviceName || '').trim()
  if (!name) return
  pushPathOrRoute(row.tracesPath, () => {
    void router.push({
      path: '/traces',
      query: {
        service: name,
        status: 'error',
        hours: String(hoursOf(row))
      }
    })
  })
}

const goService = (row: AlertHistoryRow) => {
  const name = String(row.serviceName || '').trim()
  if (!name) return
  pushPathOrRoute(row.servicePath, () => {
    void router.push({
      path: `/services/${encodeURIComponent(name)}`,
      query: { hours: String(hoursOf(row)) }
    })
  })
}

const goPrimary = (row: AlertHistoryRow) => {
  if (isErrorMetric(row.metric)) {
    goTraces(row)
    return
  }
  goService(row)
}

const buildShareQuery = () =>
  mergeQuery({}, {
    ...windowQueryPatch(observationWindow.value),
    service: selectedService.value || null,
    event: eventFilter.value !== 'all' ? eventFilter.value : null
  })

const syncQueryToRoute = () => {
  persistWindow(observationWindow.value)
  persistService(selectedService.value)
  void router.replace({
    path: '/alerts',
    query: buildShareQuery()
  })
}

const applyRouteQuery = () => {
  syncingFromRoute = true
  const q = route.query
  observationWindow.value = resolveWindow(q, 24)
  selectedService.value = 'service' in q
    ? (typeof q.service === 'string' ? q.service : '')
    : resolveService(q)
  const eventRaw = typeof q.event === 'string' ? q.event.trim().toLowerCase() : ''
  if (
    eventRaw === 'fire'
    || eventRaw === 'recover'
    || eventRaw === 'escalate'
    || eventRaw === 'cooldown_end'
  ) {
    eventFilter.value = eventRaw
  } else {
    eventFilter.value = 'all'
  }
  persistWindow(observationWindow.value)
  persistService(selectedService.value)
  syncingFromRoute = false
}

const load = async () => {
  loading.value = true
  loadError.value = ''
  try {
    const [history, services] = await Promise.all([
      ApiService.getAlertHistory({
        limit: 100,
        service: selectedService.value || undefined,
        event: eventFilter.value,
        window: observationWindow.value
      }),
      ApiService.getServiceNames()
    ])
    rows.value = history
    serviceNames.value = Array.isArray(services) ? services.filter(Boolean) : []
  } catch {
    loadError.value = loadFailedMessage('告警历史')
    rows.value = []
  } finally {
    loading.value = false
  }
}

const onFilterChange = async () => {
  if (!syncingFromRoute) syncQueryToRoute()
  await load()
}

const resetFilters = async () => {
  selectedService.value = ''
  eventFilter.value = 'all'
  observationWindow.value = { kind: 'rolling', hours: 24 }
  await onFilterChange()
}

onMounted(async () => {
  applyRouteQuery()
  await load()
})

watch(
  () => route.query,
  async () => {
    if (route.path !== '/alerts') return
    applyRouteQuery()
    await load()
  }
)
</script>

<style scoped>
.si-alerts__event-select {
  width: auto;
  min-width: 7rem;
}

.si-alerts__event-select :deep(.el-select__wrapper) {
  min-width: 7rem;
}

.si-alerts__alert {
  margin-bottom: 0.75rem;
}

.si-alerts__empty-text {
  margin: 0 0 0.35rem;
  font-size: 0.92rem;
  color: var(--si-ink);
}

.si-alerts__empty-hint {
  margin: 0 0 0.75rem;
  font-size: 0.82rem;
  color: var(--si-muted);
}

.si-alerts__panel {
  min-width: 0;
}

.si-alerts__col-event {
  width: 5.5rem;
}

.si-alerts__col-links {
  min-width: 9rem;
}

.si-alerts__svc {
  font-weight: 600;
}

.si-alerts__links {
  display: inline-flex;
  flex-wrap: wrap;
  gap: 0.15rem 0.35rem;
  align-items: center;
}
</style>
