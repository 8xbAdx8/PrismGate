<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  acknowledgeAlert,
  fetchAlerts,
  fetchAuditLogDetail,
  fetchAuditLogs,
  fetchChannels
} from '@/api/admin'
import { useRealtimeStore } from '@/stores/realtime'
import type {
  AuditLogDetail,
  AuditLogItem,
  ChannelView,
  GatewayAlertEvent
} from '@/types/api'
import { copyToClipboard, formatDateTime, formatNumber, formatUsd } from '@/utils/format'

const route = useRoute()
const realtimeStore = useRealtimeStore()

const activeTab = ref<'logs' | 'alerts'>(route.query.tab === 'alerts' ? 'alerts' : 'logs')
const channels = ref<ChannelView[]>([])

// ==================== 审计日志状态 ====================
const logsLoading = ref(false)
const logItems = ref<AuditLogItem[]>([])
const logTotal = ref(0)
const logQuery = reactive({
  traceId: (route.query.traceId as string) || '',
  tenantName: '',
  channelId: '' as string | number,
  model: '',
  statusCode: '' as string | number,
  isFallback: '' as boolean | '',
  isCacheHit: '' as boolean | '',
  timeRange: [] as string[],
  page: 1,
  size: 20
})

// Trace 详情抽屉
const drawerVisible = ref(false)
const detailLoading = ref(false)
const selectedDetail = ref<AuditLogDetail | null>(null)

const ttftRatioPercent = computed(() => {
  const b = selectedDetail.value?.latencyBreakdown
  if (!b || b.totalLatencyMs <= 0) return 0
  const ttft = Math.max(0, b.ttftMs ?? 0)
  return Math.min(100, Math.round((ttft / b.totalLatencyMs) * 1000) / 10)
})

const genRatioPercent = computed(() => {
  const b = selectedDetail.value?.latencyBreakdown
  if (!b || b.totalLatencyMs <= 0) return 0
  return Math.max(0, Math.round((100 - ttftRatioPercent.value) * 10) / 10)
})

// ==================== 告警中心状态 ====================
const alertsLoading = ref(false)
const alertItems = ref<GatewayAlertEvent[]>([])
const alertTotal = ref(0)
const unackedCount = ref(0)
const ackingId = ref<number | null>(null)
const alertQuery = reactive({
  acknowledged: '' as boolean | '',
  eventType: '',
  page: 1,
  size: 20
})

function statusTagType(code: number): 'success' | 'warning' | 'danger' | 'info' {
  if (code >= 200 && code < 300) return 'success'
  if (code === 429) return 'warning'
  if (code >= 400) return 'danger'
  return 'info'
}

function severityTagType(sev: string): 'danger' | 'warning' | 'info' {
  if (sev === 'CRITICAL') return 'danger'
  if (sev === 'WARN') return 'warning'
  return 'info'
}

async function loadLogs() {
  logsLoading.value = true
  try {
    const startTime = logQuery.timeRange?.[0] || undefined
    const endTime = logQuery.timeRange?.[1] || undefined
    const res = await fetchAuditLogs({
      traceId: logQuery.traceId.trim() || undefined,
      tenantName: logQuery.tenantName.trim() || undefined,
      channelId: logQuery.channelId || undefined,
      model: logQuery.model.trim() || undefined,
      statusCode: logQuery.statusCode === '' ? undefined : Number(logQuery.statusCode),
      isFallback: logQuery.isFallback === '' ? undefined : logQuery.isFallback,
      isCacheHit: logQuery.isCacheHit === '' ? undefined : logQuery.isCacheHit,
      startTime,
      endTime,
      page: logQuery.page,
      size: logQuery.size
    })
    logItems.value = res.items
    logTotal.value = res.total
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '加载审计日志失败')
  } finally {
    logsLoading.value = false
  }
}

function handleSearchLogs() {
  logQuery.page = 1
  loadLogs()
}

function handleResetLogs() {
  Object.assign(logQuery, {
    traceId: '',
    tenantName: '',
    channelId: '',
    model: '',
    statusCode: '',
    isFallback: '',
    isCacheHit: '',
    timeRange: [],
    page: 1,
    size: 20
  })
  loadLogs()
}

async function openTraceDetail(row: AuditLogItem) {
  const key = row.traceId || row.requestId
  if (!key) return
  drawerVisible.value = true
  detailLoading.value = true
  selectedDetail.value = null
  try {
    selectedDetail.value = await fetchAuditLogDetail(key)
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '加载 Trace 详情失败')
  } finally {
    detailLoading.value = false
  }
}

async function handleCopyTrace(val: string | null) {
  if (!val) return
  const ok = await copyToClipboard(val)
  if (ok) ElMessage.success('TraceId 已复制')
}

async function loadAlerts() {
  alertsLoading.value = true
  try {
    const res = await fetchAlerts({
      acknowledged: alertQuery.acknowledged === '' ? undefined : alertQuery.acknowledged,
      eventType: alertQuery.eventType || undefined,
      page: alertQuery.page,
      size: alertQuery.size
    })
    alertItems.value = res.items
    alertTotal.value = res.total
    unackedCount.value = res.unacknowledgedCount
    realtimeStore.setUnacknowledgedAlerts(res.unacknowledgedCount)
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '加载告警事件失败')
  } finally {
    alertsLoading.value = false
  }
}

async function handleAckAlert(id: number) {
  ackingId.value = id
  try {
    await acknowledgeAlert(id)
    ElMessage.success(`告警事件 #${id} 已确认`)
    await loadAlerts()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '确认告警失败')
  } finally {
    ackingId.value = null
  }
}

watch(
  () => route.query.tab,
  (tab) => {
    if (tab === 'alerts') {
      activeTab.value = 'alerts'
      loadAlerts()
    }
  }
)

watch(activeTab, (tab) => {
  if (tab === 'alerts') loadAlerts()
  else loadLogs()
})

onMounted(async () => {
  try {
    channels.value = await fetchChannels()
  } catch {
    // 忽略渠道下拉加载异常
  }
  await Promise.all([loadLogs(), loadAlerts()])
  if (route.query.traceId && typeof route.query.traceId === 'string') {
    drawerVisible.value = true
    detailLoading.value = true
    try {
      selectedDetail.value = await fetchAuditLogDetail(route.query.traceId)
    } catch {
      // 忽略
    } finally {
      detailLoading.value = false
    }
  }
})
</script>

<template>
  <div class="audit-page">
    <el-tabs v-model="activeTab" type="border-card" class="audit-tabs">
      <!-- ==================== Tab 1: 请求审计日志 ==================== -->
      <el-tab-pane name="logs" label="请求审计日志">
        <div class="filter-bar">
          <el-input
            v-model="logQuery.traceId"
            placeholder="TraceId / RequestId"
            clearable
            style="width: 190px"
            @keyup.enter="handleSearchLogs"
          />
          <el-input
            v-model="logQuery.tenantName"
            placeholder="租户名 / 编码"
            clearable
            style="width: 150px"
            @keyup.enter="handleSearchLogs"
          />
          <el-select v-model="logQuery.channelId" placeholder="命中渠道" clearable style="width: 165px">
            <el-option
              v-for="ch in channels"
              :key="ch.id"
              :label="ch.providerCode"
              :value="ch.id"
            />
            <el-option label="exact-cache (缓存)" value="exact-cache" />
          </el-select>
          <el-input
            v-model="logQuery.model"
            placeholder="模型名 (如 gpt-4o-mini)"
            clearable
            style="width: 165px"
            @keyup.enter="handleSearchLogs"
          />
          <el-select v-model="logQuery.statusCode" placeholder="状态码" clearable style="width: 110px">
            <el-option label="200 OK" :value="200" />
            <el-option label="400" :value="400" />
            <el-option label="401" :value="401" />
            <el-option label="429 限流" :value="429" />
            <el-option label="502/503" :value="503" />
          </el-select>
          <el-select v-model="logQuery.isFallback" placeholder="是否回退" clearable style="width: 118px">
            <el-option label="仅回退" :value="true" />
            <el-option label="未回退" :value="false" />
          </el-select>
          <el-select v-model="logQuery.isCacheHit" placeholder="缓存命中" clearable style="width: 118px">
            <el-option label="Cache HIT" :value="true" />
            <el-option label="Cache MISS" :value="false" />
          </el-select>
          <el-date-picker
            v-model="logQuery.timeRange"
            type="datetimerange"
            value-format="YYYY-MM-DD HH:mm:ss"
            range-separator="~"
            start-placeholder="开始时间"
            end-placeholder="结束时间"
            style="width: 340px"
          />
          <el-button type="primary" @click="handleSearchLogs">查询</el-button>
          <el-button @click="handleResetLogs">重置</el-button>
        </div>

        <el-table
          v-loading="logsLoading"
          :data="logItems"
          stripe
          highlight-current-row
          class="clickable-table"
          style="width: 100%"
          @row-click="openTraceDetail"
        >
          <el-table-column label="时间" width="165">
            <template #default="{ row }">
              <span class="mono-num time-cell">{{ formatDateTime(row.createdAt) }}</span>
            </template>
          </el-table-column>

          <el-table-column label="TraceId" width="160">
            <template #default="{ row }">
              <span class="mono-num trace-link">{{ (row.traceId || row.requestId).slice(0, 16) }}…</span>
            </template>
          </el-table-column>

          <el-table-column label="租户" width="130">
            <template #default="{ row }">
              <span class="mono-num">{{ row.tenantCode || '-' }}</span>
            </template>
          </el-table-column>

          <el-table-column label="模型 / 命中渠道" min-width="210">
            <template #default="{ row }">
              <div class="cell-col">
                <span class="mono-num font-bold">{{ row.requestedModel || '-' }}</span>
                <span class="cell-sub mono-num">{{ row.resolvedProviderCode || '-' }}</span>
              </div>
            </template>
          </el-table-column>

          <el-table-column label="治理标记与状态" width="225">
            <template #default="{ row }">
              <div class="tag-group">
                <el-tag
                  :type="statusTagType(row.statusCode)"
                  size="small"
                  :effect="row.statusCode === 429 || row.statusCode >= 500 ? 'dark' : 'light'"
                  class="mono-num"
                >
                  {{ row.statusCode }}
                </el-tag>
                <el-tag v-if="row.isFallback" type="warning" size="small" effect="dark">
                  Fallback
                </el-tag>
                <el-tag v-if="row.isCacheHit" type="success" size="small" effect="dark">
                  Cache HIT
                </el-tag>
                <el-tag v-if="row.isStream" type="info" size="small" effect="plain">SSE</el-tag>
              </div>
            </template>
          </el-table-column>

          <el-table-column label="TTFT / 总耗时" width="155" align="right">
            <template #default="{ row }">
              <div class="cell-col mono-num">
                <span>TTFT <b>{{ row.ttftMs ?? '-' }}</b> ms</span>
                <span class="cell-sub">Total {{ row.totalLatencyMs }} ms</span>
              </div>
            </template>
          </el-table-column>

          <el-table-column label="Tokens / 费用" width="145" align="right">
            <template #default="{ row }">
              <div class="cell-col mono-num">
                <span>{{ formatNumber(row.totalTokens) }} tok</span>
                <span class="cell-sub">{{ formatUsd(row.estimatedCostUsd, 6) }}</span>
              </div>
            </template>
          </el-table-column>
        </el-table>

        <div class="pager-row">
          <span class="pager-tip">点击任意日志行可展开右侧 Trace 耗时拆解与账单抽屉</span>
          <el-pagination
            v-model:current-page="logQuery.page"
            v-model:page-size="logQuery.size"
            :page-sizes="[10, 20, 50, 100]"
            :total="logTotal"
            layout="total, sizes, prev, pager, next"
            @current-change="loadLogs"
            @size-change="handleSearchLogs"
          />
        </div>
      </el-tab-pane>

      <!-- ==================== Tab 2: 告警事件中心 ==================== -->
      <el-tab-pane name="alerts">
        <template #label>
          <span class="tab-label-badge">
            系统告警事件
            <el-tag v-if="unackedCount > 0" type="danger" size="small" effect="dark" class="mono-num">
              {{ unackedCount }}
            </el-tag>
          </span>
        </template>

        <div class="filter-bar">
          <el-select v-model="alertQuery.acknowledged" placeholder="确认状态" clearable style="width: 140px">
            <el-option label="待确认" :value="false" />
            <el-option label="已确认" :value="true" />
          </el-select>
          <el-select v-model="alertQuery.eventType" placeholder="告警类型" clearable style="width: 220px">
            <el-option label="CIRCUIT_BREAKER_OPEN" value="CIRCUIT_BREAKER_OPEN" />
            <el-option label="CIRCUIT_BREAKER_HALF_OPEN" value="CIRCUIT_BREAKER_HALF_OPEN" />
            <el-option label="CIRCUIT_BREAKER_CLOSED" value="CIRCUIT_BREAKER_CLOSED" />
            <el-option label="GUARDRAIL_BLOCK" value="GUARDRAIL_BLOCK" />
          </el-select>
          <el-button type="primary" @click="() => { alertQuery.page = 1; loadAlerts() }">筛选</el-button>
          <el-button @click="loadAlerts">刷新</el-button>
        </div>

        <el-table v-loading="alertsLoading" :data="alertItems" stripe style="width: 100%">
          <el-table-column label="时间" width="165">
            <template #default="{ row }">
              <span class="mono-num">{{ formatDateTime(row.createdAt) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="级别" width="100">
            <template #default="{ row }">
              <el-tag :type="severityTagType(row.severity)" size="small" effect="dark">
                {{ row.severity }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column label="事件类型" width="210">
            <template #default="{ row }">
              <el-tag size="small" effect="plain" class="mono-num">{{ row.eventType }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column label="关联渠道" width="160">
            <template #default="{ row }">
              <span class="mono-num">{{ row.providerCode || '-' }}</span>
            </template>
          </el-table-column>
          <el-table-column label="告警摘要" min-width="280">
            <template #default="{ row }">
              <span>{{ row.message }}</span>
            </template>
          </el-table-column>
          <el-table-column label="状态 / 操作" width="140" align="center" fixed="right">
            <template #default="{ row }">
              <el-button
                v-if="!row.acknowledged"
                type="primary"
                size="small"
                plain
                :loading="ackingId === row.id"
                @click="handleAckAlert(row.id)"
              >
                一键 ACK
              </el-button>
              <el-tag v-else type="success" size="small" effect="plain">已确认</el-tag>
            </template>
          </el-table-column>
        </el-table>

        <div class="pager-row" style="justify-content: flex-end">
          <el-pagination
            v-model:current-page="alertQuery.page"
            v-model:page-size="alertQuery.size"
            :page-sizes="[10, 20, 50]"
            :total="alertTotal"
            layout="total, sizes, prev, pager, next"
            @current-change="loadAlerts"
            @size-change="() => { alertQuery.page = 1; loadAlerts() }"
          />
        </div>
      </el-tab-pane>
    </el-tabs>

    <!-- 右侧 Trace 详情抽屉（水平分段条耗时拆解 + 账单明细） -->
    <el-drawer
      v-model="drawerVisible"
      title="全链路 Trace 耗时拆解与账单详情"
      size="540px"
      destroy-on-close
    >
      <div v-loading="detailLoading" class="drawer-body">
        <template v-if="selectedDetail">
          <div class="trace-header-box">
            <div class="trace-id-row">
              <span class="mono-num trace-id-val">{{ selectedDetail.traceId || selectedDetail.requestId }}</span>
              <el-button
                size="small"
                text
                type="primary"
                @click="handleCopyTrace(selectedDetail.traceId || selectedDetail.requestId)"
              >
                复制
              </el-button>
            </div>
            <div class="tag-group" style="margin-top: 8px">
              <el-tag :type="statusTagType(selectedDetail.statusCode)" size="small" effect="dark" class="mono-num">
                HTTP {{ selectedDetail.statusCode }}
              </el-tag>
              <el-tag v-if="selectedDetail.isStream" size="small" effect="plain">SSE 流式</el-tag>
              <el-tag v-if="selectedDetail.isFallback" type="warning" size="small" effect="dark">Fallback 已触发</el-tag>
              <el-tag v-if="selectedDetail.isCacheHit" type="success" size="small" effect="dark">Cache HIT</el-tag>
              <el-tag size="small" type="info" effect="plain" class="mono-num">{{ selectedDetail.finishReason || '-' }}</el-tag>
            </div>
          </div>

          <section v-if="selectedDetail.attempts?.length" class="section-card">
            <div class="section-title">渠道尝试顺序</div>
            <ol>
              <li v-for="(step, i) in selectedDetail.attempts" :key="i">
                {{ step.provider }} · {{ step.outcome }} · {{ step.elapsedMs }} ms
              </li>
            </ol>
          </section>
          <div class="section-card">
            <div class="section-title">耗时瀑布拆解（TTFT vs 生成耗时）</div>
            <div class="latency-total mono-num">
              总耗时 <strong>{{ selectedDetail.latencyBreakdown.totalLatencyMs }} ms</strong>
              <span class="tpot-pill">TPOT {{ selectedDetail.latencyBreakdown.tpotMs.toFixed(2) }} ms/tok</span>
            </div>

            <div class="segment-bar">
              <div
                class="seg-ttft"
                :style="{ width: `${ttftRatioPercent}%` }"
                :title="`首字延迟 TTFT: ${selectedDetail.latencyBreakdown.ttftMs ?? 0} ms`"
              ></div>
              <div
                class="seg-gen"
                :style="{ width: `${genRatioPercent}%` }"
                :title="`流式生成耗时: ${selectedDetail.latencyBreakdown.generationLatencyMs} ms`"
              ></div>
            </div>

            <div class="segment-legend mono-num">
              <div class="legend-item">
                <span class="dot-blue"></span>
                <span>首字延迟 TTFT：<b>{{ selectedDetail.latencyBreakdown.ttftMs ?? 0 }} ms</b> ({{ ttftRatioPercent }}%)</span>
              </div>
              <div class="legend-item">
                <span class="dot-emerald"></span>
                <span>生成阶段耗时：<b>{{ selectedDetail.latencyBreakdown.generationLatencyMs }} ms</b> ({{ genRatioPercent }}%)</span>
              </div>
            </div>
          </div>

          <!-- 路由与上下文 -->
          <div class="section-card">
            <div class="section-title">路由命中与上下文</div>
            <el-descriptions :column="2" border size="small">
              <el-descriptions-item label="租户">
                <span class="mono-num">{{ selectedDetail.tenantCode || '-' }}</span>
              </el-descriptions-item>
              <el-descriptions-item label="凭证前缀">
                <span class="mono-num">{{ selectedDetail.apiKeyPrefix || '-' }}</span>
              </el-descriptions-item>
              <el-descriptions-item label="逻辑模型">
                <span class="mono-num">{{ selectedDetail.requestedModel || '-' }}</span>
              </el-descriptions-item>
              <el-descriptions-item label="上游模型">
                <span class="mono-num">{{ selectedDetail.upstreamModel || '-' }}</span>
              </el-descriptions-item>
              <el-descriptions-item label="命中渠道">
                <span class="mono-num">{{ selectedDetail.resolvedProviderCode || '-' }}</span>
              </el-descriptions-item>
              <el-descriptions-item label="客户端 IP">
                <span class="mono-num">{{ selectedDetail.clientIp || '-' }}</span>
              </el-descriptions-item>
              <el-descriptions-item label="请求时间" :span="2">
                <span class="mono-num">{{ formatDateTime(selectedDetail.createdAt) }}</span>
              </el-descriptions-item>
            </el-descriptions>
          </div>

          <!-- Token 账单明细 -->
          <div class="section-card">
            <div class="section-title">Token 用量与账单明细</div>
            <div class="billing-grid mono-num">
              <div class="bill-box">
                <span class="bill-k">Prompt Tokens</span>
                <span class="bill-v">{{ formatNumber(selectedDetail.billing.promptTokens) }}</span>
              </div>
              <div class="bill-box">
                <span class="bill-k">Completion Tokens</span>
                <span class="bill-v">{{ formatNumber(selectedDetail.billing.completionTokens) }}</span>
              </div>
              <div class="bill-box">
                <span class="bill-k">Total Tokens</span>
                <span class="bill-v">{{ formatNumber(selectedDetail.billing.totalTokens) }}</span>
              </div>
              <div class="bill-box highlight">
                <span class="bill-k">实际估算费用</span>
                <span class="bill-v">{{ formatUsd(selectedDetail.billing.estimatedCostUsd, 6) }}</span>
              </div>
            </div>
            <div class="bill-foot mono-num">
              <span>单价 In {{ formatUsd(selectedDetail.billing.inputPricePer1k, 6) }}/1k · Out {{ formatUsd(selectedDetail.billing.outputPricePer1k, 6) }}/1k</span>
              <span v-if="selectedDetail.isCacheHit" class="saved-badge">
                缓存节省 {{ formatUsd(selectedDetail.billing.cacheSavedUsd, 6) }}
              </span>
            </div>
          </div>

          <el-alert
            v-if="selectedDetail.errorMessage"
            type="error"
            show-icon
            :closable="false"
            :title="`错误码: ${selectedDetail.errorCode || 'ERROR'}`"
            :description="selectedDetail.errorMessage"
          />
        </template>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.audit-tabs {
  border-radius: 12px;
  overflow: hidden;
  border-color: var(--pg-border);
}

.filter-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  margin-bottom: 14px;
}

.clickable-table :deep(.el-table__row) {
  cursor: pointer;
}

.time-cell {
  font-size: 12px;
  color: #475569;
}

.trace-link {
  color: #2563eb;
  font-weight: 600;
  font-size: 12px;
}

.cell-col {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.font-bold {
  font-weight: 600;
}

.cell-sub {
  font-size: 11.5px;
  color: var(--pg-text-muted);
}

.tag-group {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
}

.pager-row {
  margin-top: 14px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
}

.pager-tip {
  font-size: 12px;
  color: var(--pg-text-muted);
}

.tab-label-badge {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.drawer-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-height: 220px;
}

.trace-header-box {
  padding: 12px 14px;
  border-radius: 10px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
}

.trace-id-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.trace-id-val {
  font-size: 13px;
  font-weight: 700;
  color: #0f172a;
  word-break: break-all;
}

.section-card {
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  padding: 14px;
  background: #ffffff;
}

.section-title {
  font-size: 13px;
  font-weight: 700;
  color: #0f172a;
  margin-bottom: 10px;
}

.latency-total {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 13px;
  margin-bottom: 10px;
}

.tpot-pill {
  background: #eff6ff;
  color: #1d4ed8;
  font-size: 11.5px;
  font-weight: 600;
  padding: 2px 8px;
  border-radius: 999px;
}

.segment-bar {
  width: 100%;
  height: 16px;
  border-radius: 8px;
  overflow: hidden;
  display: flex;
  background: #e2e8f0;
}

.seg-ttft {
  background: linear-gradient(90deg, #2563eb, #3b82f6);
  height: 100%;
  transition: width 0.3s ease;
}

.seg-gen {
  background: linear-gradient(90deg, #10b981, #34d399);
  height: 100%;
  transition: width 0.3s ease;
}

.segment-legend {
  margin-top: 10px;
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 12px;
  color: #334155;
}

.legend-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.dot-blue,
.dot-emerald {
  width: 10px;
  height: 10px;
  border-radius: 3px;
  display: inline-block;
}

.dot-blue {
  background: #2563eb;
}

.dot-emerald {
  background: #10b981;
}

.billing-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.bill-box {
  padding: 10px 12px;
  border-radius: 8px;
  background: #f8fafc;
  border: 1px solid #eef2f6;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.bill-box.highlight {
  background: #f0fdf4;
  border-color: #bbf7d0;
}

.bill-k {
  font-size: 11.5px;
  color: #64748b;
}

.bill-v {
  font-size: 15px;
  font-weight: 700;
  color: #0f172a;
}

.bill-foot {
  margin-top: 10px;
  font-size: 11.5px;
  color: #64748b;
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 6px;
}

.saved-badge {
  color: #059669;
  font-weight: 700;
}
</style>
