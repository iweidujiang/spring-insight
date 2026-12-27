<template>
  <el-popover
    v-model:visible="showNotifications"
    trigger="click"
    placement="bottom-end"
    :width="panelWidth"
    :offset="8"
    :show-arrow="false"
    role="dialog"
    popper-class="si-notification-popper"
    @show="onPanelShow"
  >
    <template #reference>
      <el-badge
        class="notification-badge"
        :value="unreadCount"
        :max="99"
        :hidden="unreadCount === 0"
      >
        <button
          type="button"
          class="notification-button"
          :aria-expanded="showNotifications"
          aria-haspopup="dialog"
          aria-label="打开状态摘要"
        >
          <el-icon :size="20"><Bell /></el-icon>
        </button>
      </el-badge>
    </template>

    <div class="notification-panel" aria-label="状态摘要">
      <div class="notification-header">
        <h5>状态摘要</h5>
        <el-button v-if="unreadCount > 0" size="small" plain @click="markAllAsRead">
          全部已读
        </el-button>
      </div>
      <div
        class="notification-list"
        :class="{ 'is-loading': loading && !loadedOnce }"
      >
        <SiLoading v-if="loading && !loadedOnce" compact text="加载中…" />
        <template v-else>
          <section
            v-for="group in groups"
            :key="group.key"
            class="notification-group"
            :aria-label="group.label"
          >
            <h6 class="notification-group__title">{{ group.label }}</h6>
            <div
              v-if="group.item"
              class="notification-item"
              :class="{ unread: !group.item.read }"
              @click="onItemClick(group.item)"
            >
              <div class="notification-icon" :class="group.item.type">
                <el-icon :size="20"><component :is="group.item.icon" /></el-icon>
              </div>
              <div class="notification-content">
                <h6 class="notification-title">{{ group.item.title }}</h6>
                <p class="notification-message">{{ group.item.message }}</p>
                <span class="notification-time">{{ formatTime(group.item.timestamp) }}</span>
              </div>
            </div>
            <button
              v-else
              type="button"
              class="notification-empty"
              @click="goGroup(group)"
            >
              {{ group.emptyText }}
            </button>
          </section>
        </template>
      </div>
      <div class="notification-footer">
        按告警、存储容量、服务沉默分开。没有新情况时，这里不会标成未读故障。
      </div>
    </div>
  </el-popover>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { useRouter } from 'vue-router'
import { Bell } from '@element-plus/icons-vue'
import { ApiService } from '../services/ApiService'
import { getUiToken } from '../services/AuthService'
import { capacityWarnMessage } from '../utils/timeRange'
import SiLoading from './SiLoading.vue'

type NoticeKind = 'alert' | 'capacity' | 'silence'

interface Notification {
  id: string
  kind: NoticeKind
  title: string
  message: string
  type: 'success' | 'warning' | 'error' | 'info'
  icon: string
  timestamp: number
  read: boolean
  route: string
}

interface NoticeGroup {
  key: NoticeKind
  label: string
  emptyText: string
  route: string
  item: Notification | null
}

const READ_KEY = 'si.notify.read.v2'
const POLL_MS = 60_000
const ALERT_ROUTE = '/alerts?hours=24&service='
const CAPACITY_ROUTE = '/settings?section=storage'
const SILENCE_ROUTE = '/services?sort=silence'

const router = useRouter()
const showNotifications = ref(false)
const notifications = ref<Notification[]>([])
const loading = ref(false)
const loadedOnce = ref(false)
const panelWidth = ref(360)

let pollTimer: number | null = null

const unreadCount = computed(() => notifications.value.filter((n) => !n.read).length)

const groups = computed<NoticeGroup[]>(() => {
  const byKind = (kind: NoticeKind) => notifications.value.find((n) => n.kind === kind) || null
  return [
    {
      key: 'alert',
      label: '告警',
      emptyText: '暂无新告警',
      route: ALERT_ROUTE,
      item: byKind('alert')
    },
    {
      key: 'capacity',
      label: '存储容量',
      emptyText: '存储占用正常',
      route: CAPACITY_ROUTE,
      item: byKind('capacity')
    },
    {
      key: 'silence',
      label: '服务沉默',
      emptyText: '没有沉默的服务',
      route: SILENCE_ROUTE,
      item: byKind('silence')
    }
  ]
})

const syncPanelWidth = () => {
  panelWidth.value = Math.min(350, Math.max(0, window.innerWidth - 16))
}

const loadReadIds = (): Set<string> => {
  try {
    const raw = localStorage.getItem(READ_KEY)
    if (!raw) return new Set()
    const arr = JSON.parse(raw)
    return new Set(Array.isArray(arr) ? arr.map(String) : [])
  } catch {
    return new Set()
  }
}

const saveReadIds = (ids: Set<string>) => {
  try {
    localStorage.setItem(READ_KEY, JSON.stringify([...ids]))
  } catch {
    /* ignore quota */
  }
}

const closeNotifications = () => {
  showNotifications.value = false
}

const onPanelShow = () => {
  syncPanelWidth()
  void refreshFromServer()
}

const markAsRead = (id: string) => {
  const notification = notifications.value.find((n) => n.id === id)
  if (!notification || notification.read) return
  notification.read = true
  const ids = loadReadIds()
  ids.add(id)
  saveReadIds(ids)
}

const markAllAsRead = () => {
  const ids = loadReadIds()
  notifications.value.forEach((n) => {
    n.read = true
    ids.add(n.id)
  })
  saveReadIds(ids)
}

const onItemClick = (notification: Notification) => {
  markAsRead(notification.id)
  closeNotifications()
  void router.push(notification.route)
}

const goGroup = (group: NoticeGroup) => {
  closeNotifications()
  void router.push(group.route)
}

const formatTime = (timestamp: number) => new Date(timestamp).toLocaleString('zh-CN')

const usagePercentOf = (stored: number, max: number, ratio: number) => {
  if (Number.isFinite(ratio) && ratio >= 0) {
    return Math.min(100, Math.round(ratio * 100))
  }
  if (max > 0) {
    return Math.min(100, Math.round((stored / max) * 100))
  }
  return 0
}

const isAlertEvent = (event: string) => {
  const value = String(event || '').toLowerCase()
  return value === 'fire' || value === 'escalate'
}

/**
 * 只根据真实告警、容量和沉默生成条目；没有新情况就不造未读故障。
 */
const buildNotices = (
  alerts: Awaited<ReturnType<typeof ApiService.getAlertHistory>>,
  storage: Awaited<ReturnType<typeof ApiService.getStorageSummary>>,
  presence: Awaited<ReturnType<typeof ApiService.getServicePresence>>
): Notification[] => {
  const now = Date.now()
  const items: Notification[] = []

  const firing = alerts.filter((row) => isAlertEvent(row.event))
  if (firing.length > 0) {
    const latest = firing[0]
    const names = [...new Set(firing.map((row) => row.serviceName).filter(Boolean))]
    const shown = names.slice(0, 3)
    const more = names.length > 3 ? ` 等 ${names.length} 个服务` : ''
    const latestAt = latest.atEpochMs > 0 ? latest.atEpochMs : now
    items.push({
      id: `alert:${latest.id || latestAt}`,
      kind: 'alert',
      title: firing.some((row) => String(row.event).toLowerCase() === 'escalate')
        ? '有告警升级'
        : '有新的告警',
      message: `近 24 小时有 ${firing.length} 条触发或升级：${shown.join('、')}${more}。点击查看告警历史。`,
      type: 'error',
      icon: 'Bell',
      timestamp: latestAt,
      read: false,
      route: ALERT_ROUTE
    })
  }

  const percent = usagePercentOf(storage.stored, storage.max, storage.usageRatio)
  const warn = capacityWarnMessage(percent)
  if (warn) {
    items.push({
      id: `capacity:${percent >= 95 ? 'danger' : 'warn'}`,
      kind: 'capacity',
      title: percent >= 95 ? '存储接近写满' : '存储占用偏高',
      message: `${warn} 当前 ${storage.stored} / ${storage.max}（${percent}%）。点击打开存储设置。`,
      type: percent >= 95 ? 'error' : 'warning',
      icon: 'Coin',
      timestamp: now,
      read: false,
      route: CAPACITY_ROUTE
    })
  }

  const stale = presence
    .filter((row) => String(row.presence || '').toLowerCase() === 'stale')
    .map((row) => row.serviceName)
    .filter(Boolean)
    .sort((a, b) => a.localeCompare(b))
  if (stale.length > 0) {
    const shown = stale.slice(0, 3)
    const more = stale.length > 3 ? ` 等 ${stale.length} 个` : ''
    items.push({
      id: `silence:${stale.join(',')}`,
      kind: 'silence',
      title: '有服务沉默',
      message: `${stale.length} 个服务超过存活阈值没有上报：${shown.join('、')}${more}。点击按沉默优先查看服务列表。`,
      type: 'warning',
      icon: 'MuteNotification',
      timestamp: now,
      read: false,
      route: SILENCE_ROUTE
    })
  }

  return items
}

const refreshFromServer = async () => {
  // 无会话时不打受保护接口，避免登录页或失效 token 场景刷出 401
  if (!getUiToken()) {
    notifications.value = []
    loadedOnce.value = true
    return
  }
  loading.value = true
  try {
    const [alerts, storage, presence] = await Promise.all([
      ApiService.getAlertHistory({ limit: 50, hours: 24 }),
      ApiService.getStorageSummary(),
      ApiService.getServicePresence()
    ])
    const readIds = loadReadIds()
    notifications.value = buildNotices(alerts, storage, presence).map((n) => ({
      ...n,
      read: readIds.has(n.id)
    }))
  } catch (e) {
    console.error('刷新状态摘要失败:', e)
  } finally {
    loading.value = false
    loadedOnce.value = true
  }
}

const onKeydown = (event: KeyboardEvent) => {
  if (event.key === 'Escape') closeNotifications()
}

onMounted(() => {
  syncPanelWidth()
  void refreshFromServer()
  pollTimer = window.setInterval(() => {
    void refreshFromServer()
  }, POLL_MS)
  window.addEventListener('keydown', onKeydown)
  window.addEventListener('resize', syncPanelWidth)
})

onUnmounted(() => {
  if (pollTimer != null) clearInterval(pollTimer)
  window.removeEventListener('keydown', onKeydown)
  window.removeEventListener('resize', syncPanelWidth)
})
</script>

<style scoped>
.notification-badge {
  display: inline-flex;
  line-height: 1;
}

.notification-badge :deep(.el-badge__content) {
  border: none;
  font-weight: 700;
  background-color: var(--si-brand);
  box-shadow: 0 2px 4px rgba(0, 0, 0, 0.15);
}

.notification-button {
  background: none;
  border: none;
  font-size: 1.15rem;
  color: var(--si-ink-soft);
  cursor: pointer;
  padding: 0.5rem;
  min-width: 44px;
  min-height: 44px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border-radius: 50%;
  transition: background 0.2s ease, color 0.2s ease;
}

.notification-button:hover {
  background-color: var(--si-hover-brand);
  color: var(--si-brand);
}

.notification-panel {
  display: flex;
  flex-direction: column;
  max-height: min(420px, calc(100vh - 1.5rem));
  overflow: hidden;
}

.notification-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 0.75rem;
  padding: 0.85rem 1rem;
  border-bottom: 1px solid var(--si-brand-divider);
  background-color: var(--si-notification-header-bg);
  flex-shrink: 0;
}

.notification-header h5 {
  margin: 0;
  font-weight: 700;
  font-size: 0.95rem;
  color: var(--si-ink);
}

.notification-list {
  max-height: 320px;
  overflow-y: auto;
  flex: 1;
}

.notification-list.is-loading {
  min-height: 140px;
}

.notification-group {
  border-bottom: 1px solid var(--si-table-border);
}

.notification-group:last-child {
  border-bottom: 0;
}

.notification-group__title {
  margin: 0;
  padding: 0.55rem 1rem 0.15rem;
  font-size: 0.72rem;
  font-weight: 700;
  letter-spacing: 0.04em;
  color: var(--si-muted);
}

.notification-empty {
  display: block;
  width: 100%;
  margin: 0;
  padding: 0.35rem 1rem 0.75rem;
  border: 0;
  background: transparent;
  color: var(--si-muted);
  font-size: 0.78rem;
  text-align: left;
  cursor: pointer;
}

.notification-empty:hover {
  color: var(--si-brand);
}

.notification-item {
  display: flex;
  padding: 0.85rem 1rem;
  border-bottom: 1px solid var(--si-table-border);
  cursor: pointer;
  transition: background 0.15s ease;
}

.notification-item:hover {
  background-color: var(--si-hover-brand);
}

.notification-item.unread {
  background-color: var(--si-notification-unread-bg);
  border-left: 4px solid var(--si-brand);
}

.notification-icon {
  display: flex;
  align-items: center;
  justify-content: center;
  width: 40px;
  height: 40px;
  border-radius: 50%;
  margin-right: 0.85rem;
  flex-shrink: 0;
}

.notification-icon.success {
  background-color: var(--si-icon-success-bg);
  color: var(--si-icon-success-color);
}

.notification-icon.warning {
  background-color: var(--si-icon-warning-bg);
  color: var(--si-icon-warning-color);
}

.notification-icon.error {
  background-color: var(--si-icon-error-bg);
  color: var(--si-icon-error-color);
}

.notification-icon.info {
  background-color: var(--si-icon-info-bg);
  color: var(--si-icon-info-color);
}

.notification-content {
  flex: 1;
  min-width: 0;
}

.notification-title {
  margin: 0 0 0.2rem;
  font-size: 0.875rem;
  font-weight: 700;
  color: var(--si-ink);
}

.notification-message {
  margin: 0 0 0.4rem;
  font-size: 0.75rem;
  color: var(--si-muted);
  line-height: 1.4;
}

.notification-time {
  font-size: 0.6875rem;
  color: var(--si-muted);
}

.notification-footer {
  flex-shrink: 0;
  padding: 0.65rem 1rem;
  font-size: 0.68rem;
  line-height: 1.45;
  color: var(--si-muted);
  background: var(--si-notification-footer-bg);
  border-top: 1px solid var(--si-brand-divider);
}
</style>

<style>
.si-notification-popper.el-popover.el-popper {
  padding: 0;
  background: var(--si-notification-bg);
  border: 1px solid var(--card-border);
  border-radius: 0.65rem;
  box-shadow: var(--si-notification-shadow);
}
</style>
