import { ref } from 'vue'
import { ApiService } from '../services/ApiService'

/** 与服务端预览打码一致：SQL 字面量、Redis key、消息目的地 */
export type PreviewPolicy = {
  maskSqlLiterals: boolean
  maskRedisKeys: boolean
  maskMessagingDestinations: boolean
}

const DEFAULT_POLICY: PreviewPolicy = {
  maskSqlLiterals: true,
  maskRedisKeys: true,
  maskMessagingDestinations: false
}

export const previewPolicy = ref<PreviewPolicy>({ ...DEFAULT_POLICY })

const SQL_QUOTED = /'(?:''|[^'])*'|"(?:\\"|[^"])*"/g
const SQL_NUMBER = /\b\d+(?:\.\d+)?\b/g

/**
 * 用设置接口里的开关覆盖内存策略；失败时保留默认。
 */
export async function loadPreviewPolicy(): Promise<PreviewPolicy> {
  try {
    const settings = await ApiService.getSettings()
    const raw = settings.redaction
    previewPolicy.value = {
      maskSqlLiterals: raw?.maskSqlLiterals !== false,
      maskRedisKeys: raw?.maskRedisKeys !== false,
      maskMessagingDestinations: !!raw?.maskMessagingDestinations
    }
  } catch {
    previewPolicy.value = { ...DEFAULT_POLICY }
  }
  return previewPolicy.value
}

/** 保存设置后立刻同步，避免各页还用旧开关 */
export function applyPreviewPolicy(policy: PreviewPolicy) {
  previewPolicy.value = { ...policy }
}

export function maskSql(sql: string | null | undefined, mask = previewPolicy.value.maskSqlLiterals): string {
  const text = String(sql || '')
  if (!text || !mask) return text
  return text.replace(SQL_QUOTED, '?').replace(SQL_NUMBER, '?')
}

export function maskRedisKey(key: string | null | undefined, mask = previewPolicy.value.maskRedisKeys): string {
  const text = String(key || '')
  if (!text || !mask) return text
  if (text.length <= 2) return '**'
  return `${text.charAt(0)}***${text.charAt(text.length - 1)}`
}

export function maskDestination(
  destination: string | null | undefined,
  mask = previewPolicy.value.maskMessagingDestinations
): string {
  const text = String(destination || '')
  if (!text || !mask) return text
  const dot = text.indexOf('.')
  if (dot <= 0) return text.length <= 2 ? '**' : `${text.charAt(0)}***`
  return `${text.slice(0, dot)}.***`
}
