import type { ApiResponse } from '@/types/api'

export class ApiClientError extends Error {
  status: number
  code: number

  constructor(message: string, status = 500, code = -1) {
    super(message)
    this.name = 'ApiClientError'
    this.status = status
    this.code = code
  }
}

export async function requestApi<T>(
  url: string,
  options: RequestInit = {}
): Promise<T> {
  const headers = new Headers(options.headers)
  headers.set('X-Prism-UI', '1')
  if (options.body && !headers.has('Content-Type')) {
    headers.set('Content-Type', 'application/json')
  }

  const response = await fetch(url, {
    ...options,
    headers
  })

  const rawText = await response.text()
  let parsed: ApiResponse<T> | null = null
  if (rawText) {
    try {
      parsed = JSON.parse(rawText) as ApiResponse<T>
    } catch {
      parsed = null
    }
  }

  if (response.status === 401) window.dispatchEvent(new Event('expired'))
  if (response.status === 403) throw new ApiClientError('当前角色无权执行此操作', 403)
  if (!response.ok) {
    const msg = parsed?.message || `请求失败 (HTTP ${response.status})`
    throw new ApiClientError(msg, response.status, parsed?.code ?? response.status)
  }

  if (!parsed) {
    throw new ApiClientError('服务端返回非 JSON 响应', response.status, -1)
  }

  if (parsed.code !== 0) {
    throw new ApiClientError(parsed.message || '业务处理失败', response.status, parsed.code)
  }

  return parsed.data
}

export function buildQueryString(params: Record<string, unknown>): string {
  const qs = new URLSearchParams()
  for (const [key, val] of Object.entries(params)) {
    if (val === undefined || val === null || val === '') continue
    qs.set(key, String(val))
  }
  const str = qs.toString()
  return str ? `?${str}` : ''
}
