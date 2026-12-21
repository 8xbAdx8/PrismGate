<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createApiKey,
  deleteApiKey,
  fetchApiKeys,
  resetApiKeyUsage,
  setApiKeyStatus,
  updateApiKey
} from '@/api/admin'
import type { ApiKeyView, EntityStatus } from '@/types/api'
import { copyToClipboard, formatDateTime, formatNumber, formatUsd } from '@/utils/format'

const loading = ref(false)
const apiKeys = ref<ApiKeyView[]>([])
const submitting = ref(false)

const formDialogVisible = ref(false)
const formMode = ref<'create' | 'edit'>('create')
const editingId = ref<number | null>(null)

const form = reactive({
  tenantCode: '',
  tenantName: '',
  rpmLimit: 60,
  tpmLimit: 100000,
  maxConcurrentStreams: 20,
  monthlyBudgetUsd: 100,
  status: 'ENABLED' as EntityStatus,
  remark: ''
})

// 新建成功一次性明文凭证展示弹窗
const secretDialogVisible = ref(false)
const createdSecret = ref('')
const createdTenantName = ref('')

function budgetPercent(row: ApiKeyView): number {
  const budget = Number(row.monthlyBudgetUsd || 0)
  const spent = Number(row.spentUsd || 0)
  if (budget <= 0) return spent > 0 ? 100 : 0
  return Math.round((spent / budget) * 1000) / 10
}

function budgetColor(row: ApiKeyView): string {
  const pct = budgetPercent(row)
  if (pct >= 100) return '#ef4444'
  if (pct >= 80) return '#f59e0b'
  return '#10b981'
}

async function loadData() {
  loading.value = true
  try {
    apiKeys.value = await fetchApiKeys()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '加载访问凭证列表失败')
  } finally {
    loading.value = false
  }
}

function openCreateDialog() {
  formMode.value = 'create'
  editingId.value = null
  Object.assign(form, {
    tenantCode: '',
    tenantName: '',
    rpmLimit: 60,
    tpmLimit: 100000,
    maxConcurrentStreams: 20,
    monthlyBudgetUsd: 100,
    status: 'ENABLED' as EntityStatus,
    remark: ''
  })
  formDialogVisible.value = true
}

function openEditDialog(row: ApiKeyView) {
  formMode.value = 'edit'
  editingId.value = row.id
  Object.assign(form, {
    tenantCode: row.tenantCode,
    tenantName: row.tenantName,
    rpmLimit: row.rpmLimit,
    tpmLimit: row.tpmLimit,
    maxConcurrentStreams: row.maxConcurrentStreams,
    monthlyBudgetUsd: Number(row.monthlyBudgetUsd),
    status: row.status,
    remark: row.remark ?? ''
  })
  formDialogVisible.value = true
}

async function handleSubmit() {
  if (!form.tenantName.trim()) {
    ElMessage.warning('请填写租户展示名称')
    return
  }
  submitting.value = true
  try {
    if (formMode.value === 'create') {
      const resp = await createApiKey({
        tenantCode: form.tenantCode.trim() || undefined,
        tenantName: form.tenantName.trim(),
        rpmLimit: form.rpmLimit,
        tpmLimit: form.tpmLimit,
        maxConcurrentStreams: form.maxConcurrentStreams,
        monthlyBudgetUsd: form.monthlyBudgetUsd,
        remark: form.remark.trim() || undefined
      })
      formDialogVisible.value = false
      createdSecret.value = resp.rawApiKey
      createdTenantName.value = resp.apiKey.tenantName
      secretDialogVisible.value = true
      await loadData()
    } else if (editingId.value !== null) {
      await updateApiKey(editingId.value, {
        tenantName: form.tenantName.trim(),
        rpmLimit: form.rpmLimit,
        tpmLimit: form.tpmLimit,
        maxConcurrentStreams: form.maxConcurrentStreams,
        monthlyBudgetUsd: form.monthlyBudgetUsd,
        status: form.status,
        remark: form.remark.trim()
      })
      formDialogVisible.value = false
      ElMessage.success('凭证配额已更新，并通过 Redis Pub/Sub 热更新生效')
      await loadData()
    }
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '保存访问凭证失败')
  } finally {
    submitting.value = false
  }
}

async function handleToggleStatus(row: ApiKeyView, nextEnabled: boolean) {
  const nextStatus: EntityStatus = nextEnabled ? 'ENABLED' : 'DISABLED'
  try {
    await setApiKeyStatus(row.id, nextStatus)
    ElMessage.success(`租户 [${row.tenantCode}] 已${nextEnabled ? '启用' : '停用'}并热更新`)
    await loadData()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '更新状态失败')
    await loadData()
  }
}

async function handleResetUsage(row: ApiKeyView) {
  try {
    await ElMessageBox.confirm(
      `确认重置租户「${row.tenantCode}」的已用预算统计？重置后统计起点将从当前时间重新计算。`,
      '重置已用额度',
      { type: 'warning', confirmButtonText: '确认重置', cancelButtonText: '取消' }
    )
    await resetApiKeyUsage(row.id)
    ElMessage.success(`租户 [${row.tenantCode}] 已用额度已清零`)
    await loadData()
  } catch (err) {
    if (err !== 'cancel') {
      ElMessage.error(err instanceof Error ? err.message : '重置已用额度失败')
    }
  }
}

async function handleDelete(row: ApiKeyView) {
  try {
    await ElMessageBox.confirm(
      `确认永久删除租户「${row.tenantCode}」及其 API Key 凭证？此操作不可撤销。`,
      '删除凭证',
      { type: 'warning', confirmButtonText: '确认删除', cancelButtonText: '取消' }
    )
    await deleteApiKey(row.id)
    ElMessage.success(`凭证 [${row.tenantCode}] 已删除并广播热更新`)
    await loadData()
  } catch (err) {
    if (err !== 'cancel') {
      ElMessage.error(err instanceof Error ? err.message : '删除凭证失败')
    }
  }
}

async function handleCopySecret() {
  const ok = await copyToClipboard(createdSecret.value)
  if (ok) {
    ElMessage.success('完整 API Key 已复制到剪贴板')
  } else {
    ElMessage.warning('自动复制失败，请手动选中复制')
  }
}

onMounted(loadData)
</script>

<template>
  <div class="apikeys-page">
    <div class="pg-page-header">
      <div>
        <h3 class="pg-page-title">访问凭证与配额管理</h3>
        <p class="pg-page-subtitle">数据库仅持久化 SHA-256 哈希，支持租户级 RPM / TPM 令牌桶限流与预算消耗监控</p>
      </div>
      <div class="actions">
        <el-button :loading="loading" @click="loadData">
          <el-icon style="margin-right: 4px"><Refresh /></el-icon>
          刷新
        </el-button>
        <el-button type="primary" @click="openCreateDialog">
          <el-icon style="margin-right: 4px"><Plus /></el-icon>
          颁发新凭证
        </el-button>
      </div>
    </div>

    <div class="pg-card">
      <el-table v-loading="loading" :data="apiKeys" stripe style="width: 100%">
        <el-table-column label="租户信息" min-width="190">
          <template #default="{ row }">
            <div class="cell-col">
              <span class="font-bold">{{ row.tenantName }}</span>
              <span class="cell-sub mono-num">{{ row.tenantCode }}</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="凭证前缀" width="165">
          <template #default="{ row }">
            <el-tag effect="plain" type="info" class="mono-num key-prefix">
              {{ row.apiKeyPrefix }}
            </el-tag>
          </template>
        </el-table-column>

        <el-table-column label="RPM / TPM 上限" width="195">
          <template #default="{ row }">
            <div class="cell-col mono-num">
              <span>RPM: <b>{{ formatNumber(row.rpmLimit) }}</b> req/min</span>
              <span class="cell-sub">TPM: {{ formatNumber(row.tpmLimit) }} · 并发 {{ row.maxConcurrentStreams }}</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="月度预算与消耗进度" min-width="250">
          <template #default="{ row }">
            <div class="budget-cell">
              <div class="budget-top mono-num">
                <span>
                  已用 <b>{{ formatUsd(row.spentUsd, 4) }}</b> / {{ formatUsd(row.monthlyBudgetUsd, 2) }}
                </span>
                <span
                  class="pct-label"
                  :class="{
                    warn: budgetPercent(row) >= 80 && budgetPercent(row) < 100,
                    danger: budgetPercent(row) >= 100
                  }"
                >
                  {{ budgetPercent(row).toFixed(1) }}%
                </span>
              </div>
              <el-progress
                :percentage="Math.min(100, budgetPercent(row))"
                :color="budgetColor(row)"
                :stroke-width="7"
                :show-text="false"
              />
              <span v-if="row.budgetResetAt" class="cell-sub mono-num">
                重置于 {{ formatDateTime(row.budgetResetAt) }}
              </span>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="状态" width="100" align="center">
          <template #default="{ row }">
            <el-switch
              :model-value="row.status === 'ENABLED'"
              inline-prompt
              active-text="启用"
              inactive-text="停用"
              @change="(val: string | number | boolean) => handleToggleStatus(row, Boolean(val))"
            />
          </template>
        </el-table-column>

        <el-table-column label="操作" width="210" fixed="right">
          <template #default="{ row }">
            <div class="op-group">
              <el-button size="small" text type="primary" @click="openEditDialog(row)">编辑配额</el-button>
              <el-button size="small" text type="warning" @click="handleResetUsage(row)">重置用量</el-button>
              <el-button size="small" text type="danger" @click="handleDelete(row)">删除</el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 新建/编辑凭证弹窗 -->
    <el-dialog
      v-model="formDialogVisible"
      :title="formMode === 'create' ? '颁发新访问凭证 (API Key)' : '编辑凭证与配额'"
      width="520px"
      destroy-on-close
    >
      <el-form label-width="110px">
        <el-form-item label="租户名称" required>
          <el-input v-model="form.tenantName" placeholder="例如 电商智能客服业务线" />
        </el-form-item>
        <el-form-item v-if="formMode === 'create'" label="租户编码">
          <el-input v-model="form.tenantCode" placeholder="留空自动生成唯一编码" />
        </el-form-item>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="RPM 上限">
              <el-input-number v-model="form.rpmLimit" :min="1" :max="100000" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="TPM 上限">
              <el-input-number v-model="form.tpmLimit" :min="100" :max="100000000" :step="10000" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-row :gutter="14">
          <el-col :span="12">
            <el-form-item label="并发流上限">
              <el-input-number v-model="form.maxConcurrentStreams" :min="1" :max="2000" style="width: 100%" />
            </el-form-item>
          </el-col>
          <el-col :span="12">
            <el-form-item label="月度预算($)">
              <el-input-number v-model="form.monthlyBudgetUsd" :min="0" :max="1000000" :precision="2" style="width: 100%" />
            </el-form-item>
          </el-col>
        </el-row>
        <el-form-item label="备注">
          <el-input v-model="form.remark" placeholder="业务用途或负责人说明" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="formDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">
          {{ formMode === 'create' ? '生成凭证' : '保存配额' }}
        </el-button>
      </template>
    </el-dialog>

    <!-- 一次性明文凭证展示弹窗 -->
    <el-dialog
      v-model="secretDialogVisible"
      title="新 API Key 已生成（仅展示一次）"
      width="540px"
      :close-on-click-modal="false"
    >
      <el-alert
        type="warning"
        show-icon
        :closable="false"
        title="出于安全合规要求，服务端仅持久化该凭证的 SHA-256 哈希。关闭此窗口后将无法再次查看完整明文，请立即复制保存！"
        style="margin-bottom: 16px"
      />
      <div class="secret-meta">租户：<strong>{{ createdTenantName }}</strong></div>
      <div class="secret-box">
        <code class="mono-num secret-code">{{ createdSecret }}</code>
        <el-button type="primary" @click="handleCopySecret">
          <el-icon style="margin-right: 4px"><DocumentCopy /></el-icon>
          一键复制
        </el-button>
      </div>
      <template #footer>
        <el-button type="primary" @click="secretDialogVisible = false">我已妥善保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.actions {
  display: flex;
  gap: 8px;
}

.cell-col {
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.font-bold {
  font-weight: 600;
  color: var(--pg-text-primary);
}

.cell-sub {
  font-size: 12px;
  color: var(--pg-text-muted);
}

.key-prefix {
  font-weight: 600;
}

.budget-cell {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.budget-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
}

.pct-label {
  font-weight: 700;
  color: #059669;
}

.pct-label.warn {
  color: #d97706;
}

.pct-label.danger {
  color: #dc2626;
}

.op-group {
  display: flex;
  align-items: center;
  gap: 2px;
}

.secret-meta {
  font-size: 13px;
  color: var(--pg-text-secondary);
  margin-bottom: 10px;
}

.secret-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 14px;
  background: #0f172a;
  border-radius: 10px;
}

.secret-code {
  color: #38bdf8;
  font-size: 13.5px;
  font-weight: 600;
  word-break: break-all;
}
</style>
