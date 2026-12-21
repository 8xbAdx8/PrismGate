<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox, ElNotification } from 'element-plus'
import {
  createRoute,
  deleteRoute,
  fetchChannels,
  fetchRoutes,
  updateRoute
} from '@/api/admin'
import type { ChannelView, EntityStatus, RouteView } from '@/types/api'

const loading = ref(false)
const routes = ref<RouteView[]>([])
const channels = ref<ChannelView[]>([])

const dialogVisible = ref(false)
const dialogMode = ref<'create' | 'edit'>('create')
const editingId = ref<number | null>(null)
const submitting = ref(false)

const form = reactive({
  logicalModel: '',
  providerId: undefined as number | undefined,
  upstreamModel: '',
  priority: 1,
  weight: 100,
  fallbackChannelIds: [] as number[],
  inputPricePer1k: 0.00015,
  outputPricePer1k: 0.0006,
  cacheTtlSec: 60,
  ttftTimeoutMs: 2000,
  status: 'ENABLED' as EntityStatus
})

/**
 * 按逻辑模型聚合展示主备拓扑卡片
 */
const modelTopologies = computed(() => {
  const map = new Map<string, RouteView[]>()
  for (const r of routes.value) {
    if (r.status !== "ENABLED" || !channels.value.some(ch => ch.id === r.providerId && ch.status === "ENABLED")) continue
    const arr = map.get(r.logicalModel) ?? []
    arr.push(r)
    map.set(r.logicalModel, arr)
  }
  return Array.from(map.entries()).map(([model, list]) => {
    const sorted = [...list].sort((a, b) => a.priority - b.priority)
    const head = sorted[0]
    const primaryNames = sorted.filter(r => r.priority === head.priority).map(r => r.providerCode)
    const fallbackSet = new Set<string>()
    for (const fb of head.fallbackChannels) {
      if (list.some(r => r.providerCode === fb.providerCode)) fallbackSet.add(fb.providerCode)
    }
    for (const r of sorted) {
      if (r.priority > head.priority) {
        fallbackSet.add(r.providerCode)
      }
    }
    return {
      logicalModel: model,
      strategy: head.strategy,
      primaryNames,
      fallbackNames: Array.from(fallbackSet),
      ttftTimeoutMs: head.ttftTimeoutMs,
      cacheTtlSec: head.cacheTtlSec,
      ruleCount: list.length
    }
  })
})

const availableFallbackOptions = computed(() =>
  channels.value.filter((c) => c.id !== form.providerId && c.status === "ENABLED" && routes.value.some(r => r.logicalModel === form.logicalModel && r.providerId === c.id && r.status === "ENABLED"))
)

async function loadData() {
  loading.value = true
  try {
    const [routeList, channelList] = await Promise.all([fetchRoutes(), fetchChannels()])
    routes.value = routeList
    channels.value = channelList
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '加载路由规则失败')
  } finally {
    loading.value = false
  }
}

function openCreateDialog() {
  dialogMode.value = 'create'
  editingId.value = null
  Object.assign(form, {
    logicalModel: '',
    providerId: channels.value[0]?.id,
    upstreamModel: '',
    priority: 1,
    weight: 100,
    fallbackChannelIds: [],
    inputPricePer1k: 0.00015,
    outputPricePer1k: 0.0006,
    cacheTtlSec: 60,
    ttftTimeoutMs: 2000,
    status: 'ENABLED' as EntityStatus
  })
  dialogVisible.value = true
}

function openEditDialog(row: RouteView) {
  dialogMode.value = 'edit'
  editingId.value = row.id
  Object.assign(form, {
    logicalModel: row.logicalModel,
    providerId: row.providerId,
    upstreamModel: row.upstreamModel,
    priority: row.priority,
    weight: row.weight,
    fallbackChannelIds: [...row.fallbackChannelIds],
    inputPricePer1k: Number(row.inputPricePer1k),
    outputPricePer1k: Number(row.outputPricePer1k),
    cacheTtlSec: row.cacheTtlSec,
    ttftTimeoutMs: row.ttftTimeoutMs,
    status: row.status
  })
  dialogVisible.value = true
}

function notifyHotReload(actionLabel: string) {
  ElNotification({
    title: `${actionLabel}成功 · 零停机热更新已生效`,
    message: '变更已写入 MySQL 并自动向 Redis Pub/Sub 通道 (prism:config:reload) 广播，所有网关实例 Caffeine 缓存已同步刷新。',
    type: 'success',
    duration: 4500
  })
}

async function handleSubmit() {
  if (!form.logicalModel.trim() || !form.providerId || !form.upstreamModel.trim()) {
    ElMessage.warning('请完整填写逻辑模型名、主渠道与上游模型名')
    return
  }

  submitting.value = true
  try {
    const cleanFallbacks = form.fallbackChannelIds.filter((id) => id !== form.providerId)
    if (dialogMode.value === 'create') {
      await createRoute({
        logicalModel: form.logicalModel.trim(),
        providerId: form.providerId,
        upstreamModel: form.upstreamModel.trim(),
        priority: form.priority,
        weight: form.weight,
        fallbackChannelIds: cleanFallbacks,
        inputPricePer1k: form.inputPricePer1k,
        outputPricePer1k: form.outputPricePer1k,
        cacheTtlSec: form.cacheTtlSec,
        ttftTimeoutMs: form.ttftTimeoutMs,
        status: form.status
      })
      notifyHotReload('路由规则创建')
    } else if (editingId.value !== null) {
      await updateRoute(editingId.value, {
        logicalModel: form.logicalModel.trim(),
        providerId: form.providerId,
        upstreamModel: form.upstreamModel.trim(),
        priority: form.priority,
        weight: form.weight,
        fallbackChannelIds: cleanFallbacks,
        inputPricePer1k: form.inputPricePer1k,
        outputPricePer1k: form.outputPricePer1k,
        cacheTtlSec: form.cacheTtlSec,
        ttftTimeoutMs: form.ttftTimeoutMs,
        status: form.status
      })
      notifyHotReload('路由规则更新')
    }
    dialogVisible.value = false
    await loadData()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '保存路由规则失败')
  } finally {
    submitting.value = false
  }
}

async function handleDelete(row: RouteView) {
  try {
    await ElMessageBox.confirm(
      `确认删除路由规则「${row.logicalModel} -> ${row.providerCode}」？`,
      '删除路由规则',
      { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' }
    )
    await deleteRoute(row.id)
    notifyHotReload('路由规则删除')
    await loadData()
  } catch (err) {
    if (err !== 'cancel') {
      ElMessage.error(err instanceof Error ? err.message : '删除路由规则失败')
    }
  }
}

onMounted(loadData)
</script>

<template>
  <div class="routes-page">
    <div class="pg-page-header">
      <div>
        <h3 class="pg-page-title">模型路由与 Pre-TTFT 回退链</h3>
        <p class="pg-page-subtitle">配置逻辑模型别名映射、主备降级链路、首字超时阈值与精确响应缓存 TTL</p>
      </div>
      <div class="actions">
        <el-button :loading="loading" @click="loadData">
          <el-icon style="margin-right: 4px"><Refresh /></el-icon>
          刷新
        </el-button>
        <el-button type="primary" @click="openCreateDialog">
          <el-icon style="margin-right: 4px"><Plus /></el-icon>
          新增路由规则
        </el-button>
      </div>
    </div>

    <!-- 主备拓扑流向一览卡片 -->
    <section class="topology-grid">
      <div v-for="topo in modelTopologies" :key="topo.logicalModel" class="pg-card topo-card">
        <div class="topo-head">
          <span class="topo-model mono-num">{{ topo.logicalModel }}</span>
          <el-tag size="small" effect="light" type="primary">{{ topo.strategy }}</el-tag>
        </div>
        <div class="topo-flow">
          <span class="flow-chip model mono-num">{{ topo.logicalModel }}</span>
          <span class="flow-arrow">→</span>
          <span class="flow-chip primary mono-num">
            主渠道 [{{ topo.primaryNames.join(', ') }}]
          </span>
          <template v-if="topo.fallbackNames.length > 0">
            <span class="flow-arrow">→</span>
            <span class="flow-chip fallback mono-num">
              备用链 [{{ topo.fallbackNames.join(' → ') }}]
            </span>
          </template>
        </div>
        <div class="topo-foot mono-num">
          <span>TTFT 超时 {{ topo.ttftTimeoutMs }} ms</span>
          <span>·</span>
          <span>缓存 TTL {{ topo.cacheTtlSec > 0 ? `${topo.cacheTtlSec}s` : '关闭' }}</span>
        </div>
      </div>
    </section>

    <!-- 完整路由规则表 -->
    <div class="pg-card">
      <div class="pg-card-header">
        <div class="pg-card-title">全部路由映射规则明细</div>
        <span class="hint-text">任意保存均自动触发 Redis Pub/Sub (prism:config:reload) 热更新</span>
      </div>
      <el-table v-loading="loading" :data="routes" stripe style="width: 100%">
        <el-table-column label="逻辑模型" width="150">
          <template #default="{ row }">
            <span class="mono-num font-bold">{{ row.logicalModel }}</span>
          </template>
        </el-table-column>

        <el-table-column label="主备拓扑流向" min-width="340">
          <template #default="{ row }">
            <div class="inline-flow mono-num">
              <el-tag size="small" type="primary" effect="dark">
                P{{ row.priority }} · {{ row.providerCode }}
              </el-tag>
              <span class="arrow-s">→</span>
              <span class="upstream-name">{{ row.upstreamModel }}</span>
              <template v-if="row.fallbackChannels.length > 0">
                <span class="arrow-s">⇢</span>
                <el-tag
                  v-for="fb in row.fallbackChannels"
                  :key="fb.id"
                  size="small"
                  type="warning"
                  effect="light"
                >
                  备: {{ fb.providerCode }}
                </el-tag>
              </template>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="权重 / 策略" width="175">
          <template #default="{ row }">
            <div class="cell-col mono-num">
              <span>权重 <b>{{ row.weight }}</b></span>
              <span class="cell-sub">{{ row.strategy }}</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="TTFT 超时 / 缓存" width="170">
          <template #default="{ row }">
            <div class="cell-col mono-num">
              <span>TTFT ≤ <b>{{ row.ttftTimeoutMs }} ms</b></span>
              <span class="cell-sub">
                Cache: {{ row.cacheTtlSec > 0 ? `${row.cacheTtlSec}s` : '关闭' }}
              </span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="计费单价 (/1k)" width="165">
          <template #default="{ row }">
            <div class="cell-col mono-num">
              <span>In: ${{ Number(row.inputPricePer1k).toFixed(5) }}</span>
              <span class="cell-sub">Out: ${{ Number(row.outputPricePer1k).toFixed(5) }}</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="状态" width="84" align="center">
          <template #default="{ row }">
            <el-tag :type="row.status === 'ENABLED' ? 'success' : 'info'" size="small" effect="plain">
              {{ row.status === 'ENABLED' ? '启用' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>

        <el-table-column label="操作" width="130" fixed="right">
          <template #default="{ row }">
            <el-button size="small" text type="primary" @click="openEditDialog(row)">编辑</el-button>
            <el-button size="small" text type="danger" @click="handleDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 新增/编辑路由弹窗 -->
    <el-dialog
      v-model="dialogVisible"
      :title="dialogMode === 'create' ? '新增路由规则' : '编辑路由规则'"
      width="580px"
      destroy-on-close
    >
      <el-form label-width="115px">
        <el-form-item label="逻辑模型别名" required>
          <el-input v-model="form.logicalModel" placeholder="例如 gpt-4o-mini / deepseek-chat" />
        </el-form-item>
        <el-form-item label="目标上游渠道" required>
          <el-select v-model="form.providerId" placeholder="选择渠道" style="width: 100%">
            <el-option
              v-for="ch in channels"
              :key="ch.id"
              :label="`${ch.providerCode} (${ch.baseUrl})`"
              :value="ch.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="上游模型名" required>
          <el-input v-model="form.upstreamModel" placeholder="转发给上游的实际 model 字段" />
        </el-form-item>
        <el-form-item label="有序备用回退链">
          <el-select
            v-model="form.fallbackChannelIds"
            multiple
            clearable
            placeholder="按选择顺序依次回退（Pre-TTFT 失败自动切换）"
            style="width: 100%"
          >
            <el-option
              v-for="ch in availableFallbackOptions"
              :key="ch.id"
              :label="`${ch.providerCode} · ${ch.providerName}`"
              :value="ch.id"
            />
          </el-select>
        </el-form-item>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="优先级">
              <el-input-number v-model="form.priority" :min="1" :max="99" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="加权权重">
              <el-input-number v-model="form.weight" :min="1" :max="1000" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="TTFT 超时(ms)">
              <el-input-number v-model="form.ttftTimeoutMs" :min="500" :max="60000" :step="500" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="缓存 TTL(秒)">
              <el-input-number v-model="form.cacheTtlSec" :min="0" :max="86400" :step="30" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="输入单价($/1k)">
              <el-input-number v-model="form.inputPricePer1k" :min="0" :step="0.0001" :precision="6" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="输出单价($/1k)">
              <el-input-number v-model="form.outputPricePer1k" :min="0" :step="0.0001" :precision="6" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="状态">
          <el-radio-group v-model="form.status">
            <el-radio value="ENABLED">启用</el-radio>
            <el-radio value="DISABLED">停用</el-radio>
          </el-radio-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">保存并触发热更新</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.routes-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.actions {
  display: flex;
  gap: 8px;
}

.topology-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(380px, 1fr));
  gap: 14px;
}

.topo-card {
  padding: 15px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.topo-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.topo-model {
  font-size: 15px;
  font-weight: 700;
  color: var(--pg-text-primary);
}

.topo-flow {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 10px 12px;
  border-radius: 8px;
  background: #f8fafc;
  border: 1px dashed #cbd5e1;
}

.flow-chip {
  font-size: 12px;
  font-weight: 600;
  padding: 3px 9px;
  border-radius: 6px;
}

.flow-chip.model {
  background: #e2e8f0;
  color: #0f172a;
}

.flow-chip.primary {
  background: #dbeafe;
  color: #1d4ed8;
}

.flow-chip.fallback {
  background: #fef3c7;
  color: #b45309;
}

.flow-arrow {
  color: #94a3b8;
  font-weight: 700;
}

.topo-foot {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--pg-text-muted);
}

.hint-text {
  font-size: 12px;
  color: #059669;
  font-weight: 500;
}

.inline-flow {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12.5px;
}

.arrow-s {
  color: #94a3b8;
  font-weight: 700;
}

.upstream-name {
  color: #334155;
  font-weight: 500;
}

.font-bold {
  font-weight: 700;
}

.cell-col {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.cell-sub {
  font-size: 12px;
  color: var(--pg-text-muted);
}
</style>
