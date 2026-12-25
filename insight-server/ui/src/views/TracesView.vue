<template>
  <div class="si-page fade-in">
    <SiPageHeader title="链路追踪" icon="List">
      <div class="si-page__toolbar">
        <el-button
          size="small"
          :disabled="shareCopying"
          title="复制含当前筛选与时间窗的链接，他人打开后条件一致"
          @click="copyShareLink"
        >
          <el-icon class="me-1"><Link /></el-icon>
          复制分享链接
        </el-button>
        <el-button
          size="small"
          :loading="exporting"
          :disabled="loading || exporting"
          title="按当前筛选下载 CSV"
          @click="exportCsv"
        >
          <el-icon v-if="!exporting" class="me-1"><Download /></el-icon>
          导出 CSV
        </el-button>
        <el-tag type="info" effect="plain" size="small" round>
          <el-icon class="me-1"><Clock /></el-icon>{{ currentTime }}
        </el-tag>
      </div>
    </SiPageHeader>

    <SiFilterBar
      layout="fields"
      :show-refresh="false"
      v-model:service="selectedService"
      v-model:window="observationWindow"
      :services="services"
      :loading="loading"
      service-id="service-select"
      hours-id="hours-select"
      service-label="服务"
      all-services-label="全部"
      @service-change="onFilterChange"
      @window-change="onFilterChange"
    >
      <template #fields>
        <div class="si-filter-bar__field">
          <label for="status-select" class="si-filter-bar__label">状态</label>
          <el-select
            id="status-select"
            v-model="statusFilter"
            class="si-filter-bar__select"
            @change="onFilterChange"
          >
            <el-option label="全部" value="all" />
            <el-option label="仅异常" value="error" />
            <el-option label="仅成功" value="ok" />
          </el-select>
        </div>
        <div class="si-filter-bar__field">
          <label for="min-dur-select" class="si-filter-bar__label">最慢起</label>
          <el-select
            id="min-dur-select"
            v-model="minDurationMs"
            class="si-filter-bar__select"
            @change="onFilterChange"
          >
            <el-option label="不限" :value="0" />
            <el-option label="≥100ms" :value="100" />
            <el-option label="≥500ms" :value="500" />
            <el-option label="≥1s" :value="1000" />
            <el-option label="≥3s" :value="3000" />
          </el-select>
        </div>
        <div class="si-filter-bar__field">
          <label for="path-prefix-input" class="si-filter-bar__label">路径前缀</label>
          <el-input
            id="path-prefix-input"
            v-model="pathPrefix"
            clearable
            placeholder="留空不限，例 /order"
            @keyup.enter="onFilterChange"
            @change="onFilterChange"
          />
        </div>
        <div class="si-filter-bar__field si-filter-bar__field--narrow">
          <label for="limit-select" class="si-filter-bar__label">数量</label>
          <el-select
            id="limit-select"
            v-model="limit"
            class="si-filter-bar__select"
            @change="onFilterChange"
          >
            <el-option :value="50" label="50" />
            <el-option :value="100" label="100" />
            <el-option :value="200" label="200" />
            <el-option :value="500" label="500" />
            <el-option :value="1000" label="1000" />
            <el-option :value="2000" label="2000" />
          </el-select>
        </div>
        <div class="si-filter-bar__field si-filter-bar__field--search">
          <label for="q-input" class="si-filter-bar__label">搜索</label>
          <div class="si-filter-bar__search-group">
            <el-input
              id="q-input"
              v-model="query"
              clearable
              placeholder="Trace ID / 服务 / 操作名"
              @keyup.enter="onFilterChange"
            />
            <el-button type="primary" :disabled="loading" title="搜索" aria-label="搜索" @click="onFilterChange">
              <el-icon><Search /></el-icon>
            </el-button>
            <el-button :disabled="loading" title="重置" aria-label="重置筛选" @click="resetFilters">
              <el-icon><Refresh /></el-icon>
            </el-button>
          </div>
        </div>
        <div class="si-filter-bar__field si-filter-bar__field--saved">
          <label for="saved-filter-select" class="si-filter-bar__label">已存筛选</label>
          <div class="si-saved-filters">
            <el-select
              id="saved-filter-select"
              v-model="selectedSavedFilterId"
              clearable
              placeholder="选择后恢复"
              :disabled="savedFiltersLoading"
              @change="onSavedFilterSelect"
            >
              <el-option
                v-for="item in savedFilters"
                :key="item.id"
                :label="item.name"
                :value="item.id"
              />
            </el-select>
            <el-button
              size="small"
              :disabled="!canWriteSavedFilters || savedFiltersSaving"
              :title="canWriteSavedFilters ? '保存当前服务、状态、耗时和路径' : '只读账号不能保存筛选'"
              @click="saveCurrentFilter"
            >
              保存筛选
            </el-button>
            <el-button
              size="small"
              :disabled="!canWriteSavedFilters || !selectedSavedFilterId || savedFiltersSaving"
              title="删除当前选中的已存筛选"
              @click="deleteSelectedSavedFilter"
            >
              删除
            </el-button>
          </div>
        </div>
      </template>
    </SiFilterBar>

    <SiAlert v-if="copyHint" tone="success" class="si-copy-hint">
      {{ copyHint }}
    </SiAlert>
    <SiAlert v-if="loadError" tone="danger" class="si-trace-alert">{{ loadError }}</SiAlert>

    <SiLoading v-if="loading" text="正在加载链路数据..." />

    <el-card v-else class="si-table-panel" shadow="never">
        <div class="si-trace-list-bar">
          <div class="si-trace-list-bar__title">
            <h5 class="si-trace-list-bar__heading">最近请求</h5>
            <SiStatusBadge tone="neutral" effect="plain">{{ traces.length }} 条</SiStatusBadge>
          </div>
          <div class="si-trace-list-bar__actions">
            <el-button
              type="primary"
              plain
              size="small"
              :disabled="selectedIds.length !== 2"
              :title="selectedIds.length === 2 ? '对比已选两条 Trace' : '请勾选恰好两条 Trace'"
              @click="goCompare"
            >
              <el-icon class="me-1"><Grid /></el-icon>对比 ({{ selectedIds.length }}/2)
            </el-button>
            <el-button
              v-if="selectedIds.length"
              size="small"
              @click="clearSelection"
            >
              清除选择
            </el-button>
            <el-popover
              placement="bottom-end"
              :width="220"
              trigger="click"
              :disabled="columnsLoading"
            >
              <template #reference>
                <el-button
                  size="small"
                  :loading="columnsLoading || columnsSaving"
                  title="选择要显示的列，选择会记住"
                >
                  <el-icon class="me-1"><Operation /></el-icon>
                  列显示
                </el-button>
              </template>
              <div class="si-trace-cols">
                <p class="si-trace-cols__hint">勾选后写入本机设置，刷新仍在</p>
                <label
                  v-for="opt in toggleableColumnOptions"
                  :key="opt.key"
                  class="si-trace-cols__item"
                >
                  <el-checkbox
                    :model-value="visibleColumnKeys.includes(opt.key)"
                    :disabled="columnsSaving"
                    @change="(checked) => onColumnToggle(opt.key, !!checked)"
                  >
                    {{ opt.label }}
                  </el-checkbox>
                </label>
              </div>
            </el-popover>
            <label class="si-auto-refresh">
              <el-checkbox v-model="autoRefresh">自动刷新</el-checkbox>
            </label>
            <el-button type="primary" size="small" :loading="loading" @click="loadData">
              <el-icon v-if="!loading" class="me-1"><Refresh /></el-icon>
              刷新
            </el-button>
          </div>
        </div>
        <SiDataTable
          :rows="traces"
          :columns="visibleTraceColumns"
          :row-key="traceRowKey"
          clickable
          virtual
          :estimated-row-height="46"
          :row-class="traceRowClass"
          :row-style="traceRowStyle"
          @row-click="onTraceRowClick"
        >
          <template #cell-check="{ row }">
            <el-checkbox
              :model-value="isSelected(row.traceId)"
              :disabled="!isSelected(row.traceId) && selectedIds.length >= 2"
              :aria-label="`选择 ${row.traceId}`"
              @change="toggleSelect(row.traceId)"
              @click.stop
            />
          </template>
          <template #cell-operation="{ row }">
            <div class="si-trace-op__inner">
              <span class="si-http-method" :data-method="traceMethod(row)">{{ traceMethod(row) || 'REQ' }}</span>
              <span class="si-trace-path" :title="tracePath(row)">{{ tracePath(row) }}</span>
              <span v-if="row.serviceCount > 1" class="si-trace-extra">{{ row.serviceCount }} 个服务</span>
            </div>
          </template>
          <template #cell-duration="{ row }">
            <span class="si-dur" aria-hidden="false">
              <span class="si-dur__track">
                <i class="si-dur__bar" :style="{ width: durationShare(row) + '%' }"></i>
              </span>
              <em class="si-dur__val" :class="durationClass(row.durationMs)">{{ formatDuration(Number(row.durationMs) || 0) }}</em>
            </span>
          </template>
          <template #cell-status="{ row }">
            <SiStatusBadge :tone="traceFailed(row) ? 'danger' : 'success'">
              {{ traceFailed(row) ? '失败' : '成功' }}
            </SiStatusBadge>
          </template>
          <template #cell-act="{ row }">
            <el-button size="small" title="复制 Trace ID" aria-label="复制 Trace ID" @click="copyTraceId(row.traceId)">
              <el-icon><CopyDocument /></el-icon>
            </el-button>
          </template>
          <template #empty>
            <SiEmpty :icon="InfoFilled">
              <p>{{ emptyNoMatchMessage(hours) }}</p>
              <p class="si-trace-empty-hint">{{ EMPTY_HINT_RELAX }}</p>
            </SiEmpty>
          </template>
        </SiDataTable>
    </el-card>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, onMounted, onUnmounted, watch } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { Download, Clock, Search, Refresh, Grid, CopyDocument, InfoFilled, Link, Operation } from '@element-plus/icons-vue'
import { ElMessageBox } from 'element-plus'
import { ApiService } from '../services/ApiService'
import { isViewer } from '../services/AuthService'
import SiAlert from '../components/SiAlert.vue'
import SiDataTable from '../components/SiDataTable.vue'
import SiEmpty from '../components/SiEmpty.vue'
import SiFilterBar from '../components/SiFilterBar.vue'
import SiLoading from '../components/SiLoading.vue'
import SiPageHeader from '../components/SiPageHeader.vue'
import SiStatusBadge from '../components/SiStatusBadge.vue'
import type { SiColumn } from '../components/siTable'
import { formatDuration } from '../utils/traceTimeline'
import {
  emptyNoMatchMessage,
  EMPTY_HINT_RELAX,
  loadFailedMessage
} from '../utils/timeRange'
import {
  mergeQuery,
  persistWindow,
  persistService,
  resolveWindow,
  resolveEnv,
  resolveService,
  windowHours,
  windowQueryPatch,
  type ObservationWindow
} from '../utils/insightQuery'

const router = useRouter()
const route = useRoute()

const loading = ref(true)
const currentTime = ref('')
const services = ref<string[]>([])
const traces = ref<any[]>([])
const selectedService = ref('')
const observationWindow = ref<ObservationWindow>({ kind: 'rolling', hours: 24 })
const hours = computed(() => windowHours(observationWindow.value))
const limit = ref(50)
const statusFilter = ref('all')
const minDurationMs = ref(0)
const pathPrefix = ref('')
const query = ref('')
const copyHint = ref('')
const loadError = ref('')
const autoRefresh = ref(false)
const exporting = ref(false)
const shareCopying = ref(false)
/** 最多选 2 条 Trace 用于对比 */
const selectedIds = ref<string[]>([])

const DEFAULT_TRACE_COLUMNS = ['check', 'operation', 'duration', 'status', 'service', 'time', 'act'] as const
const REQUIRED_TRACE_COLUMNS = new Set(['check', 'operation', 'act'])
const toggleableColumnOptions = [
  { key: 'duration', label: '耗时' },
  { key: 'status', label: '状态' },
  { key: 'service', label: '服务' },
  { key: 'time', label: '时间' }
] as const

const visibleColumnKeys = ref<string[]>([...DEFAULT_TRACE_COLUMNS])
const columnsLoading = ref(false)
const columnsSaving = ref(false)

type SavedTraceFilter = {
  id: string
  name: string
  service: string
  status: string
  minDurationMs: number
  pathPrefix: string
}

const savedFilters = ref<SavedTraceFilter[]>([])
const selectedSavedFilterId = ref('')
const lastAppliedSavedFilterId = ref('')
const savedFiltersLoading = ref(false)
const savedFiltersSaving = ref(false)
const canWriteSavedFilters = computed(() => !isViewer())

let timeInterval: number | null = null
let copyTimer: number | null = null
let refreshTimer: number | null = null
let syncingFromRoute = false
let applyingSavedFilter = false
let syncingSavedFilterSelect = false

const formatTime = (timestamp: number) => {
  if (!timestamp) return '-'
  return new Date(timestamp).toLocaleString('zh-CN')
}

const durationClass = (ms: number) => {
  const n = Number(ms) || 0
  if (n > 1000) return 'si-trace-dur--danger si-trace-dur--bold'
  if (n > 500) return 'si-trace-dur--warning'
  return ''
}

const traceFailed = (trace: any) => !!(trace?.hasError || trace?.statusCode === 'ERROR')

const traceMethod = (trace: any) => {
  const op = String(trace?.operationName || '')
  const matched = /^(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\b/i.exec(op)
  return matched ? matched[1].toUpperCase() : ''
}

const tracePath = (trace: any) => {
  const op = String(trace?.operationName || trace?.traceId || '—')
  return op.replace(/^(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\s+/i, '')
}

const durationShare = (trace: any) => {
  const max = traces.value.reduce((n, item) => Math.max(n, Number(item?.durationMs) || 0), 0)
  if (max <= 0) return 8
  return Math.max(8, Math.round(((Number(trace?.durationMs) || 0) / max) * 100))
}

const isSelected = (traceId: string) => selectedIds.value.includes(String(traceId || ''))

const toggleSelect = (traceId: string) => {
  const id = String(traceId || '').trim()
  if (!id) return
  const idx = selectedIds.value.indexOf(id)
  if (idx >= 0) {
    selectedIds.value = selectedIds.value.filter((x) => x !== id)
    return
  }
  if (selectedIds.value.length >= 2) return
  selectedIds.value = [...selectedIds.value, id]
}

const clearSelection = () => {
  selectedIds.value = []
}

const goCompare = () => {
  if (selectedIds.value.length !== 2) return
  const [a, b] = selectedIds.value
  router.push({
    path: '/traces/compare',
    query: mergeQuery(windowQueryPatch(observationWindow.value), { a, b })
  })
}

const exportCsv = async () => {
  if (exporting.value) return
  exporting.value = true
  copyHint.value = ''
  try {
    await ApiService.exportFile(
      '/export/traces',
      {
        hours: hours.value,
        service: selectedService.value || undefined,
        status: statusFilter.value || 'all',
        format: 'csv'
      },
      'traces.csv'
    )
    copyHint.value = '已开始下载链路 CSV'
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => {
      copyHint.value = ''
    }, 3000)
  } catch (error) {
    console.error('导出链路 CSV 失败:', error)
    copyHint.value = '导出 CSV 失败'
  } finally {
    exporting.value = false
  }
}

const updateCurrentTime = () => {
  currentTime.value = new Date().toTimeString().split(' ')[0]
}

/** 当前筛选 + 时间窗写入 query（不含对比等无关键） */
const buildShareQuery = () =>
  mergeQuery({}, {
    ...windowQueryPatch(observationWindow.value),
    service: selectedService.value || null,
    status: statusFilter.value !== 'all' ? statusFilter.value : null,
    minDurationMs: minDurationMs.value > 0 ? String(minDurationMs.value) : null,
    pathPrefix: pathPrefix.value.trim() || null,
    limit: limit.value !== 50 ? String(limit.value) : null,
    q: query.value.trim() || null,
    env: resolveEnv(route.query) || null
  })

/**
 * 可分享的绝对链接（筛选与时间窗与当前页一致）。
 */
const buildShareUrl = () => {
  const q = buildShareQuery()
  const url = new URL(window.location.href)
  url.pathname = '/traces'
  url.hash = ''
  const qs = new URLSearchParams(q).toString()
  url.search = qs ? `?${qs}` : ''
  return url.toString()
}

const syncQueryToRoute = () => {
  persistWindow(observationWindow.value)
  persistService(selectedService.value)
  router.replace({
    path: '/traces',
    query: buildShareQuery()
  })
}

/**
 * 复制分享链接：先同步地址栏，再写入剪贴板。
 */
const copyShareLink = async () => {
  if (shareCopying.value) return
  shareCopying.value = true
  copyHint.value = ''
  try {
    syncQueryToRoute()
    const shareUrl = buildShareUrl()
    await navigator.clipboard.writeText(shareUrl)
    copyHint.value = '已复制分享链接（含当前筛选与时间窗）'
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => {
      copyHint.value = ''
    }, 2800)
  } catch (err) {
    console.error('复制分享链接失败:', err)
    copyHint.value = '复制失败，请手动从地址栏复制'
  } finally {
    shareCopying.value = false
  }
}

const applyRouteQuery = () => {
  syncingFromRoute = true
  const q = route.query
  observationWindow.value = resolveWindow(q, 24)
  // URL 显式带 service（含空）时以 URL 为准；否则用 session 记忆（侧栏跨页）
  selectedService.value = 'service' in q
    ? (typeof q.service === 'string' ? q.service : '')
    : resolveService(q)
  limit.value = Number(q.limit) > 0 ? Number(q.limit) : 50
  minDurationMs.value = Number(q.minDurationMs) > 0 ? Number(q.minDurationMs) : 0
  if (typeof q.status === 'string' && (q.status === 'error' || q.status === 'ok' || q.status === 'all')) {
    statusFilter.value = q.status
  } else {
    statusFilter.value = 'all'
  }
  pathPrefix.value = typeof q.pathPrefix === 'string' ? q.pathPrefix : ''
  query.value = typeof q.q === 'string' ? q.q : ''
  persistWindow(observationWindow.value)
  persistService(selectedService.value)
  syncingFromRoute = false
}

const loadData = async () => {
  try {
    loading.value = true
    loadError.value = ''
    const traceWindow =
      observationWindow.value.kind === 'rolling' && observationWindow.value.hours === 0
        ? ({ kind: 'rolling', hours: 168 } as ObservationWindow)
        : observationWindow.value
    traces.value = await ApiService.getRecentTraces({
      window: traceWindow,
      limit: limit.value,
      service: selectedService.value || undefined,
      status: statusFilter.value,
      q: query.value,
      minDurationMs: minDurationMs.value,
      pathPrefix: pathPrefix.value,
      env: resolveEnv(route.query)
    })
  } catch (error) {
    console.error('加载链路数据失败:', error)
    traces.value = []
    loadError.value = loadFailedMessage('链路列表')
  } finally {
    loading.value = false
  }
}

const onFilterChange = async () => {
  if (!syncingFromRoute) syncQueryToRoute()
  if (!applyingSavedFilter) {
    await clearLastAppliedIfManualChange()
  }
  await loadData()
}

const routeHasExplicitTraceFilters = () => {
  const q = route.query
  return 'status' in q || 'minDurationMs' in q || 'pathPrefix' in q || 'q' in q
}

const persistSavedFilters = async (next: SavedTraceFilter[], lastAppliedId: string) => {
  if (!canWriteSavedFilters.value) return
  savedFiltersSaving.value = true
  try {
    const saved = await ApiService.saveTraceSavedFilters(next, lastAppliedId)
    savedFilters.value = saved.filters
    lastAppliedSavedFilterId.value = saved.lastAppliedId
  } finally {
    savedFiltersSaving.value = false
  }
}

const loadSavedFilters = async () => {
  savedFiltersLoading.value = true
  try {
    const res = await ApiService.getTraceSavedFilters()
    savedFilters.value = res.filters
    lastAppliedSavedFilterId.value = res.lastAppliedId
  } catch (error) {
    console.error('加载已存筛选失败:', error)
    savedFilters.value = []
    lastAppliedSavedFilterId.value = ''
  } finally {
    savedFiltersLoading.value = false
  }
}

const currentMatchesSavedFilter = (item: SavedTraceFilter) =>
  (selectedService.value || '') === (item.service || '') &&
  statusFilter.value === (item.status || 'all') &&
  minDurationMs.value === (item.minDurationMs || 0) &&
  pathPrefix.value.trim() === (item.pathPrefix || '').trim()

const applySavedFilter = async (item: SavedTraceFilter, persistLast: boolean) => {
  applyingSavedFilter = true
  syncingSavedFilterSelect = true
  selectedService.value = item.service || ''
  statusFilter.value = item.status === 'error' || item.status === 'ok' ? item.status : 'all'
  minDurationMs.value = item.minDurationMs > 0 ? item.minDurationMs : 0
  pathPrefix.value = item.pathPrefix || ''
  selectedSavedFilterId.value = item.id
  lastAppliedSavedFilterId.value = item.id
  syncingSavedFilterSelect = false
  try {
    if (persistLast) {
      await persistSavedFilters(savedFilters.value, item.id)
    }
    await onFilterChange()
  } finally {
    applyingSavedFilter = false
  }
}

const maybeRestoreLastSavedFilter = async () => {
  if (routeHasExplicitTraceFilters()) {
    const matched = savedFilters.value.find((item) => currentMatchesSavedFilter(item))
    if (matched) {
      syncingSavedFilterSelect = true
      selectedSavedFilterId.value = matched.id
      syncingSavedFilterSelect = false
    }
    return false
  }
  const last = savedFilters.value.find((item) => item.id === lastAppliedSavedFilterId.value)
  if (!last) return false
  await applySavedFilter(last, false)
  return true
}

const onSavedFilterSelect = async (id: string) => {
  if (syncingSavedFilterSelect) return
  if (!id) {
    selectedSavedFilterId.value = ''
    return
  }
  const item = savedFilters.value.find((row) => row.id === id)
  if (!item) return
  await applySavedFilter(item, true)
}

const defaultSavedFilterName = () => {
  const parts: string[] = []
  if (selectedService.value) parts.push(selectedService.value)
  if (statusFilter.value === 'error') parts.push('仅异常')
  else if (statusFilter.value === 'ok') parts.push('仅成功')
  if (minDurationMs.value >= 1000) parts.push(`≥${minDurationMs.value / 1000}s`)
  else if (minDurationMs.value > 0) parts.push(`≥${minDurationMs.value}ms`)
  if (pathPrefix.value.trim()) parts.push(pathPrefix.value.trim())
  return parts.join(' · ') || '当前筛选'
}

const saveCurrentFilter = async () => {
  if (!canWriteSavedFilters.value || savedFiltersSaving.value) return
  try {
    const { value } = await ElMessageBox.prompt('给这组筛选起个名字，之后可以一键恢复。', '保存筛选', {
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputValue: defaultSavedFilterName(),
      inputPattern: /\S+/,
      inputErrorMessage: '名称不能为空'
    })
    const name = String(value || '').trim()
    if (!name) return
    const next: SavedTraceFilter = {
      id: crypto.randomUUID().replace(/-/g, ''),
      name,
      service: selectedService.value || '',
      status: statusFilter.value || 'all',
      minDurationMs: minDurationMs.value || 0,
      pathPrefix: pathPrefix.value.trim()
    }
    const list = [...savedFilters.value.filter((item) => item.name !== name), next]
    await persistSavedFilters(list, next.id)
    syncingSavedFilterSelect = true
    selectedSavedFilterId.value = next.id
    syncingSavedFilterSelect = false
    copyHint.value = `已保存筛选「${name}」`
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => {
      copyHint.value = ''
    }, 2800)
  } catch (error) {
    if (error === 'cancel' || error === 'close') return
    console.error('保存筛选失败:', error)
    copyHint.value = '保存筛选失败'
  }
}

const deleteSelectedSavedFilter = async () => {
  const id = selectedSavedFilterId.value
  if (!canWriteSavedFilters.value || !id || savedFiltersSaving.value) return
  const item = savedFilters.value.find((row) => row.id === id)
  try {
    await ElMessageBox.confirm(
      item ? `删除已存筛选「${item.name}」？` : '删除当前已存筛选？',
      '删除筛选',
      { confirmButtonText: '删除', cancelButtonText: '取消', type: 'warning' }
    )
    const next = savedFilters.value.filter((row) => row.id !== id)
    const last = lastAppliedSavedFilterId.value === id ? '' : lastAppliedSavedFilterId.value
    await persistSavedFilters(next, last)
    syncingSavedFilterSelect = true
    selectedSavedFilterId.value = ''
    syncingSavedFilterSelect = false
    copyHint.value = '已删除筛选'
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => {
      copyHint.value = ''
    }, 2200)
  } catch (error) {
    if (error === 'cancel' || error === 'close') return
    console.error('删除筛选失败:', error)
    copyHint.value = '删除筛选失败'
  }
}

const clearLastAppliedIfManualChange = async () => {
  if (!lastAppliedSavedFilterId.value) {
    if (selectedSavedFilterId.value) {
      const current = savedFilters.value.find((item) => item.id === selectedSavedFilterId.value)
      if (!current || !currentMatchesSavedFilter(current)) {
        syncingSavedFilterSelect = true
        selectedSavedFilterId.value = ''
        syncingSavedFilterSelect = false
      }
    }
    return
  }
  const last = savedFilters.value.find((item) => item.id === lastAppliedSavedFilterId.value)
  if (last && currentMatchesSavedFilter(last)) return
  lastAppliedSavedFilterId.value = ''
  syncingSavedFilterSelect = true
  selectedSavedFilterId.value = ''
  syncingSavedFilterSelect = false
  if (canWriteSavedFilters.value) {
    try {
      await persistSavedFilters(savedFilters.value, '')
    } catch (error) {
      console.error('清除上次套用的筛选失败:', error)
    }
  }
}

const loadServices = async () => {
  try {
    services.value = await ApiService.getServiceNames(resolveEnv(route.query))
  } catch (error) {
    console.error('加载服务列表失败:', error)
  }
}

const resetFilters = () => {
  selectedService.value = ''
  observationWindow.value = { kind: 'rolling', hours: 24 }
  limit.value = 50
  statusFilter.value = 'all'
  minDurationMs.value = 0
  pathPrefix.value = ''
  query.value = ''
  selectedSavedFilterId.value = ''
  onFilterChange()
}

const viewTraceDetail = (traceId: string) => {
  router.push({ name: 'trace-detail', params: { traceId }, query: route.query })
}

type TraceRow = Record<string, any>

const allTraceColumns: SiColumn<TraceRow>[] = [
  { key: 'check', label: '', headerClass: 'si-trace-col-check', cellClass: 'si-trace-check', stopRowClick: true },
  { key: 'operation', label: '请求', headerClass: 'si-trace-col-op', cellClass: 'si-trace-op' },
  { key: 'duration', label: '耗时', headerClass: 'si-trace-col-dur', cellClass: 'si-trace-dur' },
  { key: 'status', label: '状态', headerClass: 'si-trace-col-status', cellClass: 'si-trace-status' },
  {
    key: 'service',
    label: '服务',
    headerClass: 'si-trace-col-svc',
    cellClass: 'si-trace-cell--truncate si-trace-service',
    value: (row) => row.serviceName || '—',
    title: (row) => (row.serviceName ? String(row.serviceName) : undefined)
  },
  {
    key: 'time',
    label: '时间',
    headerClass: 'si-trace-col-time',
    cellClass: 'si-trace-time',
    value: (row) => formatTime(row.startTime)
  },
  { key: 'act', label: '', headerClass: 'si-trace-col-act', cellClass: 'si-trace-act', stopRowClick: true }
]

const visibleTraceColumns = computed(() => {
  const allowed = new Set(visibleColumnKeys.value)
  return allTraceColumns.filter((col) => allowed.has(col.key))
})

const normalizeVisibleColumns = (keys: string[]) => {
  const wanted = new Set(keys.filter(Boolean))
  REQUIRED_TRACE_COLUMNS.forEach((key) => wanted.add(key))
  return DEFAULT_TRACE_COLUMNS.filter((key) => wanted.has(key))
}

const loadColumnPrefs = async () => {
  columnsLoading.value = true
  try {
    const res = await ApiService.getTraceListColumns()
    visibleColumnKeys.value = normalizeVisibleColumns(res.columns?.length ? res.columns : res.defaults)
  } catch (error) {
    console.error('加载链路列表列配置失败:', error)
    visibleColumnKeys.value = [...DEFAULT_TRACE_COLUMNS]
  } finally {
    columnsLoading.value = false
  }
}

const onColumnToggle = async (key: string, checked: boolean) => {
  if (REQUIRED_TRACE_COLUMNS.has(key) || columnsSaving.value) return
  const next = new Set(visibleColumnKeys.value)
  if (checked) next.add(key)
  else next.delete(key)
  const normalized = normalizeVisibleColumns([...next])
  const previous = [...visibleColumnKeys.value]
  visibleColumnKeys.value = normalized
  columnsSaving.value = true
  try {
    const saved = await ApiService.saveTraceListColumns(normalized)
    visibleColumnKeys.value = normalizeVisibleColumns(saved)
  } catch (error) {
    console.error('保存链路列表列配置失败:', error)
    visibleColumnKeys.value = previous
    copyHint.value = '列显示保存失败'
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => {
      copyHint.value = ''
    }, 2800)
  } finally {
    columnsSaving.value = false
  }
}

const traceRowKey = (row: TraceRow, index: number) => `${row.traceId}-${index}`

const traceRowClass = (row: TraceRow) =>
  isSelected(row.traceId) ? 'fade-in si-trace-row si-trace-row--selected' : 'fade-in si-trace-row'

const traceRowStyle = (_row: TraceRow, index: number) =>
  index < 24 ? { animationDelay: `${index * 0.03}s` } : undefined

const onTraceRowClick = (row: TraceRow) => {
  viewTraceDetail(String(row.traceId || ''))
}

const copyTraceId = async (traceId: string) => {
  try {
    await navigator.clipboard.writeText(traceId)
    copyHint.value = `已复制 Trace ID：${traceId}`
    if (copyTimer) clearTimeout(copyTimer)
    copyTimer = window.setTimeout(() => {
      copyHint.value = ''
    }, 2200)
  } catch (err) {
    console.error('复制失败:', err)
    copyHint.value = '复制失败，请手动选择 Trace ID'
  }
}

const setupAutoRefresh = () => {
  if (refreshTimer) {
    clearInterval(refreshTimer)
    refreshTimer = null
  }
  if (autoRefresh.value) {
    refreshTimer = window.setInterval(() => {
      if (!loading.value) loadData()
    }, 15000)
  }
}

onMounted(async () => {
  applyRouteQuery()
  loadServices()
  loadColumnPrefs()
  await loadSavedFilters()
  const restored = await maybeRestoreLastSavedFilter()
  if (!restored) await loadData()
  updateCurrentTime()
  timeInterval = window.setInterval(updateCurrentTime, 1000)
})

watch(
  () => route.query,
  () => {
    if (route.path !== '/traces') return
    applyRouteQuery()
    loadServices()
    loadData()
  }
)

watch(autoRefresh, () => setupAutoRefresh())

onUnmounted(() => {
  if (timeInterval) clearInterval(timeInterval)
  if (copyTimer) clearTimeout(copyTimer)
  if (refreshTimer) clearInterval(refreshTimer)
})
</script>

<style scoped>
.si-copy-hint {
  margin-bottom: 0.75rem;
  font-size: 0.9rem;
}

.si-trace-alert {
  margin-bottom: 0.75rem;
}

.si-filter-bar__search-group {
  display: flex;
  gap: 0.5rem;
}

.si-saved-filters {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  min-width: 16rem;
}

.si-saved-filters :deep(.el-select) {
  min-width: 10rem;
  flex: 1 1 10rem;
}

.si-trace-empty-hint {
  margin: 0.35rem 0 0;
  font-size: 0.8rem;
  color: var(--si-muted);
}

.si-trace-list-bar__heading {
  margin: 0;
  font-size: 0.95rem;
  font-weight: 700;
}

.si-trace-dur--danger { color: var(--danger-color); }
.si-trace-dur--warning { color: var(--warning-color); }
.si-trace-dur--bold { font-weight: 700; }

:deep(.si-trace-cell--truncate) {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.si-auto-refresh {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  margin: 0;
  font-size: 0.85rem;
  color: var(--si-ink-soft);
  user-select: none;
}

:deep(.si-trace-row) {
  cursor: pointer;
}

:deep(.si-trace-row--selected) {
  background: var(--si-hover-brand);
}

:deep(.si-trace-col-check),
:deep(th.si-trace-col-check) {
  width: 2.25rem;
}

:deep(.si-trace-check) {
  vertical-align: middle;
}

.si-trace-list-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.55rem 0.85rem;
}

.si-trace-list-bar__title {
  display: flex;
  align-items: center;
  gap: 0.5rem;
}

.si-trace-list-bar__actions {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.45rem;
}

.si-trace-cols__hint {
  margin: 0 0 0.55rem;
  font-size: 0.78rem;
  color: var(--si-muted);
}

.si-trace-cols__item {
  display: flex;
  align-items: center;
  margin: 0 0 0.25rem;
}

.si-table-panel {
  --el-card-border-color: var(--card-border);
  --el-card-bg-color: var(--card-bg);
  border-radius: 10px;
}

.si-trace-list-bar__actions :deep(.el-button) {
  flex-shrink: 0;
}

:deep(.si-trace-col-op) {
  width: 40%;
}

:deep(.si-trace-col-dur) {
  width: 11rem;
}

:deep(.si-trace-col-status) {
  width: 5.5rem;
}

:deep(.si-trace-col-svc) {
  width: 18%;
}

:deep(.si-trace-col-time) {
  width: 9.5rem;
}

:deep(.si-trace-col-act) {
  width: 3.25rem;
}

:deep(.si-trace-op) {
  /* 勿对 td 设 display:flex，否则 border-collapse/行高错位 */
  min-width: 0;
  max-width: 100%;
}

.si-trace-op__inner {
  display: flex;
  align-items: center;
  gap: 0.55rem;
  min-width: 0;
  max-width: 100%;
}

.si-trace-path {
  min-width: 0;
  flex: 1 1 auto;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 650;
  color: var(--si-ink);
}

.si-trace-extra {
  flex: 0 0 auto;
  font-size: 0.72rem;
  color: var(--si-muted);
  white-space: nowrap;
}

:deep(.si-trace-dur) {
  white-space: nowrap;
}

.si-trace-status :deep(.el-tag) {
  min-width: 2.75rem;
  justify-content: center;
}

:deep(.si-trace-service) {
  max-width: none;
}

:deep(.si-trace-time) {
  font-size: 0.82rem;
  color: var(--si-muted);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

:deep(.si-trace-act) {
  text-align: right;
  width: 3.25rem;
}
</style>
