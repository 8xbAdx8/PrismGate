<script setup lang="ts">
import { session } from "@/stores/session"
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createChannel,
  deleteChannel,
  fetchChannels,
  fetchRoutes,
  probeChannel,
  resetChannelCircuit,
  updateChannel
} from '@/api/admin'
import { useRealtimeStore } from '@/stores/realtime'
import type { ChannelProbeResult, ChannelView, CircuitState, EntityStatus, RouteView } from '@/types/api'
import { formatPercent } from '@/utils/format'

const realtimeStore = useRealtimeStore()

const loading = ref(false)
const channels = ref<ChannelView[]>([])
const routes = ref<RouteView[]>([])
const probingId = ref<number | null>(null)
const resettingId = ref<number | null>(null)
const probeResults = ref<Record<number, ChannelProbeResult>>({})

const dialogVisible = ref(false)
const dialogMode = ref<'create' | 'edit'>('create')
const editingId = ref<number | null>(null)
const submitting = ref(false)

const form = reactive({
  providerCode: '',
  providerName: '',
  protocol: 'OPENAI_COMPATIBLE',
  baseUrl: '',
  apiKey: '',
  weight: 100,
  priority: 1,
  connectTimeoutMs: 3000,
  readTimeoutMs: 60000,
  maxConnections: 200,
  status: 'ENABLED' as EntityStatus
})

/**
 * 合并 SSE 实时熔断状态与各渠道关联路由单价范围
 */
const enrichedChannels = computed(() => {
  const rtMap = new Map(
    (realtimeStore.snapshot?.channels ?? []).map((c) => [c.providerCode, c])
  )
  const routesByProvider = new Map<number, RouteView[]>()
  for (const r of routes.value) {
    const arr = routesByProvider.get(r.providerId) ?? []
    arr.push(r)
    routesByProvider.set(r.providerId, arr)
  }

  return channels.value.map((ch) => {
    const rt = rtMap.get(ch.providerCode)
    const relRoutes = routesByProvider.get(ch.id) ?? []
    let priceLabel = '未绑定路由'
    if (relRoutes.length > 0) {
      const minIn = Math.min(...relRoutes.map((r) => Number(r.inputPricePer1k)))
      const minOut = Math.min(...relRoutes.map((r) => Number(r.outputPricePer1k)))
      priceLabel = `$${minIn.toFixed(4)} / $${minOut.toFixed(4)}`
    }
    return {
      ...ch,
      circuitState: (rt?.circuitState ?? ch.circuitState) as CircuitState,
      failureRate30s: rt?.breakerFailureRate ?? ch.failureRate30s,
      avgTtftMs: rt?.avgTtftMs ?? ch.avgTtftMs,
      routeCount: relRoutes.length,
      priceLabel
    }
  })
})

function stateTagType(state: CircuitState): 'success' | 'warning' | 'danger' {
  if (state === 'CLOSED') return 'success'
  if (state === 'HALF_OPEN') return 'warning'
  return 'danger'
}

function stateDotClass(state: CircuitState) {
  if (state === 'CLOSED') return 'green'
  if (state === 'HALF_OPEN') return 'amber'
  return 'red'
}

async function loadData() {
  loading.value = true
  try {
    const [chList, routeList] = await Promise.all([fetchChannels(), fetchRoutes()])
    channels.value = chList
    routes.value = routeList
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '加载渠道列表失败')
  } finally {
    loading.value = false
  }
}

function openCreateDialog() {
  dialogMode.value = 'create'
  editingId.value = null
  Object.assign(form, {
    providerCode: '',
    providerName: '',
    protocol: 'OPENAI_COMPATIBLE',
    baseUrl: 'http://localhost:18081',
    apiKey: '',
    weight: 100,
    priority: 1,
    connectTimeoutMs: 3000,
    readTimeoutMs: 60000,
    maxConnections: 200,
    status: 'ENABLED' as EntityStatus
  })
  dialogVisible.value = true
}

function openEditDialog(row: ChannelView) {
  dialogMode.value = 'edit'
  editingId.value = row.id
  Object.assign(form, {
    providerCode: row.providerCode,
    providerName: row.providerName,
    protocol: row.protocol,
    baseUrl: row.baseUrl,
    apiKey: '',
    weight: row.weight,
    priority: row.priority,
    connectTimeoutMs: row.connectTimeoutMs,
    readTimeoutMs: row.readTimeoutMs,
    maxConnections: row.maxConnections,
    status: row.status
  })
  dialogVisible.value = true
}

async function handleSubmit() {
  if (!form.providerName.trim() || !form.baseUrl.trim()) {
    ElMessage.warning('请填写渠道名称与服务地址')
    return
  }
  if (dialogMode.value === 'create' && !form.providerCode.trim()) {
    ElMessage.warning('请填写唯一渠道编码')
    return
  }

  submitting.value = true
  try {
    if (dialogMode.value === 'create') {
      await createChannel({
        providerCode: form.providerCode.trim(),
        providerName: form.providerName.trim(),
        protocol: form.protocol,
        baseUrl: form.baseUrl.trim(),
        apiKey: form.apiKey.trim(),
        weight: form.weight,
        priority: form.priority,
        connectTimeoutMs: form.connectTimeoutMs,
        readTimeoutMs: form.readTimeoutMs,
        maxConnections: form.maxConnections,
        status: form.status
      })
      ElMessage.success('上游渠道创建成功，已通过 Redis Pub/Sub 热更新至网关节点')
    } else if (editingId.value !== null) {
      await updateChannel(editingId.value, {
        providerName: form.providerName.trim(),
        protocol: form.protocol,
        baseUrl: form.baseUrl.trim(),
        apiKey: form.apiKey.trim() || undefined,
        weight: form.weight,
        priority: form.priority,
        connectTimeoutMs: form.connectTimeoutMs,
        readTimeoutMs: form.readTimeoutMs,
        maxConnections: form.maxConnections,
        status: form.status
      })
      ElMessage.success('上游渠道已更新，并触发 Redis Pub/Sub 热更新')
    }
    dialogVisible.value = false
    await loadData()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '保存渠道失败')
  } finally {
    submitting.value = false
  }
}

async function handleProbe(row: ChannelView) {
  probingId.value = row.id
  try {
    const res = await probeChannel(row.id)
    probeResults.value = { ...probeResults.value, [row.id]: res }
    if (res.reachable) {
      ElMessage.success(`探活成功 [${row.providerCode}]：HTTP ${res.httpStatus} · 延迟 ${res.latencyMs} ms`)
    } else {
      ElMessage.warning(`探活失败 [${row.providerCode}]：${res.message} (${res.latencyMs} ms)`)
    }
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '发起探活失败')
  } finally {
    probingId.value = null
  }
}

async function handleResetCircuit(row: ChannelView) {
  resettingId.value = row.id
  try {
    await resetChannelCircuit(row.id)
    ElMessage.success(`渠道 [${row.providerCode}] 熔断器已重置为 CLOSED`)
    await loadData()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '重置熔断失败')
  } finally {
    resettingId.value = null
  }
}

async function handleDelete(row: ChannelView) {
  try {
    await ElMessageBox.confirm(
      `确认删除上游渠道「${row.providerCode}」？若仍存在绑定路由需先解绑。`,
      '删除确认',
      { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' }
    )
    await deleteChannel(row.id)
    ElMessage.success(`渠道 [${row.providerCode}] 已删除并广播热更新`)
    await loadData()
  } catch (err) {
    if (err !== 'cancel') {
      ElMessage.error(err instanceof Error ? err.message : '删除渠道失败')
    }
  }
}

onMounted(loadData)
</script>

<template>
  <div class="channels-page">
    <div class="pg-page-header">
      <div>
        <h3 class="pg-page-title">上游渠道池</h3>
        <p class="pg-page-subtitle">管理多模型供应商接入点，支持非阻塞健康探测测速与 Pre-TTFT 熔断器人工干预</p>
      </div>
      <div class="actions">
        <el-button :loading="loading" @click="loadData">
          <el-icon style="margin-right: 4px"><Refresh /></el-icon>
          刷新状态
        </el-button>
        <el-button type="primary" @click="openCreateDialog">
          <el-icon style="margin-right: 4px"><Plus /></el-icon>
          新增上游渠道
        </el-button>
      </div>
    </div>

    <div class="pg-card">
      <el-table v-loading="loading" :data="enrichedChannels" stripe style="width: 100%">
        <el-table-column label="渠道节点" min-width="190">
          <template #default="{ row }">
            <div class="cell-primary">
              <span class="mono-num font-bold">{{ row.providerCode }}</span>
              <span class="cell-sub">{{ row.providerName }}</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="接入地址与协议" min-width="230">
          <template #default="{ row }">
            <div class="cell-primary">
              <span class="mono-num url-text">{{ row.baseUrl }}</span>
              <div class="proto-row">
                <el-tag size="small" effect="plain" class="mono-num">{{ row.protocol }}</el-tag>
                <span class="cell-sub mono-num">超时 {{ row.connectTimeoutMs }}ms</span>
              </div>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="权重 / 优先级" width="130" align="center">
          <template #default="{ row }">
            <div class="mono-num">
              <el-tag size="small" type="info" effect="light">P{{ row.priority }}</el-tag>
              <span style="margin-left: 6px; font-weight: 600">{{ row.weight }}</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="关联单价 (In/Out /1k)" width="180">
          <template #default="{ row }">
            <div class="cell-primary">
              <span class="mono-num">{{ row.priceLabel }}</span>
              <span class="cell-sub">绑定 {{ row.routeCount }} 条路由</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="实时熔断状态 / 30s 失败率" width="200">
          <template #default="{ row }">
            <div class="breaker-cell">
              <div class="breaker-top">
                <span class="status-dot" :class="stateDotClass(row.circuitState)"></span>
                <el-tag :type="stateTagType(row.circuitState)" size="small" effect="dark">
                  {{ row.circuitState }}
                </el-tag>
                <span class="mono-num rate-text" :class="{ danger: row.failureRate30s >= 0.3 }">
                  {{ formatPercent(row.failureRate30s) }}
                </span>
              </div>
              <span class="cell-sub mono-num">
                30s 请求 {{ row.windowTotal30s }} · 失败 {{ row.windowFailures30s }}
              </span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="最近探活测速" width="155">
          <template #default="{ row }">
            <div v-if="probeResults[row.id]" class="probe-badge">
              <el-tag
                :type="probeResults[row.id].reachable ? 'success' : 'danger'"
                size="small"
                effect="light"
                class="mono-num"
              >
                {{ probeResults[row.id].reachable ? `UP · ${probeResults[row.id].latencyMs} ms` : `DOWN · ${probeResults[row.id].latencyMs} ms` }}
              </el-tag>
            </div>
            <span v-else class="cell-sub">尚未探测</span>
          </template>
        </el-table-column>

        <el-table-column label="状态" width="90" align="center">
          <template #default="{ row }">
            <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'" size="small" effect="plain">
              {{ row.status === 'ENABLED' ? '启用' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="265" fixed="right">
          <template #default="{ row }">
            <div class="op-group">
              <el-button
                size="small"
                type="primary"
                plain
                :loading="probingId === row.id"
                @click="handleProbe(row)"
              >
                探活测速
              </el-button>
              <el-button
                size="small"
                type="warning"
                plain
                :loading="resettingId === row.id"
                @click="handleResetCircuit(row)"
              >
                重置熔断
              </el-button>
              <el-button size="small" text type="primary" @click="openEditDialog(row)">编辑</el-button>
              <el-button size="small" text type="danger" @click="handleDelete(row)">删除</el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 新增/编辑弹窗 -->
    <el-dialog
      v-model="dialogVisible"
      :title="dialogMode === 'create' ? '新增上游渠道' : '编辑上游渠道'"
      width="560px"
      destroy-on-close
    >
      <el-form label-width="110px">
        <el-form-item label="渠道编码" required>
          <el-input
            v-model="form.providerCode"
            :disabled="dialogMode === 'edit'"
            placeholder="例如 openai-us-east-1"
          />
        </el-form-item>
        <el-form-item label="展示名称" required>
          <el-input v-model="form.providerName" placeholder="例如 OpenAI 美东主节点" />
        </el-form-item>
        <el-form-item label="协议类型">
          <el-select v-model="form.protocol" style="width: 100%">
            <el-option label="OPENAI_COMPATIBLE" value="OPENAI_COMPATIBLE" />
            <el-option label="AZURE_OPENAI" value="AZURE_OPENAI" />
            <el-option label="Anthropic · OpenAI 兼容入口" value="ANTHROPIC_COMPATIBLE" />
          </el-select>
        </el-form-item>
        <el-form-item label="基础地址" required>
          <el-input v-model="form.baseUrl" placeholder="http://localhost:18081" />
        </el-form-item>
        <el-form-item label="上游密钥">
          <el-input
            v-model="form.apiKey"
            type="password"
            show-password
            :placeholder="!session.demo ? '密钥引用 env:PRISM_KEY_NAME' : dialogMode === 'edit' ? '留空保留原密钥' : '演示上游 Key'"
          />
        </el-form-item>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="优先级">
              <el-input-number v-model="form.priority" :min="1" :max="99" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="权重">
              <el-input-number v-model="form.weight" :min="1" :max="1000" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="连接超时(ms)">
              <el-input-number v-model="form.connectTimeoutMs" :min="500" :max="30000" :step="500" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="流式读超时">
              <el-input-number v-model="form.readTimeoutMs" :min="5000" :max="300000" :step="5000" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="启用状态">
          <el-radio-group v-model="form.status">
            <el-radio value="ENABLED">启用</el-radio>
            <el-radio value="DISABLED">停用</el-radio>
          </el-radio-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">保存并热更新</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.cell-primary {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.font-bold {
  font-weight: 700;
  color: var(--pg-text-primary);
}

.cell-sub {
  font-size: 12px;
  color: var(--pg-text-muted);
}

.url-text {
  font-size: 12.5px;
  color: #1e293b;
}

.proto-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.breaker-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.breaker-top {
  display: flex;
  align-items: center;
  gap: 7px;
}

.rate-text {
  font-size: 12.5px;
  font-weight: 600;
  color: #475569;
}

.rate-text.danger {
  color: #dc2626;
}

.op-group {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: nowrap;
}
</style>
