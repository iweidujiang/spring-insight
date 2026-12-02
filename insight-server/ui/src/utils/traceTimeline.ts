/** 将扁平 Span 列表整理为瀑布图行（按开始时间排序，并计算相对偏移与树深度） */

import { normalizeSqlFingerprint } from './sqlFingerprint'

export interface TraceSpanLike {
  traceId?: string
  spanId?: string
  parentSpanId?: string | null
  serviceName?: string
  operationName?: string
  spanKind?: string
  component?: string
  endpoint?: string
  startTime?: number
  endTime?: number
  durationMs?: number
  statusCode?: string
  success?: boolean
  errorCode?: string
  errorMessage?: string
  remoteService?: string
  remoteEndpoint?: string
  tags?: Record<string, string>
}

export interface WaterfallRow {
  span: TraceSpanLike
  depth: number
  offsetMs: number
  durationMs: number
  offsetPct: number
  widthPct: number
  color: string
  isError: boolean
  /** 是否落在「最晚结束叶子 → 根」的关键路径上 */
  isOnCriticalPath: boolean
}

export interface TraceTimelineModel {
  rows: WaterfallRow[]
  minStart: number
  maxEnd: number
  totalDurationMs: number
  serviceCount: number
  errorCount: number
  tickMarks: number[]
  criticalPathIds: string[]
}

const SERVICE_COLORS = [
  '#0f766e', '#15803d', '#0d9488', '#1d4ed8',
  '#b45309', '#b91c1c', '#047857', '#c2410c'
]

function n(v: unknown, fallback = 0): number {
  const x = Number(v)
  return Number.isFinite(x) ? x : fallback
}

function isError(span: TraceSpanLike): boolean {
  if (span.success === false) return true
  const code = (span.statusCode || '').toUpperCase()
  return code !== '' && code !== 'OK' && code !== '0' && code !== '200'
}

/** 规范化 spanKind，未知时返回空串 */
export function normalizeSpanKind(kind: unknown): string {
  const k = String(kind || '').trim().toUpperCase()
  return k || ''
}

/**
 * 瀑布左侧操作文案：保留原始 operationName；
 * CLIENT 且有 remoteService 时追加「 → 下游」，便于区分网关同名 SERVER/CLIENT。
 */
export function formatWaterfallOpLabel(span: TraceSpanLike): string {
  const op = String(span.operationName || '').trim() || '-'
  const kind = normalizeSpanKind(span.spanKind)
  if (kind !== 'CLIENT') {
    return op
  }
  const remote = String(span.remoteService || '').trim()
  if (!remote || remote === 'unknown') {
    return op
  }
  // 操作名已含目标服务时不再重复（如 Feign：GET sca-product/...）
  if (op.toLowerCase().includes(remote.toLowerCase())) {
    return op
  }
  return `${op} → ${remote}`
}

/**
 * 从 Span tags 取 SQL 原文（db.sql），压成单行。
 */
export function rawSqlFromSpan(span: TraceSpanLike): string {
  const tags = span.tags
  if (!tags || typeof tags !== 'object') return ''
  const sql = String(tags['db.sql'] ?? tags.sql ?? '').trim()
  return sql ? sql.replace(/\s+/g, ' ') : ''
}

/**
 * 瀑布图用的 SQL 截断预览；无 SQL 时返回空串。
 */
export function sqlPreviewFromSpan(span: TraceSpanLike, maxLen = 72): string {
  const sql = rawSqlFromSpan(span)
  if (!sql) return ''
  const limit = Math.max(16, maxLen)
  if (sql.length <= limit) return sql
  return `${sql.slice(0, limit - 1)}…`
}

/**
 * SQL 类型标签：优先 db.sql_type，否则从 SQL 头推断。
 */
export function sqlTypeFromSpan(span: TraceSpanLike): string {
  const tags = span.tags
  if (tags && typeof tags === 'object') {
    const typed = String(tags['db.sql_type'] ?? '').trim().toUpperCase()
    if (typed) return typed
  }
  const sql = rawSqlFromSpan(span)
  if (!sql) return ''
  const head = sql.split(/\s+/, 1)[0]?.toUpperCase() || ''
  if (['SELECT', 'INSERT', 'UPDATE', 'DELETE', 'MERGE', 'CALL', 'WITH'].includes(head)) {
    return head
  }
  return ''
}

/**
 * 仅关键路径时过滤瀑布行；关闭时原样返回。
 */
export function filterWaterfallRows(
  rows: WaterfallRow[],
  criticalOnly: boolean
): WaterfallRow[] {
  if (!criticalOnly) return rows
  return rows.filter((r) => r.isOnCriticalPath)
}

/** 根据 parentSpanId 计算深度；找不到父节点时深度为 0 */
function computeDepths(spans: TraceSpanLike[]): Map<string, number> {
  const byId = new Map<string, TraceSpanLike>()
  spans.forEach((s) => {
    if (s.spanId) byId.set(s.spanId, s)
  })
  const depthCache = new Map<string, number>()

  const depthOf = (spanId: string, visiting: Set<string>): number => {
    if (depthCache.has(spanId)) return depthCache.get(spanId)!
    if (visiting.has(spanId)) return 0
    visiting.add(spanId)
    const span = byId.get(spanId)
    if (!span || !span.parentSpanId || !byId.has(span.parentSpanId)) {
      depthCache.set(spanId, 0)
      return 0
    }
    const d = depthOf(span.parentSpanId, visiting) + 1
    depthCache.set(spanId, d)
    return d
  }

  spans.forEach((s) => {
    if (s.spanId) depthOf(s.spanId, new Set())
  })
  return depthCache
}

/** 取结束最晚的叶子，沿 parent 回溯到根，得到关键路径 */
function computeCriticalPathIds(spans: TraceSpanLike[]): Set<string> {
  const byId = new Map<string, TraceSpanLike>()
  const childCount = new Map<string, number>()
  spans.forEach((s) => {
    if (s.spanId) byId.set(s.spanId, s)
    if (s.parentSpanId) {
      childCount.set(s.parentSpanId, (childCount.get(s.parentSpanId) || 0) + 1)
    }
  })

  let leaf: TraceSpanLike | null = null
  let leafEnd = -1
  for (const s of spans) {
    if (!s.spanId) continue
    const kids = childCount.get(s.spanId) || 0
    if (kids > 0) continue
    const end = n(s.endTime, n(s.startTime) + n(s.durationMs))
    if (end >= leafEnd) {
      leafEnd = end
      leaf = s
    }
  }
  if (!leaf && spans.length) {
    leaf = spans.reduce((a, b) =>
      n(a.endTime, n(a.startTime) + n(a.durationMs)) >= n(b.endTime, n(b.startTime) + n(b.durationMs))
        ? a : b)
  }

  const path = new Set<string>()
  let cur: TraceSpanLike | undefined | null = leaf
  const guard = new Set<string>()
  while (cur?.spanId && !guard.has(cur.spanId)) {
    guard.add(cur.spanId)
    path.add(cur.spanId)
    cur = cur.parentSpanId ? byId.get(cur.parentSpanId) : null
  }
  return path
}

export function buildTraceTimeline(rawSpans: TraceSpanLike[]): TraceTimelineModel {
  const spans = (rawSpans || []).map((s) => ({ ...s }))
  if (spans.length === 0) {
    return {
      rows: [],
      minStart: 0,
      maxEnd: 0,
      totalDurationMs: 0,
      serviceCount: 0,
      errorCount: 0,
      tickMarks: [0],
      criticalPathIds: []
    }
  }

  spans.forEach((s) => {
    const start = n(s.startTime)
    let duration = n(s.durationMs)
    if (duration <= 0 && s.endTime != null) {
      duration = Math.max(0, n(s.endTime) - start)
    }
    if (duration <= 0) duration = 1
    s.startTime = start
    s.durationMs = duration
    if (s.endTime == null) s.endTime = start + duration
  })

  spans.sort((a, b) => n(a.startTime) - n(b.startTime) || String(a.spanId).localeCompare(String(b.spanId)))

  const minStart = Math.min(...spans.map((s) => n(s.startTime)))
  const maxEnd = Math.max(...spans.map((s) => n(s.endTime, n(s.startTime) + n(s.durationMs))))
  const totalDurationMs = Math.max(1, maxEnd - minStart)
  const depths = computeDepths(spans)
  const critical = computeCriticalPathIds(spans)

  const serviceIndex = new Map<string, number>()
  spans.forEach((s) => {
    const name = s.serviceName || 'unknown'
    if (!serviceIndex.has(name)) serviceIndex.set(name, serviceIndex.size)
  })

  const rows: WaterfallRow[] = spans.map((span) => {
    const offsetMs = Math.max(0, n(span.startTime) - minStart)
    const durationMs = Math.max(1, n(span.durationMs))
    const svc = span.serviceName || 'unknown'
    const color = SERVICE_COLORS[(serviceIndex.get(svc) || 0) % SERVICE_COLORS.length]
    return {
      span,
      depth: span.spanId ? (depths.get(span.spanId) || 0) : 0,
      offsetMs,
      durationMs,
      offsetPct: (offsetMs / totalDurationMs) * 100,
      widthPct: Math.max(0.4, (durationMs / totalDurationMs) * 100),
      color,
      isError: isError(span),
      isOnCriticalPath: !!(span.spanId && critical.has(span.spanId))
    }
  })

  const tickCount = 5
  const tickMarks: number[] = []
  for (let i = 0; i <= tickCount; i++) {
    tickMarks.push(Math.round((totalDurationMs * i) / tickCount))
  }

  return {
    rows,
    minStart,
    maxEnd,
    totalDurationMs,
    serviceCount: serviceIndex.size,
    errorCount: rows.filter((r) => r.isError).length,
    tickMarks,
    criticalPathIds: [...critical]
  }
}

export function formatDuration(ms: number): string {
  if (!Number.isFinite(ms)) return '-'
  if (ms < 1) return '<1ms'
  if (ms < 1000) return `${Math.round(ms)}ms`
  if (ms < 10_000) return `${(ms / 1000).toFixed(2)}s`
  return `${(ms / 1000).toFixed(1)}s`
}

/** Trace 对比：按服务+操作聚合后的差分行 */
export interface OpDiffRow {
  serviceName: string
  operationName: string
  leftCount: number
  rightCount: number
  leftMaxMs: number
  rightMaxMs: number
  /** rightMax - leftMax */
  deltaMs: number
  onlyLeft: boolean
  onlyRight: boolean
}

type OpAgg = { count: number; maxMs: number }

function aggregateByOp(spans: TraceSpanLike[]): Map<string, OpAgg> {
  const map = new Map<string, OpAgg>()
  for (const s of spans) {
    const svc = String(s.serviceName || '').trim() || 'unknown'
    const op = String(s.operationName || '').trim() || '(unknown)'
    const key = `${svc}\0${op}`
    const dur = Math.max(0, n(s.durationMs))
    const cur = map.get(key)
    if (!cur) {
      map.set(key, { count: 1, maxMs: dur })
    } else {
      cur.count += 1
      if (dur > cur.maxMs) cur.maxMs = dur
    }
  }
  return map
}

/**
 * 对比两条 Trace 的操作耗时（按 service + operationName 聚合，取 max）。
 * 按 |delta| 降序，便于一眼看到变慢/变快的操作。
 */
export function buildOpDurationDiff(
  leftSpans: TraceSpanLike[],
  rightSpans: TraceSpanLike[],
  limit = 40
): OpDiffRow[] {
  const left = aggregateByOp(leftSpans || [])
  const right = aggregateByOp(rightSpans || [])
  const keys = new Set<string>([...left.keys(), ...right.keys()])
  const rows: OpDiffRow[] = []
  for (const key of keys) {
    const [serviceName, operationName] = key.split('\0')
    const l = left.get(key)
    const r = right.get(key)
    const leftMaxMs = l?.maxMs ?? 0
    const rightMaxMs = r?.maxMs ?? 0
    rows.push({
      serviceName,
      operationName,
      leftCount: l?.count ?? 0,
      rightCount: r?.count ?? 0,
      leftMaxMs,
      rightMaxMs,
      deltaMs: rightMaxMs - leftMaxMs,
      onlyLeft: !!l && !r,
      onlyRight: !!r && !l
    })
  }
  rows.sort((a, b) => Math.abs(b.deltaMs) - Math.abs(a.deltaMs))
  const max = Math.max(1, Math.min(limit, 100))
  return rows.length > max ? rows.slice(0, max) : rows
}

/**
 * 丢掉耗时差小于阈值的操作。阈值为 0 时原样返回。
 * 只出现在一侧时，差值就是该侧耗时。
 */
export function filterOpDiffByMinDelta(rows: OpDiffRow[], minDeltaMs: number): OpDiffRow[] {
  const min = Number.isFinite(minDeltaMs) ? Math.max(0, minDeltaMs) : 0
  if (min <= 0) return rows
  return rows.filter((row) => Math.abs(row.deltaMs) >= min)
}

const SQL_HEAD = /^(select|insert|update|delete|merge|with|call)\b/i
const QUERY_TAIL = /[?#].*$/
const EMAIL = /[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}/gi
const LONG_HEX = /\b[0-9a-f]{32,}\b/gi

/**
 * 对比摘要里的操作名：去掉查询串、邮箱和长串十六进制，SQL 字面量收成指纹。
 */
export function redactCompareOperation(name: string | null | undefined): string {
  let s = String(name || '').trim() || '(unknown)'
  if (SQL_HEAD.test(s)) {
    return normalizeSqlFingerprint(s) || '(sql)'
  }
  s = s.replace(QUERY_TAIL, '')
  s = s.replace(EMAIL, '***')
  s = s.replace(LONG_HEX, '***')
  s = s.replace(/\s+/g, ' ').trim()
  if (!s) return '(unknown)'
  if (s.length > 180) return `${s.slice(0, 179)}…`
  return s
}

/** 对比摘要一侧的规模，不含 Span 原文 */
export interface CompareSummarySide {
  traceId: string
  serviceCount: number
  spanCount: number
  durationMs: number
  errorCount: number
}

/**
 * 可下载的对比摘要。只保留服务、脱敏后的操作名和耗时差，不带 Tags / SQL / 错误堆栈。
 */
export function buildCompareSummaryExport(input: {
  traceA: CompareSummarySide
  traceB: CompareSummarySide
  ignoreBelowMs: number
  omittedCount: number
  rows: OpDiffRow[]
}): Record<string, unknown> {
  const ignore = Number.isFinite(input.ignoreBelowMs) ? Math.max(0, Math.round(input.ignoreBelowMs)) : 0
  return {
    kind: 'trace-compare-summary',
    schemaVersion: 1,
    exportedAt: new Date().toISOString(),
    ignoreBelowMs: ignore,
    omittedCount: Math.max(0, input.omittedCount || 0),
    note: '操作名已去掉查询参数和 SQL 字面量，不含 Tags 与错误详情',
    traceA: input.traceA,
    traceB: input.traceB,
    rows: (input.rows || []).map((row) => ({
      service: row.serviceName,
      operation: redactCompareOperation(row.operationName),
      aMaxMs: row.onlyRight ? null : Math.round(row.leftMaxMs),
      bMaxMs: row.onlyLeft ? null : Math.round(row.rightMaxMs),
      deltaMs: Math.round(row.deltaMs),
      aCount: row.leftCount,
      bCount: row.rightCount,
      presence: row.onlyLeft ? 'onlyA' : row.onlyRight ? 'onlyB' : 'both'
    }))
  }
}
