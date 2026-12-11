<template>
  <div class="si-page fade-in si-services-page">
    <SiPageHeader title="服务" icon="Monitor">
      <template #description>
        点进某个服务可查看 KPI、依赖、最近链路与 JVM 运行时曲线。
      </template>
      <SiFilterBar
        v-model:window="observationWindow"
        :show-service="false"
        :loading="loading"
        hours-id="services-hours"
        @window-change="onWindowChange"
        @refresh="load"
      />
    </SiPageHeader>

    <SiAlert v-if="loadError" tone="danger" class="si-services__alert">{{ loadError }}</SiAlert>
    <SiAlert v-else-if="rollupHint" tone="info" class="si-services__alert">{{ rollupHint }}</SiAlert>
    <SiLoading v-if="loading" text="正在加载服务列表…" />

    <template v-else>
      <SiEmpty v-if="rows.length === 0" :icon="Monitor">
        <p class="si-services__empty-text">{{ emptyInRangeShort(hours, '服务') }}</p>
        <p class="si-services__empty-hint">业务服务接入并上报后，会出现在此列表。</p>
        <el-button type="primary" plain size="small" @click="goAboutSetup">查看接入说明</el-button>
      </SiEmpty>

      <section v-else class="si-services__panel" aria-label="服务列表">
        <SiDataTable
          class="si-services__table"
          :rows="rows"
          :columns="columns"
          row-key="serviceName"
          clickable
          @row-click="goDetail"
        >
          <template #cell-service="{ row }">
            <span class="si-services__name">{{ row.serviceName }}</span>
          </template>
          <template #cell-presence="{ row }">
            <span
              :title="presenceTitle(row.presence, row.quietMinutes, row.staleThresholdMinutes)"
            >
              <SiStatusBadge :tone="presenceTone(row.presence)">
                {{ presenceLabel(row.presence) }}
              </SiStatusBadge>
            </span>
          </template>
          <template #cell-action="{ row }">
            <el-button type="primary" link size="small" @click.stop="goDetail(row)">详情</el-button>
            <el-button link size="small" @click.stop="goTraces(row.serviceName)">链路</el-button>
          </template>
        </SiDataTable>
      </section>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Monitor } from '@element-plus/icons-vue'
import { ApiService } from '../services/ApiService'
import SiAlert from '../components/SiAlert.vue'
import SiDataTable from '../components/SiDataTable.vue'
import SiEmpty from '../components/SiEmpty.vue'
import SiFilterBar from '../components/SiFilterBar.vue'
import SiLoading from '../components/SiLoading.vue'
import SiPageHeader from '../components/SiPageHeader.vue'
import SiStatusBadge from '../components/SiStatusBadge.vue'
import type { SiColumn } from '../components/siTable'
import { formatDuration } from '../utils/traceTimeline'
import { emptyInRangeShort, loadFailedMessage } from '../utils/timeRange'
import {
  mergeQuery,
  persistWindow,
  resolveEnv,
  resolveWindow,
  windowHours,
  windowQueryPatch,
  type ObservationWindow
} from '../utils/insightQuery'
import { presenceLabel, presenceTitle, presenceTone } from '../utils/servicePresence'

type ServiceRow = {
  serviceName: string
  spanCount: number
  errorCount: number
  errorRate: number
  avgMs: number
  p95Ms: number
  presence: string
  quietMinutes: number | null
  staleThresholdMinutes: number
  env: string
  rollup?: boolean
}

const route = useRoute()
const router = useRouter()

const observationWindow = ref<ObservationWindow>({ kind: 'rolling', hours: 24 })
const hours = computed(() => windowHours(observationWindow.value))
const loading = ref(true)
const loadError = ref('')
const rows = ref<ServiceRow[]>([])
const rollupHint = computed(() =>
  rows.value.some((row) => row.rollup)
    ? '这一页的次数、错误和 p95 来自分钟汇总，不是逐条链路。'
    : ''
)

const columns: SiColumn<ServiceRow>[] = [
  {
    key: 'service',
    label: '服务',
    cellClass: 'si-services__col-name',
    value: (row) => row.serviceName,
    title: (row) => row.serviceName
  },
  {
    key: 'env',
    label: '环境',
    cellClass: 'si-services__col-env',
    value: (row) => row.env || '—',
    title: (row) => row.env || '未上报环境'
  },
  {
    key: 'presence',
    label: '存活',
    cellClass: 'si-services__col-presence',
    value: (row) => presenceLabel(row.presence),
    title: (row) => presenceTitle(row.presence, row.quietMinutes, row.staleThresholdMinutes)
  },
  { key: 'spans', label: 'Span', value: (row) => row.spanCount },
  {
    key: 'errors',
    label: '错误',
    value: (row) => `${row.errorCount}（${row.errorRate.toFixed(1)}%）`,
    cellClass: (row) => (row.errorCount > 0 ? 'si-services__cell--danger' : undefined)
  },
  { key: 'avg', label: '平均', value: (row) => formatDuration(row.avgMs) },
  { key: 'p95', label: 'p95', value: (row) => formatDuration(row.p95Ms) },
  { key: 'action', label: '操作', cellClass: 'si-services__col-action' }
]

const syncQueryToRoute = () => {
  persistWindow(observationWindow.value)
  router.replace({
    path: route.path,
    query: mergeQuery(route.query, windowQueryPatch(observationWindow.value))
  })
}

const onWindowChange = () => {
  syncQueryToRoute()
  load()
}

const navWindowQuery = () =>
  mergeQuery(windowQueryPatch(observationWindow.value), { env: resolveEnv(route.query) || null })

const goDetail = (row: ServiceRow) => {
  const name = String(row.serviceName || '').trim()
  if (!name) return
  router.push({
    path: `/services/${encodeURIComponent(name)}`,
    query: navWindowQuery()
  })
}

const goTraces = (serviceName: string) => {
  const name = String(serviceName || '').trim()
  if (!name) return
  router.push({
    path: '/traces',
    query: mergeQuery(navWindowQuery(), { service: name })
  })
}

const goAboutSetup = () => {
  void router.push({ path: '/about', hash: '#setup' })
}

const emptyPresence = {
  presence: 'unknown',
  quietMinutes: null as number | null,
  staleThresholdMinutes: 5,
  env: ''
}

const load = async () => {
  loading.value = true
  loadError.value = ''
  try {
    const env = resolveEnv(route.query)
    const [latency, presenceRows] = await Promise.all([
      ApiService.getServiceLatency(observationWindow.value, 200, env),
      ApiService.getServicePresence()
    ])
    const presenceByName = new Map(
      presenceRows.map((row) => [
        row.serviceName,
        {
          presence: row.presence,
          quietMinutes: row.quietMinutes,
          staleThresholdMinutes: row.staleThresholdMinutes,
          env: String(row.env || '').trim()
        }
      ])
    )
    const mapped = latency
      .map((row) => {
        const serviceName = String(row.serviceName || '').trim()
        const presence = presenceByName.get(serviceName) || {
          presence: row.presence || 'unknown',
          quietMinutes: row.quietMinutes ?? null,
          staleThresholdMinutes: Number(row.staleThresholdMinutes || 5),
          env: ''
        }
        return {
          serviceName,
          spanCount: Number(row.spanCount || 0),
          errorCount: Number(row.errorCount || 0),
          errorRate: Number(row.errorRate || 0),
          avgMs: Number(row.avgMs || 0),
          p95Ms: Number(row.p95Ms || 0),
          ...presence,
          env: String(row.env || presence.env || '').trim(),
          rollup: Boolean(row.rollup)
        }
      })
      .filter((row) => row.serviceName)
      .sort((a, b) => b.spanCount - a.spanCount)

    if (mapped.length > 0) {
      rows.value = mapped
    } else if (env) {
      rows.value = []
    } else if (presenceRows.length > 0) {
      rows.value = presenceRows
        .slice()
        .sort((a, b) => a.serviceName.localeCompare(b.serviceName))
        .map((row) => ({
          serviceName: row.serviceName,
          spanCount: 0,
          errorCount: 0,
          errorRate: 0,
          avgMs: 0,
          p95Ms: 0,
          presence: row.presence,
          quietMinutes: row.quietMinutes,
          staleThresholdMinutes: row.staleThresholdMinutes,
          env: String(row.env || '').trim()
        }))
    } else {
      const names = await ApiService.getServiceNames(env)
      rows.value = names
        .map((n) => String(n || '').trim())
        .filter(Boolean)
        .sort((a, b) => a.localeCompare(b))
        .map((serviceName) => ({
          serviceName,
          spanCount: 0,
          errorCount: 0,
          errorRate: 0,
          avgMs: 0,
          p95Ms: 0,
          ...emptyPresence
        }))
    }
  } catch {
    loadError.value = loadFailedMessage('服务列表')
    rows.value = []
  } finally {
    loading.value = false
  }
}

watch(
  () => resolveEnv(route.query),
  () => {
    if (route.path !== '/services') return
    void load()
  }
)

onMounted(() => {
  observationWindow.value = resolveWindow(route.query, 24)
  persistWindow(observationWindow.value)
  const q = route.query
  const hasWindowInUrl =
    (typeof q.hours === 'string' && q.hours !== '') ||
    (typeof q.from === 'string' && q.from !== '' && typeof q.to === 'string' && q.to !== '')
  if (!hasWindowInUrl) {
    syncQueryToRoute()
  }
  load()
})
</script>

<style scoped>
.si-services__alert {
  margin-bottom: 0.75rem;
}

.si-services__empty-text {
  margin: 0 0 0.35rem;
  font-size: 0.92rem;
  color: var(--si-ink);
}

.si-services__col-env {
  width: 8rem;
  white-space: nowrap;
}

.si-services__col-presence {
  width: 5.5rem;
}

.si-services__empty-hint {
  margin: 0 0 0.85rem;
  font-size: 0.82rem;
  color: var(--si-muted);
}

.si-services__panel {
  border: 1px solid var(--card-border);
  border-radius: 12px;
  background: var(--card-bg);
  padding: 0.35rem 0.5rem 0.65rem;
}

.si-services__name {
  font-weight: 650;
  color: var(--si-ink);
}

.si-services__cell--danger {
  color: var(--danger-color);
  font-weight: 600;
}

.si-services__col-action {
  white-space: nowrap;
}
</style>
