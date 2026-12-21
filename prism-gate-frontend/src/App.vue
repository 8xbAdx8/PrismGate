<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { useRealtimeStore } from '@/stores/realtime'
import { session } from '@/stores/session'

const portal = window.location.pathname === '/usage'
const realtime = useRealtimeStore()
const key = ref('')
const loading = ref(true)
const error = ref('')
async function authenticate(method: 'GET' | 'POST' | 'DELETE') {
  loading.value = true
  error.value = ''
  try {
    const result = await fetch('/api/session', { method, headers: method === 'POST'
      ? { 'X-Prism-Admin': key.value.trim() } : { 'X-Prism-UI': '1' } })
    if (result.ok && method !== 'DELETE') {
      session.role = result.headers.get('X-Prism-Role') || ''
      session.demo = result.headers.get('X-Prism-Demo') === 'true'
      if (session.role) realtime.connect()
    } else {
      closeSession()
      if (method === 'POST') error.value = '登录失败，请检查管理令牌'
    }
  } catch {
    error.value = '无法连接管理服务，请稍后再试'
  } finally {
    key.value = ''
    loading.value = false
  }
}
function closeSession() {
  session.role = ''
  session.demo = false
  realtime.disconnect()
  realtime.snapshot = null
}
function logout() { closeSession(); void authenticate('DELETE') }
onMounted(() => {
  if (portal) return
  window.addEventListener('expired', closeSession)
  window.addEventListener('logout', logout)
  void authenticate('GET')
})
onUnmounted(() => {
  window.removeEventListener('expired', closeSession)
  window.removeEventListener('logout', logout)
  realtime.disconnect()
})
</script>
<template>
  <router-view v-if="portal || session.role" />
  <main v-else class="login">
    <form @submit.prevent="authenticate('POST')">
      <h1>PrismGate</h1>
      <h2>登录网关管理台</h2>
      <label for="token">管理令牌</label>
      <el-input id="token" v-model="key" type="password" autocomplete="current-password" show-password />
      <span role="alert">{{ error }}</span>
      <el-button :disabled="!key.trim()" :loading="loading" type="primary" native-type="submit">登录</el-button>
    <a href="/usage" style="color:#a5ceff">使用租户 API Key 查询用量 →</a>
    </form>
  </main>
</template>
<style scoped>
.login { display:grid; place-items:center; min-height:100dvh; background:#101b30; color:white }
form { display:grid; gap:14px; width:min(85vw,340px) }
h1 { color:#83bdfe; letter-spacing:-1px; margin:0 }
h2 { font-size:20px; margin:0 0 18px }
span { color:#fca5a5 }
</style>
