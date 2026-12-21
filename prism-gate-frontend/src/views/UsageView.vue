<script setup lang="ts">
import { ref } from 'vue'
interface Usage {
  tenant: string
  since: string
  budget: number
  spent: number
  pending: number
  remaining: number
  requests: number
  tokens: number
}
const key = ref('')
const account = ref<Usage>()
const loading = ref(false)
const message = ref('')
async function lookup() {
  if (loading.value || !key.value.trim()) return
  loading.value = true
  account.value = undefined
  message.value = ''
  try {
    const response = await fetch('/v1/usage', {
      headers: { Authorization: 'Bearer ' + key.value.trim() }, cache: 'no-store', credentials: 'omit'
    })
    if (!response.ok) throw new Error(response.status === 401 ? '凭证无效或已停用' : '暂时无法查询用量')
    account.value = await response.json()
  } catch (e) {
    message.value = e instanceof Error ? e.message : '请求失败，请稍后重试'
  } finally {
    key.value = ''
    loading.value = false
  }
}
</script>

<template>
  <main class="usage">
    <a href="/">PrismGate · 管理登录</a>
    <h1>本月用量</h1>
    <form @submit.prevent="lookup">
      <el-input aria-label="租户 API Key" type="password" autocomplete="off" placeholder="输入租户 API Key" v-model="key" />
      <el-button type="primary" native-type="submit" :loading="loading">查询</el-button>
    </form>
    <p role="alert">{{ message }}</p>
    <section v-if="account">
      <h2>{{ account.tenant }}</h2>
      <p>自 {{ account.since.replace('T',' ') }} 起 · 金额单位 USD</p>
      <div class="balance">剩余预算 <strong>{{ account.remaining.toFixed(6) }}</strong></div>
      <el-progress :percentage="account.budget ? Math.min(100, Math.round(100*(1-account.remaining/account.budget))) : 100" />
      <dl>
        <dt>预算</dt><dd>{{ account.budget.toFixed(4) }}</dd>
        <dt>已结算</dt><dd>{{ account.spent.toFixed(6) }}</dd>
        <dt>预占中</dt><dd>{{ account.pending.toFixed(6) }}</dd>
        <dt>上游请求</dt><dd>{{ account.requests.toLocaleString() }}</dd>
        <dt>已结算 Token</dt><dd>{{ account.tokens.toLocaleString() }}</dd>
      </dl>
      <el-button @click="account = undefined">清除结果</el-button>
    </section>
  </main>
</template>

<style scoped>
.usage { width:min(90%,620px); margin:6vh auto; color:#152745; font-variant-numeric:tabular-nums }
a { color:#2259aa }
form,.balance { display:flex; align-items:center; gap:12px }
section { margin-top:24px; background:white; padding:24px; border-top:3px solid #1f63c8 }
h2 { margin:0 }
p { color:#54667e }
.balance { flex-wrap:wrap; margin:20px 0 }
strong { font-size:28px }
dl { display:grid; grid-template-columns:1fr auto; gap:16px; margin:24px 0 }
dd { text-align:right }
</style>
