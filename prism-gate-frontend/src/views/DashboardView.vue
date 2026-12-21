<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import * as echarts from 'echarts'
import { ElMessage } from 'element-plus'
import { useRealtimeStore } from '@/stores/realtime'
import {
  acknowledgeAlert,
  fetchAlerts,
  fetchChannels,
  fetchMetricsOverview,
  resetChannelCircuit
} from '@/api/admin'
import type {
  ChannelView,
  CircuitState,
  GatewayAlertEvent,
  MetricsOverviewResponse
} from '@/types/api'
import { formatDateTime, formatNumber, formatPercent, formatUsd } from '@/utils/format'

const router = useRouter()
const realtimeStore = useRealtimeStore()

const overview = ref<MetricsOverviewResponse | null>(null)
const channels = ref<ChannelView[]>([])
const recentAlerts = ref<GatewayAlertEvent[]>([])
const loadingOverview = ref(false)
const resettingId = ref<number | null>(null)
const ackingAlertId = ref<number | null>(null)

const qpsChartRef = ref<HTMLDivElement | null>(null)
const ttftChartRef = ref<HTMLDivElement | null>(null)
const tenantChartRef = ref<HTMLDivElement | null>(null)

let qpsChart: echarts.ECharts | null = null
let ttftChart: echarts.ECharts | null = null
let tenantChart: echarts.ECharts | null = null
let refreshTimer: number | null = null

const liveSnapshot = computed(() => realtimeStore.snapshot)

const currentQps = computed(() => liveSnapshot.value?.qps ?? overview.value?.currentQps ?? 0)
const activeStreams = computed(() => liveSnapshot.value?.activeSseStreams ?? overview.value?.activeSseStreams ?? 0)
const ttftP99 = computed(() => liveSnapshot.value?.ttftP99 ?? 0)
const cacheHitRate = computed(() => {
  if (liveSnapshot.value && liveSnapshot.value.windowRequests60s > 0) {
    return liveSnapshot.value.cacheHitRate
  }
  return overview.value?.cacheHitRate ?? 0
})

/**
 * 合并数据库渠道元信息与 SSE 实时熔断/60s 遥测快照
 */
const mergedChannelCards = computed(() => {
  const rtMap = new Map(
    (liveSnapshot.value?.channels ?? []).map((item) => [item.providerCode, item])
  )
  return channels.value.map((ch) => {
    const rt = rtMap.get(ch.providerCode)
    return {
      ...ch,
      circuitState: (rt?.circuitState ?? ch.circuitState) as CircuitState,
      failureRate30s: rt?.breakerFailureRate ?? ch.failureRate30s,
      consecutiveFailures: rt?.consecutiveFailures ?? ch.consecutiveFailures,
      remainingOpenMs: rt?.remainingOpenMs ?? ch.remainingOpenMs,
      successRate60s: rt?.successRate60s ?? ch.successRate60s,
      avgTtftMs: rt?.avgTtftMs ?? ch.avgTtftMs,
      requests60s: rt?.requests60s ?? ch.requests60s
    }
  })
})

function stateDotClass(state: CircuitState) {
  if (state === 'CLOSED') return 'green'
  if (state === 'HALF_OPEN') return 'amber'
  return 'red'
}

function stateTagType(state: CircuitState): 'success' | 'warning' | 'danger' {
  if (state === 'CLOSED') return 'success'
  if (state === 'HALF_OPEN') return 'warning'
  return 'danger'
}

function severityTagType(severity: string): 'danger' | 'warning' | 'info' {
  if (severity === 'CRITICAL') return 'danger'
  if (severity === 'WARN') return 'warning'
  return 'info'
}

async function loadStaticData() {
  loadingOverview.value = true
  try {
    const [ov, chs, alerts] = await Promise.all([
      fetchMetricsOverview(),
      fetchChannels(),
      fetchAlerts({ page: 1, size: 12 })
    ])
    overview.value = ov
    channels.value = chs
    recentAlerts.value = alerts.items
    realtimeStore.setUnacknowledgedAlerts(alerts.unacknowledgedCount)
    renderTenantChart()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '加载观测概览数据失败')
  } finally {
    loadingOverview.value = false
  }
}

async function handleResetCircuit(channelId: number, providerCode: string) {
  resettingId.value = channelId
  try {
    await resetChannelCircuit(channelId)
    ElMessage.success(`渠道 [${providerCode}] 熔断器已手动重置为 CLOSED`)
    channels.value = await fetchChannels()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '重置熔断器失败')
  } finally {
    resettingId.value = null
  }
}

async function handleAckAlert(id: number) {
  ackingAlertId.value = id
  try {
    await acknowledgeAlert(id)
    ElMessage.success(`告警 #${id} 已确认`)
    const alerts = await fetchAlerts({ page: 1, size: 12 })
    recentAlerts.value = alerts.items
    realtimeStore.setUnacknowledgedAlerts(alerts.unacknowledgedCount)
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '确认告警失败')
  } finally {
    ackingAlertId.value = null
  }
}

function initCharts() {
  if (qpsChartRef.value) {
    qpsChart = echarts.init(qpsChartRef.value)
  }
  if (ttftChartRef.value) {
    ttftChart = echarts.init(ttftChartRef.value)
  }
  if (tenantChartRef.value) {
    tenantChart = echarts.init(tenantChartRef.value)
  }
  renderRealtimeCharts()
  renderTenantChart()
}

function renderRealtimeCharts() {
  const series = liveSnapshot.value?.series ?? []
  const times = series.map((p) => p.time)
  const qpsData = series.map((p) => p.qps)
  const errData = series.map((p) => p.errors)
  const p50Data = series.map((p) => p.ttftP50)
  const p95Data = series.map((p) => p.ttftP95)
  const p99Data = series.map((p) => p.ttftP99)

  if (qpsChart) {
    qpsChart.setOption({
      animationDurationUpdate: 280,
      tooltip: {
        trigger: 'axis',
        backgroundColor: '#0f172a',
        borderColor: '#1e293b',
        textStyle: { color: '#f8fafc', fontSize: 12 }
      },
      legend: {
        top: 0,
        right: 8,
        itemWidth: 12,
        itemHeight: 8,
        textStyle: { color: '#64748b', fontSize: 12 }
      },
      grid: { left: 42, right: 16, top: 34, bottom: 26 },
      xAxis: {
        type: 'category',
        boundaryGap: false,
        data: times,
        axisLine: { lineStyle: { color: '#e2e8f0' } },
        axisLabel: { color: '#64748b', fontSize: 11, interval: 9 }
      },
      yAxis: {
        type: 'value',
        minInterval: 1,
        splitLine: { lineStyle: { color: '#f1f5f9', type: 'dashed' } },
        axisLabel: { color: '#64748b', fontSize: 11 }
      },
      series: [
        {
          name: '实时 QPS',
          type: 'line',
          smooth: 0.3,
          showSymbol: false,
          data: qpsData,
          lineStyle: { width: 2.2, color: '#2563eb' },
          itemStyle: { color: '#2563eb' },
          areaStyle: {
            color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: 'rgba(37, 99, 235, 0.24)' },
              { offset: 1, color: 'rgba(37, 99, 235, 0.01)' }
            ])
          }
        },
        {
          name: '错误数',
          type: 'line',
          smooth: 0.3,
          showSymbol: false,
          data: errData,
          lineStyle: { width: 2, color: '#ef4444' },
          itemStyle: { color: '#ef4444' },
          areaStyle: {
            color: new echarts.graphic.LinearGradient(0, 0, 0, 1, [
              { offset: 0, color: 'rgba(239, 68, 68, 0.18)' },
              { offset: 1, color: 'rgba(239, 68, 68, 0.01)' }
            ])
          }
        }
      ]
    })
  }

  if (ttftChart) {
    ttftChart.setOption({
      animationDurationUpdate: 280,
      tooltip: {
        trigger: 'axis',
        backgroundColor: '#0f172a',
        borderColor: '#1e293b',
        textStyle: { color: '#f8fafc', fontSize: 12 },
        valueFormatter: (v: unknown) => `${v ?? 0} ms`
      },
      legend: {
        top: 0,
        right: 8,
        itemWidth: 12,
        itemHeight: 8,
        textStyle: { color: '#64748b', fontSize: 12 }
      },
      grid: { left: 48, right: 16, top: 34, bottom: 26 },
      xAxis: {
        type: 'category',
        boundaryGap: false,
        data: times,
        axisLine: { lineStyle: { color: '#e2e8f0' } },
        axisLabel: { color: '#64748b', fontSize: 11, interval: 9 }
      },
      yAxis: {
        type: 'value',
        name: 'ms',
        nameTextStyle: { color: '#94a3b8', fontSize: 11 },
        splitLine: { lineStyle: { color: '#f1f5f9', type: 'dashed' } },
        axisLabel: { color: '#64748b', fontSize: 11 }
      },
      series: [
        {
          name: 'TTFT P50',
          type: 'line',
          smooth: 0.3,
          showSymbol: false,
          data: p50Data,
          lineStyle: { width: 2, color: '#10b981' },
          itemStyle: { color: '#10b981' }
        },
        {
          name: 'TTFT P95',
          type: 'line',
          smooth: 0.3,
          showSymbol: false,
          data: p95Data,
          lineStyle: { width: 2, color: '#f59e0b' },
          itemStyle: { color: '#f59e0b' }
        },
        {
          name: 'TTFT P99',
          type: 'line',
          smooth: 0.3,
          showSymbol: false,
          data: p99Data,
          lineStyle: { width: 2.3, color: '#8b5cf6' },
          itemStyle: { color: '#8b5cf6' }
        }
      ]
    })
  }
}

function renderTenantChart() {
  if (!tenantChart) return
  const list = overview.value?.topTenants ?? []
  const labels = list.map((t) => t.tenantCode || t.tenantName)
  const tokens = list.map((t) => t.totalTokens)
  const costs = list.map((t) => Number(t.costUsd || 0))

  tenantChart.setOption({
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: 'shadow' },
      backgroundColor: '#0f172a',
      borderColor: '#1e293b',
      textStyle: { color: '#f8fafc', fontSize: 12 },
      formatter: (params: Array<{ dataIndex: number }>) => {
        const idx = params[0]?.dataIndex ?? 0
        const item = list[idx]
        if (!item) return ''
        return `
          <div style="font-weight:600;margin-bottom:4px;">${item.tenantCode}</div>
          <div>请求数: <b>${formatNumber(item.requests)}</b></div>
          <div>Token 总量: <b>${formatNumber(item.totalTokens)}</b></div>
          <div>估算费用: <b>${formatUsd(item.costUsd, 6)}</b></div>
        `
      }
    },
    grid: { left: 100, right: 64, top: 16, bottom: 24 },
    xAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: '#f1f5f9', type: 'dashed' } },
      axisLabel: { color: '#64748b', fontSize: 11 }
    },
    yAxis: {
      type: 'category',
      inverse: true,
      data: labels.length > 0 ? labels : ['暂无今日用量'],
      axisLine: { lineStyle: { color: '#e2e8f0' } },
      axisLabel: { color: '#334155', fontSize: 12, fontWeight: 500 }
    },
    series: [
      {
        name: '今日 Token',
        type: 'bar',
        barMaxWidth: 22,
        data: labels.length > 0 ? tokens : [0],
        itemStyle: {
          borderRadius: [0, 6, 6, 0],
          color: new echarts.graphic.LinearGradient(0, 0, 1, 0, [
            { offset: 0, color: '#3b82f6' },
            { offset: 1, color: '#6366f1' }
          ])
        },
        label: {
          show: labels.length > 0,
          position: 'right',
          color: '#475569',
          fontSize: 11,
          formatter: (p: { dataIndex: number }) => formatUsd(costs[p.dataIndex] ?? 0, 4)
        }
      }
    ]
  })
}

function handleResize() {
  qpsChart?.resize()
  ttftChart?.resize()
  tenantChart?.resize()
}

watch(liveSnapshot, () => {
  renderRealtimeCharts()
})

onMounted(async () => {
  initCharts()
  await loadStaticData()
  window.addEventListener('resize', handleResize)
  refreshTimer = window.setInterval(loadStaticData, 15000)
})

onUnmounted(() => {
  window.removeEventListener('resize', handleResize)
  if (refreshTimer !== null) {
    window.clearInterval(refreshTimer)
  }
  qpsChart?.dispose()
  ttftChart?.dispose()
  tenantChart?.dispose()
})
</script>

<template>
  <div class="dashboard-page">
    <div class="signal-bar">
      <span>{{ realtimeStore.isLive ? '当前节点 · 实时监控' : '实时流中断 · 数据可能已过期' }}</span>
      <span>更新于 {{ realtimeStore.lastUpdatedAt ? new Date(realtimeStore.lastUpdatedAt).toLocaleTimeString() : '等待数据' }}</span>
      <el-button link type="primary" @click="router.push('/audit')">查阅日志 →</el-button>
    </div>
    <!-- 顶部 5 张核心 KPI 卡片 -->
    <section class="kpi-grid">
      <div class="pg-card kpi-card">
        <div class="kpi-head">
          <span class="kpi-label">实时 QPS</span>
          <el-tag size="small" effect="light" type="primary">5s 滑动窗口</el-tag>
        </div>
        <div class="kpi-value mono-num">{{ currentQps.toFixed(2) }}</div>
        <div class="kpi-foot mono-num">
          今日请求 {{ formatNumber(overview?.todayTotalRequests) }} · 成功率 {{ formatPercent(overview?.successRate) }}
        </div>
      </div>

      <div class="pg-card kpi-card">
        <div class="kpi-head">
          <span class="kpi-label">活跃流式连接数</span>
          <el-tag size="small" effect="light" type="success">SSE Active</el-tag>
        </div>
        <div class="kpi-value mono-num">{{ activeStreams }}</div>
        <div class="kpi-foot mono-num">
          TPOT {{ (liveSnapshot?.tpotMs ?? 0).toFixed(1) }} ms/token · 60s 请求 {{ formatNumber(liveSnapshot?.windowRequests60s) }}
        </div>
      </div>

      <div class="pg-card kpi-card">
        <div class="kpi-head">
          <span class="kpi-label">TTFT P99 延迟</span>
          <el-tag size="small" effect="light" type="warning">首字响应</el-tag>
        </div>
        <div class="kpi-value mono-num">
          {{ Math.round(ttftP99) }} <span class="kpi-unit">ms</span>
        </div>
        <div class="kpi-foot mono-num">
          P50 {{ Math.round(liveSnapshot?.ttftP50 ?? 0) }}ms · P95 {{ Math.round(liveSnapshot?.ttftP95 ?? 0) }}ms
        </div>
      </div>

      <div class="pg-card kpi-card">
        <div class="kpi-head">
          <span class="kpi-label">精确缓存命中率</span>
          <el-tag size="small" effect="light" type="success">Exact Cache</el-tag>
        </div>
        <div class="kpi-value mono-num">{{ formatPercent(cacheHitRate) }}</div>
        <div class="kpi-foot mono-num">
          今日回退率 {{ formatPercent(overview?.fallbackRate) }} · 模型 {{ overview?.enabledModels ?? 0 }} 个
        </div>
      </div>

      <div class="pg-card kpi-card kpi-highlight">
        <div class="kpi-head">
          <span class="kpi-label">今日 Token 总量与节省费用</span>
          <el-tag size="small" effect="dark" type="success">FinOps</el-tag>
        </div>
        <div class="kpi-value mono-num">{{ formatNumber(overview?.todayTotalTokens) }}</div>
        <div class="kpi-foot mono-num">
          总计费 {{ formatUsd(overview?.todayTotalCostUsd, 5) }} · 缓存省 <strong class="saved-text">{{ formatUsd(overview?.estimatedCacheSavedUsd, 5) }}</strong>
        </div>
      </div>
    </section>

    <!-- 双实时动态 ECharts 折线图 -->
    <section class="charts-grid">
      <div class="pg-card">
        <div class="pg-card-header">
          <div class="pg-card-title">
            <span class="status-dot green pulse"></span>
            实时 QPS 与错误趋势（近 60 秒）
          </div>
          <span class="chart-hint mono-num">每 2s SSE 自动滚动</span>
        </div>
        <div class="pg-card-body">
          <div ref="qpsChartRef" class="chart-box"></div>
        </div>
      </div>

      <div class="pg-card">
        <div class="pg-card-header">
          <div class="pg-card-title">
            <el-icon color="#8b5cf6"><Timer /></el-icon>
            TTFT 首字延迟分位趋势（P50 / P95 / P99）
          </div>
          <span class="chart-hint mono-num">单位: ms</span>
        </div>
        <div class="pg-card-body">
          <div ref="ttftChartRef" class="chart-box"></div>
        </div>
      </div>
    </section>

    <!-- 渠道健康状态卡片墙 -->
    <section class="pg-card">
      <div class="pg-card-header">
        <div class="pg-card-title">
          <el-icon color="#2563eb"><Cpu /></el-icon>
          上游渠道实时熔断与健康状态墙
        </div>
        <div class="header-actions">
          <el-button size="small" text type="primary" @click="router.push('/channels')">
            进入渠道治理 →
          </el-button>
          <el-button size="small" :loading="loadingOverview" @click="loadStaticData">
            刷新
          </el-button>
        </div>
      </div>
      <div class="pg-card-body">
        <div class="channel-wall">
          <div
            v-for="ch in mergedChannelCards"
            :key="ch.id"
            class="channel-card"
            :class="`state-${ch.circuitState.toLowerCase()}`"
          >
            <div class="ch-top">
              <div class="ch-title">
                <span class="status-dot" :class="stateDotClass(ch.circuitState)"></span>
                <span class="ch-code mono-num">{{ ch.providerCode }}</span>
              </div>
              <el-tag :type="stateTagType(ch.circuitState)" size="small" effect="dark">
                {{ ch.circuitState }}
              </el-tag>
            </div>
            <div class="ch-url mono-num">{{ ch.baseUrl }}</div>
            <div class="ch-metrics">
              <div class="ch-metric-item">
                <span class="m-k">60s 成功率</span>
                <span class="m-v mono-num">{{ formatPercent(ch.successRate60s) }}</span>
              </div>
              <div class="ch-metric-item">
                <span class="m-k">平均 TTFT</span>
                <span class="m-v mono-num">{{ Math.round(ch.avgTtftMs) }} ms</span>
              </div>
              <div class="ch-metric-item">
                <span class="m-k">30s 失败率</span>
                <span class="m-v mono-num" :class="{ 'text-danger': ch.failureRate30s > 0.2 }">
                  {{ formatPercent(ch.failureRate30s) }}
                </span>
              </div>
              <div class="ch-metric-item">
                <span class="m-k">60s 请求</span>
                <span class="m-v mono-num">{{ ch.requests60s }}</span>
              </div>
            </div>
            <div class="ch-footer">
              <span class="ch-meta mono-num">
                优先级 P{{ ch.priority }} · 权重 {{ ch.weight }}
              </span>
              <el-button
                size="small"
                :type="ch.circuitState === 'CLOSED' ? 'default' : 'warning'"
                plain
                :loading="resettingId === ch.id"
                @click="handleResetCircuit(ch.id, ch.providerCode)"
              >
                重置熔断
              </el-button>
            </div>
          </div>
        </div>
      </div>
    </section>

    <!-- 底部两栏：租户 Token 费用排行 + 最新告警事件滚动列表 -->
    <section class="bottom-grid">
      <div class="pg-card">
        <div class="pg-card-header">
          <div class="pg-card-title">
            <el-icon color="#3b82f6"><TrendCharts /></el-icon>
            今日 Top 租户 Token 用量与费用排行
          </div>
          <span class="chart-hint mono-num">右侧标注 USD 费用</span>
        </div>
        <div class="pg-card-body">
          <div ref="tenantChartRef" class="tenant-chart-box"></div>
        </div>
      </div>

      <div class="pg-card">
        <div class="pg-card-header">
          <div class="pg-card-title">
            <el-icon color="#ef4444"><WarningFilled /></el-icon>
            最新系统告警事件流
          </div>
          <el-button size="small" text type="primary" @click="router.push({ path: '/audit', query: { tab: 'alerts' } })">
            查看全部 →
          </el-button>
        </div>
        <div class="pg-card-body alert-scroll">
          <el-empty v-if="recentAlerts.length === 0" description="暂无系统告警事件" :image-size="64" />
          <div v-else class="alert-list">
            <div
              v-for="item in recentAlerts"
              :key="item.id"
              class="alert-row"
              :class="{ acked: item.acknowledged }"
            >
              <div class="alert-row-head">
                <div class="alert-tags">
                  <el-tag :type="severityTagType(item.severity)" size="small" effect="dark">
                    {{ item.severity }}
                  </el-tag>
                  <el-tag size="small" effect="plain" class="mono-num">{{ item.eventType }}</el-tag>
                  <span v-if="item.providerCode" class="alert-provider mono-num">{{ item.providerCode }}</span>
                </div>
                <span class="alert-time mono-num">{{ formatDateTime(item.createdAt) }}</span>
              </div>
              <div class="alert-row-body">
                <p class="alert-msg">{{ item.message }}</p>
                <el-button
                  v-if="!item.acknowledged"
                  size="small"
                  type="primary"
                  plain
                  :loading="ackingAlertId === item.id"
                  @click="handleAckAlert(item.id)"
                >
                  确认 ACK
                </el-button>
                <el-tag v-else size="small" type="info" effect="plain">已确认</el-tag>
              </div>
            </div>
          </div>
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.signal-bar { display:flex; flex-wrap:wrap; align-items:center; gap:16px; margin-bottom:12px; font-size:13px; color:#465975 }
.signal-bar span:first-child { font-weight:600; margin-right:auto }
.dashboard-page {
  display: flex;
  flex-direction: column;
  gap: 18px;
}

.kpi-grid {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 14px;
}

@media (max-width: 1380px) {
  .kpi-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 900px) {
  .kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

.kpi-card {
  padding: 15px 17px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.kpi-highlight {
  background: linear-gradient(135deg, #ffffff 0%, #f0fdf4 100%);
  border-color: #bbf7d0;
}

.kpi-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.kpi-label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--pg-text-secondary);
}

.kpi-value {
  font-size: 27px;
  font-weight: 700;
  color: var(--pg-text-primary);
  line-height: 1.1;
}

.kpi-unit {
  font-size: 13px;
  font-weight: 600;
  color: var(--pg-text-muted);
}

.kpi-foot {
  font-size: 11.5px;
  color: var(--pg-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.saved-text {
  color: #059669;
}

.charts-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
}

@media (max-width: 1100px) {
  .charts-grid {
    grid-template-columns: 1fr;
  }
}

.chart-box {
  width: 100%;
  height: 260px;
}

.chart-hint {
  font-size: 11.5px;
  color: var(--pg-text-muted);
}

.header-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.channel-wall {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(290px, 1fr));
  gap: 14px;
}

.channel-card {
  border: 1px solid #e2e8f0;
  border-radius: 10px;
  padding: 14px 15px;
  background: #f8fafc;
  display: flex;
  flex-direction: column;
  gap: 10px;
  transition: border-color 0.2s ease, box-shadow 0.2s ease;
}

.channel-card.state-open {
  border-color: #fca5a5;
  background: #fef2f2;
}

.channel-card.state-half_open {
  border-color: #fcd34d;
  background: #fffbeb;
}

.ch-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.ch-title {
  display: flex;
  align-items: center;
  gap: 8px;
}

.ch-code {
  font-size: 14px;
  font-weight: 700;
  color: var(--pg-text-primary);
}

.ch-url {
  font-size: 11.5px;
  color: var(--pg-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.ch-metrics {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
  padding: 8px 10px;
  background: #ffffff;
  border-radius: 8px;
  border: 1px solid #eef2f6;
}

.ch-metric-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.m-k {
  font-size: 11px;
  color: var(--pg-text-muted);
}

.m-v {
  font-size: 13.5px;
  font-weight: 700;
  color: var(--pg-text-primary);
}

.text-danger {
  color: #dc2626;
}

.ch-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.ch-meta {
  font-size: 11.5px;
  color: var(--pg-text-muted);
}

.bottom-grid {
  display: grid;
  grid-template-columns: 1fr 1.15fr;
  gap: 16px;
}

@media (max-width: 1100px) {
  .bottom-grid {
    grid-template-columns: 1fr;
  }
}

.tenant-chart-box {
  width: 100%;
  height: 290px;
}

.alert-scroll {
  max-height: 322px;
  overflow-y: auto;
}

.alert-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.alert-row {
  padding: 10px 12px;
  border-radius: 9px;
  border: 1px solid #e2e8f0;
  background: #f8fafc;
}

.alert-row.acked {
  opacity: 0.68;
}

.alert-row-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
  flex-wrap: wrap;
}

.alert-tags {
  display: flex;
  align-items: center;
  gap: 6px;
}

.alert-provider {
  font-size: 11.5px;
  color: #475569;
  font-weight: 600;
}

.alert-time {
  font-size: 11.5px;
  color: #64748b;
}

.alert-row-body {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.alert-msg {
  margin: 0;
  font-size: 12.5px;
  color: #1e293b;
  line-height: 1.45;
}
</style>
