export interface ApiResponse<T> {
  code: number
  message: string
  data: T
  timestamp: string
}

export type CircuitState = 'CLOSED' | 'OPEN' | 'HALF_OPEN'
export type EntityStatus = 'ENABLED' | 'DISABLED'

// ==================== 渠道管理 ====================
export interface ChannelView {
  id: number
  providerCode: string
  providerName: string
  protocol: string
  baseUrl: string
  apiKeyConfigured: boolean
  weight: number
  priority: number
  connectTimeoutMs: number
  readTimeoutMs: number
  maxConnections: number
  status: EntityStatus
  circuitState: CircuitState
  failureRate30s: number
  windowTotal30s: number
  windowFailures30s: number
  consecutiveFailures: number
  remainingOpenMs: number
  lastStateChangeAt: string | null
  requests60s: number
  successRate60s: number
  avgTtftMs: number
  createdAt: string | null
  updatedAt: string | null
}

export interface CreateChannelPayload {
  providerCode: string
  providerName: string
  protocol?: string
  baseUrl: string
  apiKey?: string
  weight?: number
  priority?: number
  connectTimeoutMs?: number
  readTimeoutMs?: number
  maxConnections?: number
  status?: EntityStatus
}

export interface UpdateChannelPayload {
  providerName?: string
  protocol?: string
  baseUrl?: string
  apiKey?: string
  weight?: number
  priority?: number
  connectTimeoutMs?: number
  readTimeoutMs?: number
  maxConnections?: number
  status?: EntityStatus
}

export interface ChannelProbeResult {
  channelId: number
  providerCode: string
  baseUrl: string
  probeUrl: string
  reachable: boolean
  httpStatus: number | null
  latencyMs: number
  message: string
  checkedAt: string
}

export interface BreakerSnapshot {
  providerCode: string
  state: CircuitState
  windowTotal: number
  windowFailures: number
  failureRate: number
  consecutiveFailures: number
  remainingOpenMs: number
  lastStateChangeAt: string
}

export interface MockProfilePayload {
  channelId?: number
  providerCode?: string
  baseUrl?: string
  profile: 'NORMAL' | 'HIGH_LATENCY' | 'ERROR_503' | 'ERROR_500' | 'ERROR_429' | 'CUSTOM'
  ttftMs?: number
  hangMs?: number
  hangRate?: number
  errorRate?: number
  errorStatus?: number
  errorMessage?: string
}

export interface MockProfileResult {
  channelId: number | null
  providerCode: string
  targetUrl: string
  appliedProfile: string
  mockResponse: Record<string, unknown>
  updatedAt: string
}

// ==================== 访问凭证与配额 ====================
export interface ApiKeyView {
  id: number
  tenantCode: string
  tenantName: string
  apiKeyPrefix: string
  rpmLimit: number
  tpmLimit: number
  maxConcurrentStreams: number
  monthlyBudgetUsd: number
  spentUsd: number
  remainingBudgetUsd: number
  budgetResetAt: string | null
  status: EntityStatus
  remark: string | null
  createdAt: string | null
  updatedAt: string | null
}

export interface CreateApiKeyPayload {
  tenantCode?: string
  tenantName: string
  rpmLimit?: number
  tpmLimit?: number
  maxConcurrentStreams?: number
  monthlyBudgetUsd?: number
  remark?: string
}

export interface CreateApiKeyResponse {
  rawApiKey: string
  apiKey: ApiKeyView
}

export interface UpdateApiKeyPayload {
  tenantName?: string
  rpmLimit?: number
  tpmLimit?: number
  maxConcurrentStreams?: number
  monthlyBudgetUsd?: number
  status?: EntityStatus
  remark?: string
}

// ==================== 路由与回退规则 ====================
export interface ChannelRef {
  id: number
  providerCode: string
  providerName: string
  priority: number
  weight: number
  status: string
}

export interface RouteView {
  id: number
  logicalModel: string
  providerId: number
  providerCode: string
  providerName: string
  upstreamModel: string
  priority: number
  weight: number
  strategy: string
  primaryChannels: ChannelRef[]
  fallbackChannelIds: number[]
  fallbackChannels: ChannelRef[]
  inputPricePer1k: number
  outputPricePer1k: number
  cacheTtlSec: number
  ttftTimeoutMs: number
  status: EntityStatus
  createdAt: string | null
  updatedAt: string | null
}

export interface CreateRoutePayload {
  logicalModel: string
  providerId: number
  upstreamModel: string
  priority?: number
  weight?: number
  strategy?: string
  fallbackChannelIds?: number[]
  inputPricePer1k?: number
  outputPricePer1k?: number
  cacheTtlSec?: number
  ttftTimeoutMs?: number
  status?: EntityStatus
}

export interface UpdateRoutePayload extends Partial<CreateRoutePayload> {}

// ==================== 日志、告警与实时监控 ====================
export interface PageResult<T> {
  page: number
  size: number
  total: number
  totalPages: number
  items: T[]
}

export interface AuditLogItem {
  id: number
  requestId: string
  traceId: string | null
  tenantId: number | null
  tenantCode: string | null
  tenantName: string | null
  apiKeyPrefix: string | null
  requestedModel: string | null
  channelId: number | null
  resolvedProviderCode: string | null
  upstreamModel: string | null
  isStream: boolean
  isFallback: boolean
  isCacheHit: boolean
  statusCode: number
  finishReason: string | null
  ttftMs: number | null
  totalLatencyMs: number
  tpotMs: number
  promptTokens: number
  completionTokens: number
  totalTokens: number
  estimatedCostUsd: number
  errorCode: string | null
  errorMessage: string | null
  clientIp: string | null
  createdAt: string | null
}

export interface LatencyBreakdown {
  ttftMs: number | null
  generationLatencyMs: number
  totalLatencyMs: number
  tpotMs: number
}

export interface BillingDetail {
  promptTokens: number
  completionTokens: number
  totalTokens: number
  inputPricePer1k: number
  outputPricePer1k: number
  estimatedCostUsd: number
  cacheSavedUsd: number
}

export interface AuditLogDetail {
  attempts?: { provider: string; outcome: string; elapsedMs: number }[] | null
  id: number
  requestId: string
  traceId: string | null
  tenantId: number | null
  tenantCode: string | null
  tenantName: string | null
  apiKeyPrefix: string | null
  requestedModel: string | null
  channelId: number | null
  resolvedProviderCode: string | null
  upstreamModel: string | null
  isStream: boolean
  isFallback: boolean
  isCacheHit: boolean
  statusCode: number
  finishReason: string | null
  errorCode: string | null
  errorMessage: string | null
  clientIp: string | null
  createdAt: string | null
  latencyBreakdown: LatencyBreakdown
  billing: BillingDetail
}

export interface GatewayAlertEvent {
  id: number
  eventType: string
  severity: 'INFO' | 'WARN' | 'CRITICAL' | string
  providerCode: string | null
  tenantId: number | null
  requestId: string | null
  message: string
  detailsJson: string | null
  acknowledged: boolean
  acknowledgedAt: string | null
  createdAt: string | null
}

export interface AlertPageResult {
  page: number
  size: number
  total: number
  totalPages: number
  unacknowledgedCount: number
  items: GatewayAlertEvent[]
}

export interface TenantCostRank {
  tenantName: string
  tenantCode: string
  requests: number
  totalTokens: number
  costUsd: number
}

export interface MinuteTrendPoint {
  minute: string
  requests: number
  errors: number
  avgTtftMs: number
}

export interface MetricsOverviewResponse {
  generatedAt: string
  todayTotalRequests: number
  todaySuccessRequests: number
  successRate: number
  cacheHitRate: number
  fallbackRate: number
  todayTotalTokens: number
  todayTotalCostUsd: number
  estimatedCacheSavedUsd: number
  currentQps: number
  activeSseStreams: number
  unacknowledgedAlerts: number
  enabledChannels: number
  enabledApiKeys: number
  enabledModels: number
  topTenants: TenantCostRank[]
  trend15m: MinuteTrendPoint[]
}

export interface ChannelHealthPoint {
  providerCode: string
  circuitState: CircuitState
  breakerFailureRate: number
  consecutiveFailures: number
  remainingOpenMs: number
  successRate60s: number
  avgTtftMs: number
  requests60s: number
}

export interface SeriesPoint {
  time: string
  qps: number
  errors: number
  ttftP50: number
  ttftP95: number
  ttftP99: number
}

export interface RealtimeSnapshot {
  timestamp: string
  qps: number
  activeSseStreams: number
  ttftP50: number
  ttftP95: number
  ttftP99: number
  tpotMs: number
  errorRate: number
  cacheHitRate: number
  fallbackRate: number
  windowRequests60s: number
  channels: ChannelHealthPoint[]
  series: SeriesPoint[]
}
