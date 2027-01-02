/**
 * ActiDuo 统一 API 请求封装层
 * - 自动从 localStorage 读取访问口令并注入 Authorization: Bearer <token>
 * - 当任意受保护接口返回 401 时，自动触发全局锁定回调
 */
export const API_URL = import.meta.env.VITE_API_URL || 'http://localhost:8080/api'
export const ACCESS_TOKEN_KEY = 'actiduo-access-token'

let unauthorizedHandler = null

export function setUnauthorizedHandler(handler) {
  unauthorizedHandler = handler
}

export function getStoredAccessToken() {
  try {
    return localStorage.getItem(ACCESS_TOKEN_KEY) || ''
  } catch {
    return ''
  }
}

export function setStoredAccessToken(token) {
  try {
    if (token) {
      localStorage.setItem(ACCESS_TOKEN_KEY, token)
    } else {
      localStorage.removeItem(ACCESS_TOKEN_KEY)
    }
  } catch {
    // 忽略浏览器隐私模式存储限制
  }
}

export function clearStoredAccessToken() {
  setStoredAccessToken('')
}

/**
 * 统一 fetch 封装：
 * @param {string} path 相对 API 路径（如 '/tasks'）
 * @param {RequestInit & { skipAuthLock?: boolean }} [options]
 */
export async function apiFetch(path, options = {}) {
  const { skipAuthLock = false, headers: customHeaders, ...rest } = options
  const headers = new Headers(customHeaders || {})
  const token = getStoredAccessToken()

  if (token && !headers.has('Authorization')) {
    headers.set('Authorization', `Bearer ${token}`)
  }

  const url = path.startsWith('http') ? path : `${API_URL}${path.startsWith('/') ? path : `/${path}`}`
  const res = await fetch(url, { ...rest, headers })

  if (res.status === 401 && !skipAuthLock) {
    clearStoredAccessToken()
    if (typeof unauthorizedHandler === 'function') {
      unauthorizedHandler()
    }
  }

  return res
}
