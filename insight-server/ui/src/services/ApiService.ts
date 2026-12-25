import axios, { AxiosRequestConfig, AxiosResponse, AxiosError } from 'axios'
import type { ObservationWindow } from '../utils/insightQuery'
import { getUiToken, setUiToken } from './AuthService'

/** 滚动小时或绝对观测窗 */
export type HoursOrWindow = number | ObservationWindow

/**
 * 规范化为观测窗。
 */
export function asObservationWindow(input: HoursOrWindow | undefined, fallback = 24): ObservationWindow {
  if (input && typeof input === 'object' && 'kind' in input) return input
  const hours = typeof input === 'number' && Number.isFinite(input) ? input : fallback
  return { kind: 'rolling', hours }
}

/**
 * 把观测窗写入查询串（绝对用 from/to，否则 hours）。
 */
/** 环境名非空时写入查询串。 */
export function appendEnvParam(qs: URLSearchParams, env?: string | null): void {
  const value = (env || '').trim()
  if (value) qs.set('env', value)
}

export function appendWindowParams(qs: URLSearchParams, input: HoursOrWindow | undefined, fallback = 24): void {
  const w = asObservationWindow(input, fallback)
  if (w.kind === 'absolute') {
    qs.set('from', String(w.fromMs))
    qs.set('to', String(w.toMs))
    return
  }
  qs.set('hours', String(w.hours))
}

const apiClient = axios.create({
  baseURL: '/api/v1/ui',
  timeout: 10000,
  headers: {
    'Content-Type': 'application/json'
  }
})

apiClient.interceptors.request.use((config) => {
  const token = getUiToken()
  if (token) {
    config.headers = config.headers || {}
    config.headers.Authorization = `Bearer ${token}`
  }
  return config
})

let redirectingToLogin = false

apiClient.interceptors.response.use(
  (response) => response,
  (error: AxiosError) => {
    if (error.response?.status === 401) {
      setUiToken('')
      if (
        typeof window !== 'undefined' &&
        !window.location.pathname.startsWith('/login') &&
        !redirectingToLogin
      ) {
        redirectingToLogin = true
        const redirect = encodeURIComponent(window.location.pathname + window.location.search)
        // replace 避免历史栈堆叠；整页跳转前先清 token，防止守卫再次放行
        window.location.replace(`/login?redirect=${redirect}`)
      }
    }
    return Promise.reject(error)
  }
)

async function request<T>(url: string, options: AxiosRequestConfig = {}): Promise<T> {
  try {
    const response = await apiClient<T>({
      url,
      ...options
    })
    return response.data
  } catch (error) {
    console.error(`请求失败 [${url}]:`, error)
    throw error
  }
}

async function requestWithDefault<T>(url: string, defaultValue: T, options: AxiosRequestConfig = {}): Promise<T> {
  try {
    const response = await apiClient<T>({
      url,
      ...options
    })
    return response.data
  } catch (error) {
    console.error(`请求失败 [${url}]:`, error)
    return defaultValue
  }
}

/** 是否为全量快照预算超限（503 QUERY_TOO_LARGE） */
export function isQueryTooLargeError(error: unknown): boolean {
  const ax = error as AxiosError<any>
  const data = ax?.response?.data
  return ax?.response?.status === 503 && data?.code === 'QUERY_TOO_LARGE'
}

/** 从错误体取出 QUERY_TOO_LARGE 详情 */
export function queryTooLargeDetail(error: unknown): {
  storedSpans?: number
  snapshotQueryMaxSpans?: number
  message?: string
} | null {
  if (!isQueryTooLargeError(error)) return null
  const data = (error as AxiosError<any>).response?.data
  const detail = data?.detail ?? {}
  return {
    storedSpans: detail.storedSpans != null ? Number(detail.storedSpans) : undefined,
    snapshotQueryMaxSpans:
      detail.snapshotQueryMaxSpans != null ? Number(detail.snapshotQueryMaxSpans) : undefined,
    message: typeof data?.message === 'string' ? data.message : undefined
  }
}

/** 后端 Map 使用 snake_case，统一转成前端 camelCase */
function normalizeDependency(raw: any) {
  const edgeKind = String(raw.edge_kind ?? raw.edgeKind ?? '').trim()
  const targetNodeKind = String(raw.target_node_kind ?? raw.targetNodeKind ?? '').trim()
  const component = String(raw.component ?? '').trim()
  const messagingOperation = String(raw.messaging_operation ?? raw.messagingOperation ?? '').trim()
  return {
    sourceService: raw.source_service ?? raw.sourceService ?? '',
    targetService: raw.target_service ?? raw.targetService ?? '',
    callCount: Number(raw.call_count ?? raw.callCount ?? 0),
    avgDuration: Number(raw.avg_duration ?? raw.avgDuration ?? 0),
    ...(edgeKind ? { edgeKind } : {}),
    ...(targetNodeKind ? { targetNodeKind } : {}),
    ...(component ? { component } : {}),
    ...(messagingOperation ? { messagingOperation } : {}),
    errorCount: Number(raw.error_count ?? raw.errorCount ?? 0)
  }
}

function normalizeServiceStat(raw: any) {
  return {
    serviceName: raw.service_name ?? raw.serviceName ?? '',
    totalSpans: Number(raw.span_count ?? raw.totalSpans ?? 0)
  }
}

function normalizeErrorRow(raw: any) {
  const rate = Number(raw.error_rate ?? raw.errorRate ?? 0)
  return {
    serviceName: raw.service_name ?? raw.serviceName ?? '',
    totalCalls: Number(raw.total_calls ?? raw.totalCalls ?? 0),
    errorCalls: Number(raw.error_calls ?? raw.errorCalls ?? 0),
    errorRate: rate
  }
}

function normalizePresenceFields(raw: any) {
  const quietRaw = raw?.quiet_minutes ?? raw?.quietMinutes
  return {
    presence: String(raw?.presence ?? 'unknown'),
    lastActivityEpochMs:
      raw?.last_activity_epoch_ms != null || raw?.lastActivityEpochMs != null
        ? Number(raw.last_activity_epoch_ms ?? raw.lastActivityEpochMs)
        : null,
    lastActivityAt: raw?.last_activity_at ?? raw?.lastActivityAt ?? null,
    quietMinutes: quietRaw == null || quietRaw === '' ? null : Number(quietRaw),
    staleThresholdMinutes: Number(raw?.stale_threshold_minutes ?? raw?.staleThresholdMinutes ?? 5)
  }
}

function normalizeDropStats(raw: any): {
  queueDropped: number
  queueSize: number
  queueCapacity: number
  updatedEpochMs: number
} | null {
  if (raw == null || typeof raw !== 'object') return null
  const dropped = Number(raw.queue_dropped ?? raw.queueDropped ?? 0)
  const size = Number(raw.queue_size ?? raw.queueSize ?? 0)
  const capacity = Number(raw.queue_capacity ?? raw.queueCapacity ?? 0)
  const updated = Number(raw.updated_epoch_ms ?? raw.updatedEpochMs ?? 0)
  if (!Number.isFinite(dropped) && !Number.isFinite(size) && !Number.isFinite(capacity)) {
    return null
  }
  return {
    queueDropped: Number.isFinite(dropped) ? dropped : 0,
    queueSize: Number.isFinite(size) ? size : 0,
    queueCapacity: Number.isFinite(capacity) ? capacity : 0,
    updatedEpochMs: Number.isFinite(updated) ? updated : 0
  }
}

function normalizeLatencyRow(raw: any) {
  return {
    serviceName: raw.service_name ?? raw.serviceName ?? '',
    spanCount: Number(raw.span_count ?? raw.spanCount ?? 0),
    errorCount: Number(raw.error_count ?? raw.errorCount ?? 0),
    errorRate: Number(raw.error_rate ?? raw.errorRate ?? 0),
    avgMs: Number(raw.avg_ms ?? raw.avgMs ?? 0),
    p50Ms: Number(raw.p50_ms ?? raw.p50Ms ?? 0),
    p95Ms: Number(raw.p95_ms ?? raw.p95Ms ?? 0),
    maxMs: Number(raw.max_ms ?? raw.maxMs ?? 0),
    anomaly: Boolean(raw.anomaly),
    anomalyDetail: raw.anomalyDetail ?? null,
    env: String(raw.env ?? '').trim(),
    rollup: Boolean(raw.rollup),
    ...normalizePresenceFields(raw)
  }
}

export class ApiService {
  static async getServiceNames(env?: string | null): Promise<string[]> {
    const qs = new URLSearchParams()
    appendEnvParam(qs, env)
    const suffix = qs.toString()
    return requestWithDefault<string[]>(`/services${suffix ? `?${suffix}` : ''}`, [])
  }

  static async listEnvironments(): Promise<string[]> {
    const rows = await requestWithDefault<unknown[]>('/envs', [])
    return (Array.isArray(rows) ? rows : [])
      .map((item) => String(item || '').trim())
      .filter(Boolean)
  }

  static async getServiceDependencies(hours: HoursOrWindow = 24, env?: string | null): Promise<any[]> {
    const qs = new URLSearchParams()
    appendWindowParams(qs, hours, 24)
    appendEnvParam(qs, env)
    const rows = await request<any[]>(`/dependencies?${qs.toString()}`)
    return (Array.isArray(rows) ? rows : []).map(normalizeDependency)
  }

  static async getServiceStats(hours: HoursOrWindow = 0, env?: string | null): Promise<any[]> {
    const qs = new URLSearchParams()
    appendWindowParams(qs, hours, 0)
    appendEnvParam(qs, env)
    const rows = await requestWithDefault<any[]>(`/services/stats?${qs.toString()}`, [])
    return rows.map(normalizeServiceStat)
  }

  static async getServiceLatency(hours: HoursOrWindow = 24, limit: number = 20, env?: string | null): Promise<any[]> {
    const qs = new URLSearchParams({ limit: String(limit) })
    appendWindowParams(qs, hours, 24)
    appendEnvParam(qs, env)
    const rows = await requestWithDefault<any[]>(`/services/latency?${qs.toString()}`, [])
    return rows.map(normalizeLatencyRow)
  }

  /**
   * 服务存活：按全库最近 Span 判定 online / stale（旧 Server 无接口时返回空）。
   */
  static async getServicePresence(): Promise<
    Array<{
      serviceName: string
      presence: string
      lastActivityEpochMs: number | null
      lastActivityAt: string | null
      quietMinutes: number | null
      staleThresholdMinutes: number
      env: string
    }>
  > {
    try {
      const rows = await requestWithDefault<any[]>('/services/presence', [])
      return (Array.isArray(rows) ? rows : [])
        .map((raw) => {
          const fields = normalizePresenceFields(raw)
          return {
            serviceName: String(raw?.service_name ?? raw?.serviceName ?? '').trim(),
            env: String(raw?.env ?? '').trim(),
            ...fields
          }
        })
        .filter((row) => row.serviceName)
    } catch {
      return []
    }
  }

  /**
   * 最近无阈值异常检测结果（告警扫描写入；旧 Server 无接口时返回空）。
   *
   * @param limit 条数
   */
  static async getAnomalies(limit: number = 20): Promise<any[]> {
    try {
      const body = await request<{ items?: any[] }>(`/anomalies?limit=${limit}`)
      return Array.isArray(body?.items) ? body.items : []
    } catch {
      return []
    }
  }

  /**
   * 告警历史（触发 / 恢复 / 升级）；可按服务 / 事件 / 时间窗筛选。旧 Server 无接口时返回空。
   */
  static async getAlertHistory(params: {
    limit?: number
    service?: string
    event?: string
    window?: ObservationWindow
    hours?: number
  } = {}): Promise<
    Array<{
      id: string
      event: string
      serviceName: string
      metric: string
      value: number | null
      threshold: number | null
      at: string
      atEpochMs: number
      durationMinutes: number | null
        delivered: boolean
        fireCount: number | null
        firstAtEpochMs: number | null
        windowMinutes: number | null
      hours: number | null
      tracesPath: string | null
      servicePath: string | null
    }>
  > {
    try {
      const qs = new URLSearchParams()
      qs.set('limit', String(params.limit && params.limit > 0 ? params.limit : 100))
      appendWindowParams(qs, params.window ?? params.hours, 24)
      const service = String(params.service || '').trim()
      if (service) qs.set('service', service)
      const event = String(params.event || '').trim().toLowerCase()
      if (event && event !== 'all') qs.set('event', event)
      const body = await request<{ items?: any[] }>(`/alert/history?${qs.toString()}`)
      return (Array.isArray(body?.items) ? body.items : []).map((raw) => ({
        id: String(raw?.id ?? `${raw?.atEpochMs ?? ''}-${raw?.serviceName ?? ''}-${raw?.event ?? ''}`),
        event: String(raw?.event ?? ''),
        serviceName: String(raw?.serviceName ?? raw?.service_name ?? ''),
        metric: String(raw?.metric ?? ''),
        value: raw?.value == null || raw?.value === '' ? null : Number(raw.value),
        threshold: raw?.threshold == null || raw?.threshold === '' ? null : Number(raw.threshold),
        at: String(raw?.at ?? ''),
        atEpochMs: Number(raw?.atEpochMs ?? raw?.at_epoch_ms ?? 0),
        durationMinutes:
          raw?.durationMinutes == null && raw?.duration_minutes == null
            ? null
            : Number(raw.durationMinutes ?? raw.duration_minutes),
        delivered: Boolean(raw?.delivered),
        fireCount: raw?.fireCount == null || raw?.fireCount === '' ? null : Number(raw.fireCount),
        firstAtEpochMs:
          raw?.firstAtEpochMs == null || raw?.firstAtEpochMs === '' ? null : Number(raw.firstAtEpochMs),
        windowMinutes:
          raw?.windowMinutes == null && raw?.window_minutes == null
            ? null
            : Number(raw.windowMinutes ?? raw.window_minutes),
        hours: raw?.hours == null || raw?.hours === '' ? null : Number(raw.hours),
        tracesPath: raw?.tracesPath ?? raw?.traces_path ?? null,
        servicePath: raw?.servicePath ?? raw?.service_path ?? null
      }))
    } catch {
      return []
    }
  }

  /** 列出 SLO 配置 */
  static async listSlos(): Promise<ServiceSlo[]> {
    try {
      const body = await request<{ items?: any[] }>('/slo')
      return Array.isArray(body?.items) ? body.items.map(normalizeSlo) : []
    } catch {
      return []
    }
  }

  /** 创建 SLO */
  static async createSlo(body: ServiceSlo): Promise<ServiceSlo> {
    const raw = await request<any>('/slo', { method: 'POST', data: body })
    return normalizeSlo(raw)
  }

  /** 更新 SLO */
  static async updateSlo(serviceName: string, body: ServiceSlo): Promise<ServiceSlo> {
    const raw = await request<any>(`/slo/${encodeURIComponent(serviceName)}`, {
      method: 'PUT',
      data: body
    })
    return normalizeSlo(raw)
  }

  /** 删除 SLO */
  static async deleteSlo(serviceName: string): Promise<void> {
    await request(`/slo/${encodeURIComponent(serviceName)}`, { method: 'DELETE' })
  }

  /** 单服务错误预算 */
  static async getSloBudget(serviceName: string, hours?: number): Promise<SloBudget | null> {
    try {
      const q = hours != null && hours > 0 ? `?hours=${hours}` : ''
      const raw = await request<any>(`/slo/${encodeURIComponent(serviceName)}/budget${q}`)
      return normalizeSloBudget(raw)
    } catch {
      return null
    }
  }

  /** 全部已配置服务的错误预算（仪表盘） */
  static async listSloBudgets(hours: number = 0): Promise<SloBudget[]> {
    try {
      const q = hours > 0 ? `?hours=${hours}` : ''
      const body = await request<{ items?: any[] }>(`/slo/budgets${q}`)
      return Array.isArray(body?.items) ? body.items.map(normalizeSloBudget) : []
    } catch {
      return []
    }
  }

  /**
   * 服务健康评分；旧 Server 无此接口时抛错，由调用方回退错误数着色。
   * 健康 API 目前仅支持滚动 hours；绝对窗时用近似距今小时。
   *
   * @param hours 时间窗小时或观测窗
   */
  static async getServiceHealth(hours: HoursOrWindow = 1, env?: string | null): Promise<Array<{
    service: string
    score: number
    level: string
    errorRate: number
    p95: number
    hasData: boolean
  }>> {
    const w = asObservationWindow(hours, 1)
    const h = w.kind === 'rolling' ? w.hours : Math.max(1, Math.ceil((Date.now() - w.fromMs) / 3_600_000))
    const qs = new URLSearchParams({ hours: String(h) })
    appendEnvParam(qs, env)
    const rows = await request<any[]>(`/services/health?${qs.toString()}`)
    if (!Array.isArray(rows)) {
      return []
    }
    return rows.map((raw) => ({
      service: String(raw?.service ?? ''),
      score: Number(raw?.score ?? 0),
      level: String(raw?.level ?? 'unknown'),
      errorRate: Number(raw?.errorRate ?? 0),
      p95: Number(raw?.p95 ?? 0),
      hasData: raw?.hasData !== false
    })).filter((row) => row.service)
  }

  /** 单服务详情摘要（KPI / 慢操作 / 依赖 / 最近 Trace） */
  static async getServiceSummary(
    serviceName: string,
    hours: HoursOrWindow = 24,
    recentLimit: number = 15,
    slowOpLimit: number = 10
  ): Promise<{
    serviceName: string
    hours: number
    found: boolean
    /** 仅作为 remoteService 出现的外部依赖（如 JDBC），无本地 SERVER Span */
    external: boolean
    presence: string
    lastActivityEpochMs: number | null
    lastActivityAt: string | null
    quietMinutes: number | null
    staleThresholdMinutes: number
    kpis: {
      spanCount: number
      errorCount: number
      errorRate: number
      avgMs: number
      p50Ms: number
      p95Ms: number
      maxMs: number
    }
    slowOperations: Array<{
      operationName: string
      spanCount: number
      errorCount: number
      avgMs: number
      p95Ms: number
      maxMs: number
    }>
    outbound: any[]
    inbound: any[]
    recentTraces: any[]
    /** 最近心跳中的队列丢弃 / 深度；无上报则为 null */
    dropStats: {
      queueDropped: number
      queueSize: number
      queueCapacity: number
      updatedEpochMs: number
    } | null
    aggregated?: boolean
  }> {
    const encoded = encodeURIComponent(serviceName)
    const qs = new URLSearchParams({
      recentLimit: String(recentLimit),
      slowOpLimit: String(slowOpLimit)
    })
    appendWindowParams(qs, hours, 24)
    const raw = await requestWithDefault<any>(`/services/${encoded}/summary?${qs.toString()}`, {})
    const k = raw.kpis ?? {}
    const presence = normalizePresenceFields(raw)
    return {
      serviceName: String(raw.serviceName ?? serviceName),
      hours: Number(raw.hours ?? hours),
      found: Boolean(raw.found),
      external: Boolean(raw.external),
      ...presence,
      kpis: {
        spanCount: Number(k.span_count ?? k.spanCount ?? 0),
        errorCount: Number(k.error_count ?? k.errorCount ?? 0),
        errorRate: Number(k.error_rate ?? k.errorRate ?? 0),
        avgMs: Number(k.avg_ms ?? k.avgMs ?? 0),
        p50Ms: Number(k.p50_ms ?? k.p50Ms ?? 0),
        p95Ms: Number(k.p95_ms ?? k.p95Ms ?? 0),
        maxMs: Number(k.max_ms ?? k.maxMs ?? 0)
      },
      slowOperations: Array.isArray(raw.slowOperations)
        ? raw.slowOperations.map((row: any) => ({
            operationName: String(row.operationName ?? row.operation_name ?? ''),
            spanCount: Number(row.span_count ?? row.spanCount ?? 0),
            errorCount: Number(row.error_count ?? row.errorCount ?? 0),
            avgMs: Number(row.avg_ms ?? row.avgMs ?? 0),
            p95Ms: Number(row.p95_ms ?? row.p95Ms ?? 0),
            maxMs: Number(row.max_ms ?? row.maxMs ?? 0)
          }))
        : Array.isArray(raw.slow_operations)
          ? raw.slow_operations.map((row: any) => ({
              operationName: String(row.operationName ?? row.operation_name ?? ''),
              spanCount: Number(row.span_count ?? row.spanCount ?? 0),
              errorCount: Number(row.error_count ?? row.errorCount ?? 0),
              avgMs: Number(row.avg_ms ?? row.avgMs ?? 0),
              p95Ms: Number(row.p95_ms ?? row.p95Ms ?? 0),
              maxMs: Number(row.max_ms ?? row.maxMs ?? 0)
            }))
          : [],
      outbound: Array.isArray(raw.outbound) ? raw.outbound.map(normalizeDependency) : [],
      inbound: Array.isArray(raw.inbound) ? raw.inbound.map(normalizeDependency) : [],
      recentTraces: Array.isArray(raw.recentTraces)
        ? raw.recentTraces
        : Array.isArray(raw.recent_traces)
          ? raw.recent_traces
          : [],
      dropStats: normalizeDropStats(raw.drop_stats ?? raw.dropStats),
      aggregated: raw?.aggregated === true
    }
  }

  /** 单服务 JVM 指标（堆 / GC / 线程曲线） */
  static async getServiceJvmMetrics(
    serviceName: string,
    hours: HoursOrWindow = 24,
    instance?: string
  ): Promise<{
    serviceName: string
    hours: number
    found: boolean
    instance: string | null
    instances: string[]
    pointCount: number
    points: Array<{
      timestamp: number
      serviceInstance?: string
      heapMemoryUsed: number
      heapMemoryMax: number
      heapMemoryCommitted: number
      nonHeapMemoryUsed: number
      gcCount: number
      gcTime: number
      activeThreads: number
      peakThreads: number
      daemonThreads: number
      systemLoadAverage: number
    }>
    latest: Record<string, unknown> | null
  }> {
    const encoded = encodeURIComponent(serviceName)
    const qs = new URLSearchParams()
    appendWindowParams(qs, hours, 24)
    if (instance) qs.set('instance', instance)
    const raw = await requestWithDefault<any>(
      `/services/${encoded}/jvm-metrics?${qs.toString()}`,
      { found: false, instances: [], points: [], latest: null }
    )
    return {
      serviceName: String(raw.serviceName ?? serviceName),
      hours: Number(raw.hours ?? hours),
      found: Boolean(raw.found),
      instance: raw.instance != null && raw.instance !== '' ? String(raw.instance) : null,
      instances: Array.isArray(raw.instances) ? raw.instances.map((x: any) => String(x)) : [],
      pointCount: Number(raw.pointCount ?? raw.point_count ?? 0),
      points: Array.isArray(raw.points)
        ? raw.points.map((p: any) => ({
            timestamp: Number(p.timestamp ?? 0),
            serviceInstance: p.serviceInstance != null ? String(p.serviceInstance) : undefined,
            heapMemoryUsed: Number(p.heapMemoryUsed ?? 0),
            heapMemoryMax: Number(p.heapMemoryMax ?? 0),
            heapMemoryCommitted: Number(p.heapMemoryCommitted ?? 0),
            nonHeapMemoryUsed: Number(p.nonHeapMemoryUsed ?? 0),
            gcCount: Number(p.gcCount ?? 0),
            gcTime: Number(p.gcTime ?? 0),
            activeThreads: Number(p.activeThreads ?? 0),
            peakThreads: Number(p.peakThreads ?? 0),
            daemonThreads: Number(p.daemonThreads ?? 0),
            systemLoadAverage: Number(p.systemLoadAverage ?? 0)
          }))
        : [],
      latest: raw.latest && typeof raw.latest === 'object' ? raw.latest : null
    }
  }

  /** JDBC 追踪汇总（数据库页）：KPI / 按库 / SQL 指纹 / 最近 Span */
  static async getJdbcSummary(
    hours: HoursOrWindow = 24,
    service?: string,
    recentLimit: number = 50,
    env?: string | null
  ): Promise<{
    hours: number
    serviceName: string
    kpis: {
      spanCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      p95Ms: number
      maxMs: number
    }
    byRemote: Array<{
      remoteService: string
      callCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      maxMs: number
    }>
    byFingerprint: Array<{
      fingerprint: string
      sqlType: string
      remoteService: string
      callCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      p95Ms: number
      maxMs: number
      sampleSql: string | null
      sampleTraceId: string
      sampleSpanId: string
      sampleServiceName: string
    }>
    recent: Array<{
      traceId: string
      spanId: string
      serviceName: string
      operationName: string
      remoteService: string
      startTime: number
      durationMs: number
      statusCode: string
      errorCode: string
      success: boolean | null
      slow: boolean
      sqlType: string | null
      sql: string | null
    }>
    /** 明细太多时为 true：次数和指纹来自汇总，样例不是全部调用 */
    aggregated?: boolean
  }> {
    const w = asObservationWindow(hours, 24)
    const qs = new URLSearchParams({
      recentLimit: String(recentLimit)
    })
    appendWindowParams(qs, w, 24)
    appendEnvParam(qs, env)
    if (service && service.trim()) qs.set('service', service.trim())
    const raw = await request<any>(`/jdbc/summary?${qs.toString()}`)
    const k = raw?.kpis ?? {}
    const mapRemote = (row: any) => ({
      remoteService: String(row.remoteService ?? row.remote_service ?? ''),
      callCount: Number(row.callCount ?? row.call_count ?? 0),
      errorCount: Number(row.errorCount ?? row.error_count ?? 0),
      slowCount: Number(row.slowCount ?? row.slow_count ?? 0),
      avgMs: Number(row.avgMs ?? row.avg_ms ?? 0),
      maxMs: Number(row.maxMs ?? row.max_ms ?? 0)
    })
    const mapFingerprint = (row: any) => ({
      fingerprint: String(row.fingerprint ?? ''),
      sqlType: String(row.sqlType ?? row.sql_type ?? ''),
      remoteService: String(row.remoteService ?? row.remote_service ?? ''),
      callCount: Number(row.callCount ?? row.call_count ?? 0),
      errorCount: Number(row.errorCount ?? row.error_count ?? 0),
      slowCount: Number(row.slowCount ?? row.slow_count ?? 0),
      avgMs: Number(row.avgMs ?? row.avg_ms ?? 0),
      p95Ms: Number(row.p95Ms ?? row.p95_ms ?? 0),
      maxMs: Number(row.maxMs ?? row.max_ms ?? 0),
      sampleSql: row.sampleSql ?? row.sample_sql ?? null,
      sampleTraceId: String(row.sampleTraceId ?? row.sample_trace_id ?? ''),
      sampleSpanId: String(row.sampleSpanId ?? row.sample_span_id ?? ''),
      sampleServiceName: String(row.sampleServiceName ?? row.sample_service_name ?? '')
    })
    return {
      hours: Number(raw?.hours ?? (w.kind === 'rolling' ? w.hours : -1)),
      serviceName: String(raw?.serviceName ?? service ?? ''),
      kpis: {
        spanCount: Number(k.spanCount ?? k.span_count ?? 0),
        errorCount: Number(k.errorCount ?? k.error_count ?? 0),
        slowCount: Number(k.slowCount ?? k.slow_count ?? 0),
        avgMs: Number(k.avgMs ?? k.avg_ms ?? 0),
        p95Ms: Number(k.p95Ms ?? k.p95_ms ?? 0),
        maxMs: Number(k.maxMs ?? k.max_ms ?? 0)
      },
      byRemote: Array.isArray(raw?.byRemote)
        ? raw.byRemote.map(mapRemote)
        : Array.isArray(raw?.by_remote)
          ? raw.by_remote.map(mapRemote)
          : [],
      byFingerprint: Array.isArray(raw?.byFingerprint)
        ? raw.byFingerprint.map(mapFingerprint)
        : Array.isArray(raw?.by_fingerprint)
          ? raw.by_fingerprint.map(mapFingerprint)
          : [],
      recent: Array.isArray(raw?.recent)
        ? raw.recent.map((row: any) => ({
            traceId: String(row.traceId ?? row.trace_id ?? ''),
            spanId: String(row.spanId ?? row.span_id ?? ''),
            serviceName: String(row.serviceName ?? row.service_name ?? ''),
            operationName: String(row.operationName ?? row.operation_name ?? ''),
            remoteService: String(row.remoteService ?? row.remote_service ?? ''),
            startTime: Number(row.startTime ?? row.start_time ?? 0),
            durationMs: Number(row.durationMs ?? row.duration_ms ?? 0),
            statusCode: String(row.statusCode ?? row.status_code ?? ''),
            errorCode: String(row.errorCode ?? row.error_code ?? ''),
            success: row.success == null ? null : Boolean(row.success),
            slow: Boolean(row.slow),
            sqlType: row.sqlType ?? row.sql_type ?? null,
            sql: row.sql ?? null
          }))
        : [],
      aggregated: raw?.aggregated === true
    }
  }

  /** 文档库追踪汇总（数据库页）：KPI / 按集合和动作 */
  static async getMongoSummary(
    hours: HoursOrWindow = 24,
    service?: string,
    env?: string | null
  ): Promise<{
    hours: number
    serviceName: string
    kpis: {
      spanCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      p95Ms: number
      maxMs: number
    }
    byCollection: Array<{
      collection: string
      operation: string
      remoteService: string
      callCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      p95Ms: number
      maxMs: number
      sampleTraceId: string
      sampleSpanId: string
      sampleServiceName: string
    }>
    aggregated?: boolean
  }> {
    const w = asObservationWindow(hours, 24)
    const qs = new URLSearchParams()
    appendWindowParams(qs, w, 24)
    appendEnvParam(qs, env)
    if (service && service.trim()) qs.set('service', service.trim())
    const raw = await request<any>(`/mongo/summary?${qs.toString()}`)
    const k = raw?.kpis ?? {}
    const mapRow = (row: any) => ({
      collection: String(row.collection ?? ''),
      operation: String(row.operation ?? ''),
      remoteService: String(row.remoteService ?? row.remote_service ?? ''),
      callCount: Number(row.callCount ?? row.call_count ?? 0),
      errorCount: Number(row.errorCount ?? row.error_count ?? 0),
      slowCount: Number(row.slowCount ?? row.slow_count ?? 0),
      avgMs: Number(row.avgMs ?? row.avg_ms ?? 0),
      p95Ms: Number(row.p95Ms ?? row.p95_ms ?? 0),
      maxMs: Number(row.maxMs ?? row.max_ms ?? 0),
      sampleTraceId: String(row.sampleTraceId ?? row.sample_trace_id ?? ''),
      sampleSpanId: String(row.sampleSpanId ?? row.sample_span_id ?? ''),
      sampleServiceName: String(row.sampleServiceName ?? row.sample_service_name ?? '')
    })
    return {
      hours: Number(raw?.hours ?? (w.kind === 'rolling' ? w.hours : -1)),
      serviceName: String(raw?.serviceName ?? service ?? ''),
      kpis: {
        spanCount: Number(k.spanCount ?? k.span_count ?? 0),
        errorCount: Number(k.errorCount ?? k.error_count ?? 0),
        slowCount: Number(k.slowCount ?? k.slow_count ?? 0),
        avgMs: Number(k.avgMs ?? k.avg_ms ?? 0),
        p95Ms: Number(k.p95Ms ?? k.p95_ms ?? 0),
        maxMs: Number(k.maxMs ?? k.max_ms ?? 0)
      },
      byCollection: Array.isArray(raw?.byCollection)
        ? raw.byCollection.map(mapRow)
        : Array.isArray(raw?.by_collection)
          ? raw.by_collection.map(mapRow)
          : [],
      aggregated: raw?.aggregated === true
    }
  }

  /** Redis 追踪汇总（缓存页）：KPI / 按实例 / 按命令 / 最近 Span */
  static async getRedisSummary(
    hours: HoursOrWindow = 24,
    service?: string,
    recentLimit: number = 50,
    env?: string | null
  ): Promise<{
    hours: number
    serviceName: string
    kpis: {
      spanCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      p95Ms: number
      maxMs: number
    }
    byRemote: Array<{
      remoteService: string
      callCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      maxMs: number
    }>
    byCommand: Array<{
      command: string
      callCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      p95Ms: number
      maxMs: number
      sampleKey: string | null
      sampleTraceId: string
      sampleSpanId: string
      sampleServiceName: string
      sampleRemoteService: string
    }>
    recent: Array<{
      traceId: string
      spanId: string
      serviceName: string
      operationName: string
      remoteService: string
      startTime: number
      durationMs: number
      statusCode: string
      errorCode: string
      success: boolean | null
      slow: boolean
      command: string | null
      key: string | null
    }>
    /** 明细太多时为 true：次数和命令来自汇总，样例不是全部调用 */
    aggregated?: boolean
  }> {
    const qs = new URLSearchParams({
      recentLimit: String(recentLimit)
    })
    appendWindowParams(qs, hours, 24)
    appendEnvParam(qs, env)
    if (service && service.trim()) qs.set('service', service.trim())
    const raw = await request<any>(`/redis/summary?${qs.toString()}`)
    const k = raw?.kpis ?? {}
    const mapRemote = (row: any) => ({
      remoteService: String(row.remoteService ?? row.remote_service ?? ''),
      callCount: Number(row.callCount ?? row.call_count ?? 0),
      errorCount: Number(row.errorCount ?? row.error_count ?? 0),
      slowCount: Number(row.slowCount ?? row.slow_count ?? 0),
      avgMs: Number(row.avgMs ?? row.avg_ms ?? 0),
      maxMs: Number(row.maxMs ?? row.max_ms ?? 0)
    })
    const mapCommand = (row: any) => ({
      command: String(row.command ?? ''),
      callCount: Number(row.callCount ?? row.call_count ?? 0),
      errorCount: Number(row.errorCount ?? row.error_count ?? 0),
      slowCount: Number(row.slowCount ?? row.slow_count ?? 0),
      avgMs: Number(row.avgMs ?? row.avg_ms ?? 0),
      p95Ms: Number(row.p95Ms ?? row.p95_ms ?? 0),
      maxMs: Number(row.maxMs ?? row.max_ms ?? 0),
      sampleKey: row.sampleKey ?? row.sample_key ?? null,
      sampleTraceId: String(row.sampleTraceId ?? row.sample_trace_id ?? ''),
      sampleSpanId: String(row.sampleSpanId ?? row.sample_span_id ?? ''),
      sampleServiceName: String(row.sampleServiceName ?? row.sample_service_name ?? ''),
      sampleRemoteService: String(row.sampleRemoteService ?? row.sample_remote_service ?? '')
    })
    const mapRecent = (row: any) => ({
      traceId: String(row.traceId ?? row.trace_id ?? ''),
      spanId: String(row.spanId ?? row.span_id ?? ''),
      serviceName: String(row.serviceName ?? row.service_name ?? ''),
      operationName: String(row.operationName ?? row.operation_name ?? ''),
      remoteService: String(row.remoteService ?? row.remote_service ?? ''),
      startTime: Number(row.startTime ?? row.start_time ?? 0),
      durationMs: Number(row.durationMs ?? row.duration_ms ?? 0),
      statusCode: String(row.statusCode ?? row.status_code ?? ''),
      errorCode: String(row.errorCode ?? row.error_code ?? ''),
      success: row.success == null ? null : Boolean(row.success),
      slow: Boolean(row.slow),
      command: row.command ?? null,
      key: row.key ?? null
    })
    return {
      hours: Number(raw.hours ?? hours),
      serviceName: String(raw.serviceName ?? service ?? ''),
      kpis: {
        spanCount: Number(k.spanCount ?? k.span_count ?? 0),
        errorCount: Number(k.errorCount ?? k.error_count ?? 0),
        slowCount: Number(k.slowCount ?? k.slow_count ?? 0),
        avgMs: Number(k.avgMs ?? k.avg_ms ?? 0),
        p95Ms: Number(k.p95Ms ?? k.p95_ms ?? 0),
        maxMs: Number(k.maxMs ?? k.max_ms ?? 0)
      },
      byRemote: Array.isArray(raw.byRemote)
        ? raw.byRemote.map(mapRemote)
        : Array.isArray(raw.by_remote)
          ? raw.by_remote.map(mapRemote)
          : [],
      byCommand: Array.isArray(raw.byCommand)
        ? raw.byCommand.map(mapCommand)
        : Array.isArray(raw.by_command)
          ? raw.by_command.map(mapCommand)
          : [],
      recent: Array.isArray(raw.recent) ? raw.recent.map(mapRecent) : [],
      aggregated: raw?.aggregated === true
    }
  }

  /** 消息追踪汇总（消息页）：KPI / 按目的地 / 按操作 / 最近 Span */
  static async getMessagingSummary(
    hours: HoursOrWindow = 24,
    service?: string,
    recentLimit: number = 50,
    env?: string | null
  ): Promise<{
    hours: number
    serviceName: string
    kpis: {
      spanCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      p95Ms: number
      maxMs: number
    }
    byDestination: Array<{
      system: string
      destination: string
      callCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      maxMs: number
    }>
    byOperation: Array<{
      system: string
      operation: string
      callCount: number
      errorCount: number
      slowCount: number
      avgMs: number
      p95Ms: number
      maxMs: number
      sampleDestination: string | null
      sampleTraceId: string
      sampleSpanId: string
      sampleServiceName: string
    }>
    recent: Array<{
      traceId: string
      spanId: string
      serviceName: string
      operationName: string
      remoteService: string
      startTime: number
      durationMs: number
      statusCode: string
      errorCode: string
      success: boolean | null
      slow: boolean
      system: string
      operation: string | null
      destination: string | null
      routingKey: string | null
    }>
    aggregated?: boolean
  }> {
    const qs = new URLSearchParams({
      recentLimit: String(recentLimit)
    })
    appendWindowParams(qs, hours, 24)
    appendEnvParam(qs, env)
    if (service && service.trim()) qs.set('service', service.trim())
    const raw = await request<any>(`/messaging/summary?${qs.toString()}`)
    const k = raw?.kpis ?? {}
    const messagingSystemOf = (row: any) => {
      const system = String(row?.system ?? '').trim().toLowerCase()
      return system === 'kafka' ? 'kafka' : 'rabbitmq'
    }
    const mapDestination = (row: any) => ({
      system: messagingSystemOf(row),
      destination: String(row.destination ?? ''),
      callCount: Number(row.callCount ?? row.call_count ?? 0),
      errorCount: Number(row.errorCount ?? row.error_count ?? 0),
      slowCount: Number(row.slowCount ?? row.slow_count ?? 0),
      avgMs: Number(row.avgMs ?? row.avg_ms ?? 0),
      maxMs: Number(row.maxMs ?? row.max_ms ?? 0)
    })
    const mapOperation = (row: any) => ({
      system: messagingSystemOf(row),
      operation: String(row.operation ?? ''),
      callCount: Number(row.callCount ?? row.call_count ?? 0),
      errorCount: Number(row.errorCount ?? row.error_count ?? 0),
      slowCount: Number(row.slowCount ?? row.slow_count ?? 0),
      avgMs: Number(row.avgMs ?? row.avg_ms ?? 0),
      p95Ms: Number(row.p95Ms ?? row.p95_ms ?? 0),
      maxMs: Number(row.maxMs ?? row.max_ms ?? 0),
      sampleDestination: row.sampleDestination ?? row.sample_destination ?? null,
      sampleTraceId: String(row.sampleTraceId ?? row.sample_trace_id ?? ''),
      sampleSpanId: String(row.sampleSpanId ?? row.sample_span_id ?? ''),
      sampleServiceName: String(row.sampleServiceName ?? row.sample_service_name ?? '')
    })
    const mapRecent = (row: any) => ({
      traceId: String(row.traceId ?? row.trace_id ?? ''),
      spanId: String(row.spanId ?? row.span_id ?? ''),
      serviceName: String(row.serviceName ?? row.service_name ?? ''),
      operationName: String(row.operationName ?? row.operation_name ?? ''),
      remoteService: String(row.remoteService ?? row.remote_service ?? ''),
      startTime: Number(row.startTime ?? row.start_time ?? 0),
      durationMs: Number(row.durationMs ?? row.duration_ms ?? 0),
      statusCode: String(row.statusCode ?? row.status_code ?? ''),
      errorCode: String(row.errorCode ?? row.error_code ?? ''),
      success: row.success == null ? null : Boolean(row.success),
      slow: Boolean(row.slow),
      system: messagingSystemOf(row),
      operation: row.operation ?? null,
      destination: row.destination ?? null,
      routingKey: row.routingKey ?? row.routing_key ?? null
    })
    return {
      hours: Number(raw.hours ?? hours),
      serviceName: String(raw.serviceName ?? service ?? ''),
      kpis: {
        spanCount: Number(k.spanCount ?? k.span_count ?? 0),
        errorCount: Number(k.errorCount ?? k.error_count ?? 0),
        slowCount: Number(k.slowCount ?? k.slow_count ?? 0),
        avgMs: Number(k.avgMs ?? k.avg_ms ?? 0),
        p95Ms: Number(k.p95Ms ?? k.p95_ms ?? 0),
        maxMs: Number(k.maxMs ?? k.max_ms ?? 0)
      },
      byDestination: Array.isArray(raw.byDestination)
        ? raw.byDestination.map(mapDestination)
        : Array.isArray(raw.by_destination)
          ? raw.by_destination.map(mapDestination)
          : [],
      byOperation: Array.isArray(raw.byOperation)
        ? raw.byOperation.map(mapOperation)
        : Array.isArray(raw.by_operation)
          ? raw.by_operation.map(mapOperation)
          : [],
      recent: Array.isArray(raw.recent) ? raw.recent.map(mapRecent) : [],
      aggregated: raw?.aggregated === true
    }
  }

  static async getErrorAnalysis(hours: HoursOrWindow = 24, env?: string | null): Promise<any[]> {
    const qs = new URLSearchParams()
    appendWindowParams(qs, hours, 24)
    appendEnvParam(qs, env)
    const rows = await requestWithDefault<any[]>(`/errors/analysis?${qs.toString()}`, [])
    return rows.map(normalizeErrorRow)
  }

  /** 错误分类增强：状态码 / 异常类 / 服务级 */
  static async getErrorBreakdown(hours: HoursOrWindow = 24, env?: string | null): Promise<{
    hours: number
    totalErrorSpans: number
    byService: any[]
    byStatusCode: any[]
    byException: any[]
    byOther: any[]
  }> {
    const qs = new URLSearchParams()
    appendWindowParams(qs, hours, 24)
    appendEnvParam(qs, env)
    const raw = await requestWithDefault<any>(`/errors/breakdown?${qs.toString()}`, {})
    const normalizeBucket = (row: any) => ({
      category: row.category ?? '',
      key: row.key ?? '',
      label: row.label ?? row.key ?? '',
      count: Number(row.count ?? 0),
      serviceCount: Number(row.service_count ?? row.serviceCount ?? 0),
      services: Array.isArray(row.services) ? row.services : [],
      sampleMessage: row.sample_message ?? row.sampleMessage ?? '',
      sampleTraceId: row.sample_trace_id ?? row.sampleTraceId ?? '',
      sampleService: row.sample_service ?? row.sampleService ?? ''
    })
    return {
      hours: Number(raw.hours ?? hours),
      totalErrorSpans: Number(raw.total_error_spans ?? raw.totalErrorSpans ?? 0),
      byService: Array.isArray(raw.by_service)
        ? raw.by_service.map(normalizeErrorRow)
        : Array.isArray(raw.byService)
          ? raw.byService.map(normalizeErrorRow)
          : [],
      byStatusCode: (raw.by_status_code ?? raw.byStatusCode ?? []).map(normalizeBucket),
      byException: (raw.by_exception ?? raw.byException ?? []).map(normalizeBucket),
      byOther: (raw.by_other ?? raw.byOther ?? []).map(normalizeBucket)
    }
  }

  /** 返回 Collector 内部统计对象（非外层 wrapper） */
  static async getCollectorStats(): Promise<any> {
    const raw = await requestWithDefault<any>('/stats', {})
    if (raw && typeof raw === 'object' && raw.collectorStats) {
      return raw.collectorStats
    }
    return raw && typeof raw === 'object' ? raw : {}
  }

  /**
   * 存储容量与查询预算（来自 /stats.capacity；失败时返回空对象）。
   */
  static async getStorageCapacity(): Promise<{
    storageMode?: string
    storedSpans: number
    maxSpans: number
    evictedSpans: number
    snapshotQueryMaxSpans: number
    queryOverBudget: boolean
  }> {
    const raw = await requestWithDefault<any>('/stats', {})
    const cap = raw?.capacity ?? {}
    return {
      storageMode: cap.storageMode,
      storedSpans: Number(cap.storedSpans ?? 0),
      maxSpans: Number(cap.maxSpans ?? 0),
      evictedSpans: Number(cap.evictedSpans ?? 0),
      snapshotQueryMaxSpans: Number(cap.snapshotQueryMaxSpans ?? 0),
      queryOverBudget: Boolean(cap.queryOverBudget)
    }
  }

  static async getRecentSpans(hours: number = 24, limit: number = 50): Promise<any[]> {
    return this.getRecentTraces({ hours, limit })
  }

  static async getRecentSpansByService(serviceName: string, limit: number = 50): Promise<any[]> {
    return this.getRecentTraces({ service: serviceName, limit })
  }

  /** 按 Trace 聚合的链路列表 */
  static async getRecentTraces(params: {
    hours?: HoursOrWindow
    window?: ObservationWindow
    limit?: number
    service?: string
    status?: string
    q?: string
    minDurationMs?: number
    pathPrefix?: string
    env?: string | null
  } = {}): Promise<any[]> {
    const qs = new URLSearchParams()
    appendWindowParams(qs, params.window ?? params.hours, 24)
    qs.set('limit', String(params.limit ?? 50))
    if (params.service) qs.set('service', params.service)
    if (params.status && params.status !== 'all') qs.set('status', params.status)
    if (params.q && params.q.trim()) qs.set('q', params.q.trim())
    if (params.minDurationMs && params.minDurationMs > 0) {
      qs.set('minDurationMs', String(params.minDurationMs))
    }
    if (params.pathPrefix && params.pathPrefix.trim()) {
      qs.set('pathPrefix', params.pathPrefix.trim())
    }
    appendEnvParam(qs, params.env)
    return requestWithDefault<any[]>(`/traces/recent?${qs.toString()}`, [])
  }

  static async getTraceDetail(traceId: string): Promise<any[]> {
    return requestWithDefault<any[]>(`/traces/${encodeURIComponent(traceId)}`, [])
  }

  /** 链路列表可见列；未配置时返回默认全集 */
  static async getTraceListColumns(): Promise<{ columns: string[]; defaults: string[] }> {
    const raw = await requestWithDefault<any>('/traces/columns', {})
    const defaults = Array.isArray(raw?.defaults)
      ? raw.defaults.map((x: unknown) => String(x))
      : ['check', 'operation', 'duration', 'status', 'service', 'time', 'act']
    const columns = Array.isArray(raw?.columns)
      ? raw.columns.map((x: unknown) => String(x))
      : defaults
    return { columns, defaults }
  }

  /** 保存链路列表可见列到运行时设置 */
  static async saveTraceListColumns(columns: string[]): Promise<string[]> {
    const raw = await request<any>('/traces/columns', {
      method: 'PUT',
      data: { columns }
    })
    return Array.isArray(raw?.columns) ? raw.columns.map((x: unknown) => String(x)) : columns
  }

  /** 链路列表已存筛选；未保存过时为空 */
  static async getTraceSavedFilters(): Promise<{
    filters: Array<{
      id: string
      name: string
      service: string
      status: string
      minDurationMs: number
      pathPrefix: string
    }>
    lastAppliedId: string
  }> {
    const raw = await requestWithDefault<any>('/traces/saved-filters', { filters: [], lastAppliedId: '' })
    const filters = Array.isArray(raw?.filters)
      ? raw.filters.map((item: any) => ({
          id: String(item?.id || ''),
          name: String(item?.name || ''),
          service: String(item?.service || ''),
          status: String(item?.status || 'all'),
          minDurationMs: Number(item?.minDurationMs) > 0 ? Number(item.minDurationMs) : 0,
          pathPrefix: String(item?.pathPrefix || '')
        }))
      : []
    return {
      filters,
      lastAppliedId: typeof raw?.lastAppliedId === 'string' ? raw.lastAppliedId : ''
    }
  }

  /** 保存链路列表已存筛选到运行时设置 */
  static async saveTraceSavedFilters(
    filters: Array<{
      id: string
      name: string
      service: string
      status: string
      minDurationMs: number
      pathPrefix: string
    }>,
    lastAppliedId: string
  ): Promise<{
    filters: Array<{
      id: string
      name: string
      service: string
      status: string
      minDurationMs: number
      pathPrefix: string
    }>
    lastAppliedId: string
  }> {
    const raw = await request<any>('/traces/saved-filters', {
      method: 'PUT',
      data: { filters, lastAppliedId }
    })
    return {
      filters: Array.isArray(raw?.filters) ? raw.filters : filters,
      lastAppliedId: typeof raw?.lastAppliedId === 'string' ? raw.lastAppliedId : lastAppliedId
    }
  }

  /** AI 地基：单条 Trace 脱敏 Context（schemaVersion=1） */
  static async getTraceContext(traceId: string): Promise<any | null> {
    try {
      return await request<any>(`/traces/${encodeURIComponent(traceId)}/context`)
    } catch {
      return null
    }
  }

  /** 脱敏排障包：Trace Context + 版本 + 窗摘要（schemaVersion=1） */
  static async getTroubleshootPack(traceId: string, hours: number = 24): Promise<any | null> {
    try {
      const qs = new URLSearchParams({ hours: String(hours) })
      return await request<any>(
        `/traces/${encodeURIComponent(traceId)}/troubleshoot-pack?${qs.toString()}`
      )
    } catch {
      return null
    }
  }

  /**
   * 下载导出文件（携带 UI Bearer；从 Content-Disposition 取文件名）。
   *
   * @param path   相对 `/api/v1/ui` 的路径，如 `/export/traces`
   * @param params 查询参数；空值会跳过
   * @param fallbackFilename 响应未带文件名时的回退名
   */
  static async exportFile(
    path: string,
    params: Record<string, string | number | boolean | undefined | null> = {},
    fallbackFilename = 'export.bin'
  ): Promise<void> {
    const qs = new URLSearchParams()
    for (const [key, value] of Object.entries(params)) {
      if (value === undefined || value === null || value === '') {
        continue
      }
      qs.set(key, String(value))
    }
    const url = qs.toString() ? `${path}?${qs.toString()}` : path
    const response = await apiClient.get(url, {
      responseType: 'blob',
      timeout: 120000
    })
    const disposition = String(response.headers['content-disposition'] || '')
    const matched = /filename="([^"]+)"/i.exec(disposition)
    const filename = matched?.[1] || fallbackFilename
    const contentType = String(response.headers['content-type'] || 'application/octet-stream')
    const blob = response.data instanceof Blob
      ? response.data
      : new Blob([response.data], { type: contentType })
    const objectUrl = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = objectUrl
    link.download = filename
    document.body.appendChild(link)
    link.click()
    link.remove()
    URL.revokeObjectURL(objectUrl)
  }

  /** AI 开关与是否可调用（详情页按钮 / 设置页状态条） */
  static async getAiStatus(): Promise<{
    enabled: boolean
    invokeReady: boolean
    provider: string
    model: string
    baseUrl: string
    statusLabel: string
    reason: string
  }> {
    return requestWithDefault(`/ai/status`, {
      enabled: false,
      invokeReady: false,
      provider: '',
      model: '',
      baseUrl: '',
      statusLabel: '未启用',
      reason: '未启用：请到「设置 → AI 解读」打开开关并填写 base-url / api-key。'
    })
  }

  /** 解释 Trace；失败时后端仍可能返回 degraded=true 的 200 */
  static async explainTrace(traceId: string): Promise<AiExplainResult | null> {
    try {
      return await request(`/traces/${encodeURIComponent(traceId)}/explain`, {
        method: 'POST',
        timeout: 60000
      })
    } catch {
      return null
    }
  }

  /**
   * Trace 对比 AI 解读；失败时后端仍可能返回 degraded=true 的 200。
   */
  static async compareTracesAi(traceIdA: string, traceIdB: string): Promise<AiCompareResult | null> {
    try {
      return await request(`/ai/compare-traces`, {
        method: 'POST',
        data: { traceIdA, traceIdB },
        timeout: 60000
      })
    } catch {
      return null
    }
  }

  /** 控制台运行时设置（告警 / AI；密钥仅 configured 标志） */
  static async getSettings(): Promise<RuntimeSettingsView> {
    return request<RuntimeSettingsView>('/settings')
  }

  /** 保存并立即生效；password / apiKey 留空表示不修改 */
  static async saveSettings(body: RuntimeSettingsSaveBody): Promise<RuntimeSettingsView> {
    return request<RuntimeSettingsView>('/settings', {
      method: 'PUT',
      data: body
    })
  }

  /** 保存上报口令与控制台登录。口令留空表示不改，服务端只存校验值。 */
  static async saveSecurity(body: {
    ingestRequired: boolean
    ingestToken: string
    uiAuthEnabled: boolean
    uiUsername: string
    uiPassword: string
    viewerEnabled: boolean
    viewerUsername: string
    viewerPassword: string
  }): Promise<Record<string, unknown>> {
    return request('/settings/security', {
      method: 'PUT',
      data: body
    })
  }

  /** 告警 Webhook 预览；send=true 时真正 POST 样本（不计冷却） */
  /** 按渠道预览或试发样本。密钥留空时使用已保存的值。 */
  static async testAlertChannel(body: Record<string, unknown>): Promise<Record<string, unknown>> {
    return request('/settings/alert/channel-test', {
      method: 'POST',
      data: body
    })
  }

  static async previewAlertWebhook(body: {
    send?: boolean
    webhookUrl?: string
  }): Promise<{
    payload: Record<string, unknown>
    webhookUrl?: string
    dryRun?: boolean
    sent?: boolean
    ok?: boolean
    statusCode?: number
    error?: string
    responseBody?: string
    message?: string
  }> {
    return request('/settings/alert/webhook-preview', {
      method: 'POST',
      data: body || {}
    })
  }

  /** 存储容量与保留策略摘要 */
  static async getStorageSummary(): Promise<{
    mode: string
    stored: number
    max: number
    evicted: number
    maxAgeHours: number
    retentionEnabled: boolean
    usageRatio: number
    filePath?: string
    sqlitePath?: string
    tier?: string
    minuteRollupEnabled?: boolean
    minuteRollupRetainHours?: number
    minuteRollupPolicy?: string
    troubleshootPackLimit?: string
    presets?: Array<{
      id: string
      title: string
      detail: string
      maxSpans: number
      maxAgeHours: number
    }>
  }> {
    return requestWithDefault('/storage/summary', {
      mode: '',
      stored: 0,
      max: 0,
      evicted: 0,
      maxAgeHours: 0,
      retentionEnabled: false,
      usageRatio: 0,
      tier: '',
      presets: [],
      minuteRollupEnabled: false,
      minuteRollupRetainHours: 168,
      minuteRollupPolicy: ''
    })
  }

  /** 把排障包导入当前监测中心 */
  static async importTroubleshootPack(pack: unknown): Promise<{
    traceId: string
    spanCount: number
    alreadyPresent: boolean
    message: string
  }> {
    return request('/storage/troubleshoot-pack', {
      method: 'POST',
      data: pack
    })
  }

  /** 打开或关闭分钟汇总 */
  static async setMinuteRollup(enabled: boolean): Promise<{
    minuteRollupEnabled: boolean
    minuteRollupRetainHours: number
    minuteRollupPolicy: string
  }> {
    return request('/storage/minute-rollup', {
      method: 'POST',
      data: { enabled }
    })
  }

  /** 套用小型或中型容量，并立刻裁剪超出部分 */
  static async applyStorageTier(tier: 'small' | 'medium'): Promise<{
    tier: string
    title: string
    maxSpans: number
    maxAgeHours: number
    trimmedByCount: number
    trimmedByAge: number
    remaining: number
  }> {
    return request('/storage/tier', { method: 'POST', data: { tier } })
  }

  /** 清除历史 Span */
  static async clearStorage(body: {
    scope: 'all' | 'older_than' | 'service'
    olderThanHours?: number
    cutoffEpochMs?: number
    serviceName?: string
  }): Promise<{ deleted: number; remaining: number; mode: string; scope: string }> {
    return request('/storage/clear', { method: 'POST', data: body })
  }

  /** 当前仪表盘布局；未保存过时后端返回默认全局概览 */
  static async getDashboardLayout(): Promise<DashboardLayout> {
    const raw = await request<any>('/dashboard/layout')
    return normalizeDashboardLayout(raw)
  }

  /** 保存仪表盘布局到运行时设置 */
  static async saveDashboardLayout(layout: DashboardLayout): Promise<void> {
    await request('/dashboard/layout', {
      method: 'PUT',
      data: layout
    })
  }

  /** 仪表盘预设模板列表 */
  static async getDashboardTemplates(): Promise<DashboardTemplate[]> {
    const rows = await requestWithDefault<any[]>('/dashboard/templates', [])
    if (!Array.isArray(rows)) {
      return []
    }
    return rows.map((raw) => ({
      id: String(raw?.id ?? ''),
      name: String(raw?.name ?? ''),
      description: String(raw?.description ?? ''),
      layout: normalizeDashboardLayout(raw?.layout)
    })).filter((t) => t.id)
  }

  /** 时段洞察事实（无 AI）：本时段 vs 上一同等时段 */
  static async getPeriodInsight(hours: number = 24): Promise<PeriodInsight | null> {
    try {
      const raw = await request<any>(`/insights/period?hours=${hours}`)
      return normalizePeriodInsight(raw, hours)
    } catch (error) {
      if (isQueryTooLargeError(error)) {
        throw error
      }
      return null
    }
  }

  /** 时段洞察 AI 小结 */
  static async explainPeriod(hours: number = 24): Promise<AiExplainResult | null> {
    try {
      return await request(`/insights/period/explain?hours=${hours}`, {
        method: 'POST',
        timeout: 60000
      })
    } catch {
      return null
    }
  }

  /** 错误分析一键解读 */
  static async explainErrors(hours: number = 24): Promise<AiExplainResult | null> {
    try {
      return await request(`/errors/explain?hours=${hours}`, {
        method: 'POST',
        timeout: 60000
      })
    } catch {
      return null
    }
  }

  /** 拓扑调用链路解读 */
  static async explainDependency(source: string, target: string, hours: number = 24): Promise<AiExplainResult | null> {
    try {
      const qs = new URLSearchParams({
        source,
        target,
        hours: String(hours)
      })
      return await request(`/dependencies/explain?${qs.toString()}`, {
        method: 'POST',
        timeout: 60000
      })
    } catch {
      return null
    }
  }
}

/** 仪表盘单个面板 */
export interface DashboardPanel {
  id: string
  type: string
  x: number
  y: number
  w: number
  h: number
  visible: boolean
}

/** 仪表盘布局 */
export interface DashboardLayout {
  templateId?: string
  panels: DashboardPanel[]
}

/** 仪表盘预设模板 */
export interface DashboardTemplate {
  id: string
  name: string
  description: string
  layout: DashboardLayout
}

function normalizeDashboardLayout(raw: any): DashboardLayout {
  const panelsRaw = Array.isArray(raw?.panels) ? raw.panels : []
  const panels: DashboardPanel[] = panelsRaw.map((p: any) => ({
    id: String(p?.id ?? ''),
    type: String(p?.type ?? ''),
    x: Number(p?.x ?? 0),
    y: Number(p?.y ?? 0),
    w: Math.max(1, Number(p?.w ?? 1)),
    h: Math.max(1, Number(p?.h ?? 1)),
    visible: p?.visible !== false
  })).filter((p: DashboardPanel) => p.id && p.type)
  return {
    templateId: raw?.templateId != null ? String(raw.templateId) : undefined,
    panels
  }
}

/** 时段洞察跳转提示 */
export interface PeriodInsightLink {
  path: string
  query?: Record<string, string | number>
  traceId?: string
}

/** GET /insights/period 事实体（schemaVersion=1） */
export interface PeriodInsight {
  schemaVersion: number
  hours: number
  compare: boolean
  headline: string
  window: { fromEpochMs: number; toEpochMs: number; from: string; to: string } | null
  previousWindow: { fromEpochMs: number; toEpochMs: number; from: string; to: string } | null
  current: PeriodInsightSnapshot | null
  previous: PeriodInsightSnapshot | null
  delta: PeriodInsightDelta | null
  links: {
    errorAnalysis?: PeriodInsightLink
    errorTraces?: PeriodInsightLink
    sampleSlowTrace?: PeriodInsightLink
    sampleErrorTrace?: PeriodInsightLink
    hotEdge?: PeriodInsightLink
  }
}

export interface PeriodInsightSnapshot {
  spanCount: number
  errorSpanCount: number
  errorServices: Array<{ serviceName: string; errorSpans: number; totalSpans?: number }>
  slowServices: Array<{ serviceName: string; p95Ms: number; avgMs?: number; spanCount?: number }>
  hotEdges: Array<{ sourceService: string; targetService: string; callCount: number }>
  sampleErrorTraceIds: string[]
  sampleSlowTraceIds: string[]
}

export interface PeriodInsightDelta {
  errorSpanCount: number
  spanCount: number
  errorServiceCount: number
  newErrorServices: string[]
}

function normalizePeriodLink(raw: any): PeriodInsightLink | undefined {
  if (!raw || typeof raw !== 'object' || !raw.path) return undefined
  const queryRaw = raw.query && typeof raw.query === 'object' ? raw.query : undefined
  const query: Record<string, string | number> = {}
  if (queryRaw) {
    for (const [k, v] of Object.entries(queryRaw)) {
      if (v == null) continue
      query[k] = typeof v === 'number' ? v : String(v)
    }
  }
  return {
    path: String(raw.path),
    query: Object.keys(query).length ? query : undefined,
    traceId: raw.traceId ? String(raw.traceId) : undefined
  }
}

function normalizePeriodSnapshot(raw: any): PeriodInsightSnapshot | null {
  if (!raw || typeof raw !== 'object') return null
  return {
    spanCount: Number(raw.spanCount ?? 0),
    errorSpanCount: Number(raw.errorSpanCount ?? 0),
    errorServices: Array.isArray(raw.errorServices)
      ? raw.errorServices.map((r: any) => ({
          serviceName: String(r.serviceName ?? ''),
          errorSpans: Number(r.errorSpans ?? 0),
          totalSpans: r.totalSpans != null ? Number(r.totalSpans) : undefined
        }))
      : [],
    slowServices: Array.isArray(raw.slowServices)
      ? raw.slowServices.map((r: any) => ({
          serviceName: String(r.serviceName ?? ''),
          p95Ms: Number(r.p95Ms ?? 0),
          avgMs: r.avgMs != null ? Number(r.avgMs) : undefined,
          spanCount: r.spanCount != null ? Number(r.spanCount) : undefined
        }))
      : [],
    hotEdges: Array.isArray(raw.hotEdges)
      ? raw.hotEdges.map((r: any) => ({
          sourceService: String(r.sourceService ?? ''),
          targetService: String(r.targetService ?? ''),
          callCount: Number(r.callCount ?? 0)
        }))
      : [],
    sampleErrorTraceIds: Array.isArray(raw.sampleErrorTraceIds)
      ? raw.sampleErrorTraceIds.map(String)
      : [],
    sampleSlowTraceIds: Array.isArray(raw.sampleSlowTraceIds)
      ? raw.sampleSlowTraceIds.map(String)
      : []
  }
}

function normalizePeriodInsight(raw: any, hours: number): PeriodInsight {
  const linksRaw = raw?.links && typeof raw.links === 'object' ? raw.links : {}
  const deltaRaw = raw?.delta && typeof raw.delta === 'object' ? raw.delta : null
  return {
    schemaVersion: Number(raw?.schemaVersion ?? 1),
    hours: Number(raw?.hours ?? hours),
    compare: Boolean(raw?.compare),
    headline: String(raw?.headline ?? ''),
    window: raw?.window ?? null,
    previousWindow: raw?.previousWindow ?? null,
    current: normalizePeriodSnapshot(raw?.current),
    previous: normalizePeriodSnapshot(raw?.previous),
    delta: deltaRaw
      ? {
          errorSpanCount: Number(deltaRaw.errorSpanCount ?? 0),
          spanCount: Number(deltaRaw.spanCount ?? 0),
          errorServiceCount: Number(deltaRaw.errorServiceCount ?? 0),
          newErrorServices: Array.isArray(deltaRaw.newErrorServices)
            ? deltaRaw.newErrorServices.map(String)
            : []
        }
      : null,
    links: {
      errorAnalysis: normalizePeriodLink(linksRaw.errorAnalysis),
      errorTraces: normalizePeriodLink(linksRaw.errorTraces),
      sampleSlowTrace: normalizePeriodLink(linksRaw.sampleSlowTrace),
      sampleErrorTrace: normalizePeriodLink(linksRaw.sampleErrorTrace),
      hotEdge: normalizePeriodLink(linksRaw.hotEdge)
    }
  }
}

/** 服务 SLO 配置 */
export interface ServiceSlo {
  serviceName: string
  targetAvailability: number
  windowHours: number
}

/** 错误预算快照 */
export interface SloBudget {
  service: string
  target: number
  actualAvailability: number
  budgetTotal: number
  budgetConsumed: number
  budgetRemaining: number
  status: 'healthy' | 'warning' | 'exhausted' | string
  burnRate: number
  estimatedExhaustion: string
  windowHours?: number
  elapsedHours?: number
  totalCount?: number
  errorCount?: number
}

function normalizeSlo(raw: any): ServiceSlo {
  return {
    serviceName: String(raw?.serviceName ?? ''),
    targetAvailability: Number(raw?.targetAvailability ?? 0.999),
    windowHours: Number(raw?.windowHours ?? 720)
  }
}

function normalizeSloBudget(raw: any): SloBudget {
  return {
    service: String(raw?.service ?? ''),
    target: Number(raw?.target ?? 0),
    actualAvailability: Number(raw?.actualAvailability ?? 0),
    budgetTotal: Number(raw?.budgetTotal ?? 0),
    budgetConsumed: Number(raw?.budgetConsumed ?? 0),
    budgetRemaining: Number(raw?.budgetRemaining ?? 0),
    status: String(raw?.status ?? ''),
    burnRate: Number(raw?.burnRate ?? 0),
    estimatedExhaustion: String(raw?.estimatedExhaustion ?? ''),
    windowHours: raw?.windowHours != null ? Number(raw.windowHours) : undefined,
    elapsedHours: raw?.elapsedHours != null ? Number(raw.elapsedHours) : undefined,
    totalCount: raw?.totalCount != null ? Number(raw.totalCount) : undefined,
    errorCount: raw?.errorCount != null ? Number(raw.errorCount) : undefined
  }
}

/** AI 证据跳转 */
export interface AiEvidenceNav {
  kind: 'span' | 'trace' | 'traces' | 'topology' | 'error-analysis'
  traceId?: string
  spanId?: string
  service?: string
  q?: string
  status?: string
  hours?: number
  source?: string
  target?: string
}

/** AI 证据项 */
export interface AiEvidence {
  type?: string
  ref?: string
  label?: string
  reason?: string
  nav?: AiEvidenceNav
  /** Trace 对比证据字段 */
  span?: string
  service?: string
  durationA?: number
  durationB?: number
  delta?: number
  analysis?: string
}

/** schemaVersion=1 结构化解读（仍含 markdown 兼容字段） */
export interface AiExplainResult {
  schemaVersion?: number
  kind?: string
  degraded: boolean
  structured?: boolean
  summary?: string
  evidence?: AiEvidence[]
  suggestions?: string[]
  markdown: string
  message?: string
  model?: string
  provider?: string
  statusLabel?: string
  reason?: string
  traceId?: string
  hours?: number
  source?: string
  target?: string
}

/** Trace 对比解读（compare-traces） */
export interface AiCompareResult extends AiExplainResult {
  traceIdA?: string
  traceIdB?: string
}

/** 设置页里的一条通知渠道（不含密钥明文） */
export interface AlertChannelView {
  id: string
  type: string
  enabled: boolean
  name?: string
  webhookUrl?: string
  secretConfigured?: boolean
  tokenConfigured?: boolean
  serverUrl?: string
  smtpHost?: string
  smtpPort?: number
  smtpUsername?: string
  passwordConfigured?: boolean
  smtpFrom?: string
  smtpTo?: string
  startTls?: boolean
  ssl?: boolean
}

/** 告警组合条件（全部成立才推送） */
export interface AlertConditionView {
  metric: string
  operator: string
  threshold: number
}

/** GET /settings 脱敏视图 */
export interface RuntimeSettingsView {
  settingsPath?: string
  alert: {
    enabled: boolean
    webhookUrl: string
    metric: string
    threshold: number
    conditions?: AlertConditionView[]
    windowMinutes: number
    cooldownMinutes: number
    quietHoursEnabled?: boolean
    quietHoursStart?: string
    quietHoursEnd?: string
    quietHoursZone?: string
    escalation?: {
      enabled: boolean
      afterMinutes: number
      channelId: string
    }
    email: {
      enabled: boolean
      host: string
      port: number
      username: string
      passwordConfigured: boolean
      from: string
      to: string
      startTls: boolean
      ssl: boolean
    }
    channels?: AlertChannelView[]
  }
  channels?: AlertChannelView[]
  ai: {
    enabled: boolean
    provider: string
    baseUrl: string
    apiKeyConfigured: boolean
    model: string
    timeoutMs: number
    maxInputSpans: number
    maxTokens: number
    attachToAlerts: boolean
    alertMaxPerHour: number
    periodMaxPerHour: number
  }
  redaction?: {
    maskSqlLiterals: boolean
    maskRedisKeys: boolean
    maskMessagingDestinations: boolean
  }
}

/** PUT /settings 请求体 */
export interface RuntimeSettingsSaveBody {
  channels?: Array<Record<string, unknown>>
  alert: {
    enabled: boolean
    webhookUrl: string
    metric: string
    threshold: number
    conditions: AlertConditionView[]
    windowMinutes: number
    cooldownMinutes: number
    quietHoursEnabled: boolean
    quietHoursStart: string
    quietHoursEnd: string
    quietHoursZone: string
    escalation?: {
      enabled: boolean
      afterMinutes: number
      channelId: string
    }
    email: {
      enabled: boolean
      host: string
      port: number
      username: string
      password: string
      from: string
      to: string
      startTls: boolean
      ssl: boolean
    }
  }
  ai: {
    enabled: boolean
    provider: string
    baseUrl: string
    apiKey: string
    model: string
    timeoutMs: number
    maxInputSpans: number
    maxTokens: number
    attachToAlerts: boolean
    alertMaxPerHour: number
    periodMaxPerHour: number
  }
  redaction?: {
    maskSqlLiterals: boolean
    maskRedisKeys: boolean
    maskMessagingDestinations: boolean
  }
}

export { apiClient }

export type {
  AxiosRequestConfig,
  AxiosResponse,
  AxiosError
}
