import axios from 'axios'

const UI_TOKEN_KEY = 'spring-insight-ui-token'
const UI_USER_KEY = 'spring-insight-ui-username'
const UI_ROLE_KEY = 'spring-insight-ui-role'

const authClient = axios.create({
  baseURL: '/api/v1/auth',
  timeout: 10000,
  headers: { 'Content-Type': 'application/json' }
})

/**
 * @returns 本地保存的 UI 会话 token
 */
export function getUiToken(): string {
  return localStorage.getItem(UI_TOKEN_KEY) || ''
}

/**
 * @param token 会话 token；空则清除
 */
export function setUiToken(token: string) {
  if (!token) {
    localStorage.removeItem(UI_TOKEN_KEY)
    localStorage.removeItem(UI_USER_KEY)
    localStorage.removeItem(UI_ROLE_KEY)
    return
  }
  localStorage.setItem(UI_TOKEN_KEY, token)
}

/**
 * @returns admin 或 viewer；没有则空串
 */
export function getUiRole(): string {
  return localStorage.getItem(UI_ROLE_KEY) || ''
}

/**
 * @param role 登录角色
 */
export function setUiRole(role: string) {
  const value = role === 'viewer' ? 'viewer' : role === 'admin' ? 'admin' : ''
  if (!value) {
    localStorage.removeItem(UI_ROLE_KEY)
    return
  }
  localStorage.setItem(UI_ROLE_KEY, value)
}

/**
 * @returns 当前是否只读账号
 */
export function isViewer(): boolean {
  return getUiRole() === 'viewer'
}

/**
 * @returns 最近一次成功登录的用户名
 */
export function getUiUsername(): string {
  return localStorage.getItem(UI_USER_KEY) || ''
}

/**
 * @param username 登录用户名
 */
export function setUiUsername(username: string) {
  const value = (username || '').trim()
  if (!value) {
    localStorage.removeItem(UI_USER_KEY)
    return
  }
  localStorage.setItem(UI_USER_KEY, value)
}

/**
 * 查询 Server 是否启用 UI 登录，以及当前本地 token 是否仍有效。
 */
export async function fetchAuthStatus(): Promise<{
  uiAuthEnabled: boolean
  ingestAuthEnabled: boolean
  ingestTokenHashed: boolean
  ingestTokenConfigured: boolean
  uiUsername: string
  uiPasswordConfigured: boolean
  authenticated: boolean
  viewerEnabled: boolean
  viewerActive: boolean
  viewerUsername: string
  viewerPasswordConfigured: boolean
  role: string
}> {
  const token = getUiToken()
  const { data } = await authClient.get('/status', {
    headers: token ? { Authorization: `Bearer ${token}` } : undefined
  })
  const uiAuthEnabled = !!data.uiAuthEnabled
  const role = data.role === 'viewer' ? 'viewer' : data.role === 'admin' ? 'admin' : ''
  if (role) setUiRole(role)
  return {
    uiAuthEnabled,
    ingestAuthEnabled: !!data.ingestAuthEnabled,
    ingestTokenHashed: !!data.ingestTokenHashed,
    ingestTokenConfigured: !!data.ingestTokenConfigured,
    uiUsername: String(data.uiUsername || 'admin'),
    uiPasswordConfigured: !!data.uiPasswordConfigured,
    viewerEnabled: !!data.viewerEnabled,
    viewerActive: !!data.viewerActive,
    viewerUsername: String(data.viewerUsername || 'viewer'),
    viewerPasswordConfigured: !!data.viewerPasswordConfigured,
    role,
    // 未开登录视为已通过；开了登录则以服务端校验为准（缺字段时回退为「有本地 token」）
    authenticated: uiAuthEnabled
      ? data.authenticated === true
      : true
  }
}

/**
 * 登录并保存 token。
 */
export async function login(username: string, password: string): Promise<void> {
  const { data } = await authClient.post('/login', { username, password })
  if (!data?.success) {
    throw new Error(data?.message || '登录失败')
  }
  if (data.uiAuthEnabled === false) {
    setUiToken('')
    setUiUsername('')
    return
  }
  if (!data.token) {
    throw new Error(data?.message || '未返回 token')
  }
  setUiToken(data.token)
  setUiUsername(username)
  setUiRole(data.role === 'viewer' ? 'viewer' : 'admin')
}

/**
 * 注销本地会话。
 */
export async function logout(): Promise<void> {
  const token = getUiToken()
  try {
    if (token) {
      await authClient.post('/logout', null, {
        headers: { Authorization: `Bearer ${token}` }
      })
    }
  } finally {
    setUiToken('')
    setUiUsername('')
  }
}
