import { buildQueryString, requestApi } from './client'
import type {
  AlertPageResult,
  ApiKeyView,
  AuditLogDetail,
  AuditLogItem,
  BreakerSnapshot,
  ChannelProbeResult,
  ChannelView,
  CreateApiKeyPayload,
  CreateApiKeyResponse,
  CreateChannelPayload,
  CreateRoutePayload,
  MetricsOverviewResponse,
  MockProfilePayload,
  MockProfileResult,
  PageResult,
  RouteView,
  UpdateApiKeyPayload,
  UpdateChannelPayload,
  UpdateRoutePayload
} from '@/types/api'

// ==================== 渠道管理 ====================
export const fetchChannels = () =>
  requestApi<ChannelView[]>('/api/admin/channels')

export const createChannel = (payload: CreateChannelPayload) =>
  requestApi<ChannelView>('/api/admin/channels', {
    method: 'POST',
    body: JSON.stringify(payload)
  })

export const updateChannel = (id: number, payload: UpdateChannelPayload) =>
  requestApi<ChannelView>(`/api/admin/channels/${id}`, {
    method: 'PUT',
    body: JSON.stringify(payload)
  })

export const deleteChannel = (id: number) =>
  requestApi<{ deletedId: number; providerCode: string }>(`/api/admin/channels/${id}`, {
    method: 'DELETE'
  })

export const probeChannel = (id: number) =>
  requestApi<ChannelProbeResult>(`/api/admin/channels/${id}/probe`, {
    method: 'POST'
  })

export const resetChannelCircuit = (id: number) =>
  requestApi<BreakerSnapshot>(`/api/admin/channels/${id}/circuit/reset`, {
    method: 'POST'
  })

export const fetchMockProfile = (params: { channelId?: number; providerCode?: string }) =>
  requestApi<MockProfileResult>(`/api/admin/mock/profile${buildQueryString(params)}`)

export const applyMockProfile = (payload: MockProfilePayload) =>
  requestApi<MockProfileResult>('/api/admin/mock/profile', {
    method: 'POST',
    body: JSON.stringify(payload)
  })

// ==================== 访问凭证与配额 ====================
export const fetchApiKeys = () =>
  requestApi<ApiKeyView[]>('/api/admin/api-keys')

export const createApiKey = (payload: CreateApiKeyPayload) =>
  requestApi<CreateApiKeyResponse>('/api/admin/api-keys', {
    method: 'POST',
    body: JSON.stringify(payload)
  })

export const updateApiKey = (id: number, payload: UpdateApiKeyPayload) =>
  requestApi<ApiKeyView>(`/api/admin/api-keys/${id}`, {
    method: 'PUT',
    body: JSON.stringify(payload)
  })

export const resetApiKeyUsage = (id: number) =>
  requestApi<ApiKeyView>(`/api/admin/api-keys/${id}/reset-usage`, {
    method: 'POST'
  })

export const setApiKeyStatus = (id: number, status: 'ENABLED' | 'DISABLED') =>
  requestApi<ApiKeyView>(`/api/admin/api-keys/${id}/status`, {
    method: 'PATCH',
    body: JSON.stringify({ status })
  })

export const deleteApiKey = (id: number) =>
  requestApi<{ deletedId: number; tenantCode: string }>(`/api/admin/api-keys/${id}`, {
    method: 'DELETE'
  })

// ==================== 路由与回退规则 ====================
export const fetchRoutes = () =>
  requestApi<RouteView[]>('/api/admin/routes')

export const createRoute = (payload: CreateRoutePayload) =>
  requestApi<RouteView>('/api/admin/routes', {
    method: 'POST',
    body: JSON.stringify(payload)
  })

export const updateRoute = (id: number, payload: UpdateRoutePayload) =>
  requestApi<RouteView>(`/api/admin/routes/${id}`, {
    method: 'PUT',
    body: JSON.stringify(payload)
  })

export const deleteRoute = (id: number) =>
  requestApi<{ deletedId: number; logicalModel: string; providerId: number }>(`/api/admin/routes/${id}`, {
    method: 'DELETE'
  })

// ==================== 审计日志、告警与总览 ====================
export interface LogQueryParams {
  traceId?: string
  tenantName?: string
  channelId?: string | number
  model?: string
  statusCode?: number | string
  isFallback?: boolean | ''
  isCacheHit?: boolean | ''
  startTime?: string
  endTime?: string
  page?: number
  size?: number
}

export const fetchAuditLogs = (params: LogQueryParams) =>
  requestApi<PageResult<AuditLogItem>>(`/api/admin/logs${buildQueryString(params as Record<string, unknown>)}`)

export const fetchAuditLogDetail = (traceId: string) =>
  requestApi<AuditLogDetail>(`/api/admin/logs/${encodeURIComponent(traceId)}`)

export const fetchAlerts = (params: {
  acknowledged?: boolean | ''
  eventType?: string
  page?: number
  size?: number
}) =>
  requestApi<AlertPageResult>(`/api/admin/alerts${buildQueryString(params as Record<string, unknown>)}`)

export const acknowledgeAlert = (id: number) =>
  requestApi<{ id: number; acknowledged: boolean; acknowledgedAt: string }>(`/api/admin/alerts/${id}/ack`, {
    method: 'POST'
  })

export const fetchMetricsOverview = () =>
  requestApi<MetricsOverviewResponse>('/api/admin/metrics/overview')
