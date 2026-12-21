<script setup lang="ts">
import { buildContext } from "@/utils/conversation"
import { session } from "@/stores/session"
import { nextTick, onMounted, onUnmounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import {
  applyMockProfile,
  fetchMockProfile,
  fetchChannels,
  fetchRoutes,
  resetChannelCircuit
} from '@/api/admin'
import type { ChannelView } from '@/types/api'
import { copyToClipboard } from '@/utils/format'

interface ChatMessage {
  id: string
  role: 'user' | 'assistant'
  content: string
  meta?: string
  complete?: boolean
}

interface TelemetryRecord {
  id: string
  timestamp: string
  httpStatus: number
  traceId: string
  requestId: string
  provider: string
  upstreamModel: string
  isFallback: boolean
  isCacheHit: boolean
  piiRedacted: boolean
  ttftMs: number | null
  totalLatencyMs: number
  remainingRpm: string | null
  remainingTpm: string | null
  promptTokens: number
  completionTokens: number
  totalTokens: number
  errorMessage: string | null
}

const router = useRouter()

// 内置演示凭证快捷选项
const presetKeys = [
  { label: '默认演示租户 (pg-sk-demo-0001)', value: 'pg-sk-demo-0001' },
  { label: 'VIP 高配额租户 (pg-sk-vip-0002)', value: 'pg-sk-vip-0002' },
  { label: '限流演示租户 5 RPM (sk-prism-demo-std-002)', value: 'sk-prism-demo-std-002' }
]

const quickPrompts = [
  {
    label: '标准流式对话',
    text: '请简要介绍 PrismGate 如何在不阻塞 Netty EventLoop 的前提下实现低 TTFT 流式代理？'
  },
  {
    label: '精确缓存验证',
    text: '什么是 Pre-TTFT 熔断与无感主备切换？请用三句话概括。'
  },
  {
    label: 'PII 脱敏验证',
    text: '请联系我的手机号 13812345678 或邮箱 alice@prismgate.io 确认企业版网关部署方案。'
  }
]

const config = reactive({
  apiKey: session.demo ? 'pg-sk-demo-0001' : '',
  history: false,
  system: '',
  maxTokens: 512,
  model: 'gpt-4o-mini',
  temperature: 0.7,
  stream: true
})

const modelOptions = ref<string[]>([])
const channels = ref<ChannelView[]>([])
const mockProfileState = ref<'NORMAL' | 'ERROR_503' | 'TIMEOUT_5S' | 'UNKNOWN'>('UNKNOWN')
const switchingMock = ref(false)

const userInput = ref(quickPrompts[0].text)
const messages = ref<ChatMessage[]>([])
const sending = ref(false)
const chatScrollRef = ref<HTMLDivElement | null>(null)
let activeAbortController: AbortController | null = null

const latestTelemetry = ref<TelemetryRecord | null>(null)
const telemetryHistory = ref<TelemetryRecord[]>([])

function scrollToBottom() {
  nextTick(() => {
    if (chatScrollRef.value) {
      chatScrollRef.value.scrollTop = chatScrollRef.value.scrollHeight
    }
  })
}

async function loadMetadata() {
  try {
    const [routeList, chList] = await Promise.all([fetchRoutes(), fetchChannels()])
    channels.value = chList
    const primary = chList.find(c => c.providerCode.includes('primary'))
    if (session.demo && primary && session.role === 'ADMIN') {
      void fetchMockProfile({ channelId: primary.id }).then(res => {
        const rule = res.mockResponse.rule as { errorRate?: number; hangRate?: number; ttftMs?: number; errorStatus?: number }
        if (!rule || switchingMock.value || mockProfileState.value !== 'UNKNOWN') return
        if (rule.errorRate === 1 && rule.errorStatus === 503) mockProfileState.value = 'ERROR_503'
        else if (rule.hangRate === 1 || rule.ttftMs === 5000) mockProfileState.value = 'TIMEOUT_5S'
        else if (!rule.errorRate && !rule.hangRate && (rule.ttftMs ?? 0) < 2000) mockProfileState.value = 'NORMAL'
      }).catch(() => { mockProfileState.value = 'UNKNOWN' })
    }
    const models = Array.from(new Set(routeList.filter((r) => r.status === 'ENABLED' && chList.some(c => c.id === r.providerId && c.status === 'ENABLED')).map((r) => r.logicalModel)))
    if (!models.length) { config.model = ""; ElMessage.warning("请先配置有效的模型路由") }
    if (models.length > 0) {
      modelOptions.value = models
      if (!models.includes(config.model)) {
        config.model = models[0]
      }
    }
  } catch {
    ElMessage.error("无法获取模型和渠道，请检查管理连接")
  }
}

function setTemperatureZeroForCache() {
  config.temperature = 0
  config.history = false
  ElMessage.success('已将 temperature 设为 0（连续发送两次相同问题即可观察 Cache HIT）')
}

async function switchMockPrimary(mode: 'NORMAL' | 'ERROR_503' | 'TIMEOUT_5S') {
  switchingMock.value = true
  try {
    const primaryChannel = channels.value.find((c) => c.providerCode.includes('primary')) || channels.value[0]
    const providerCode = primaryChannel?.providerCode || 'mock-llm-primary'

    if (mode === 'ERROR_503') {
      await applyMockProfile({
        providerCode,
        profile: 'ERROR_503',
        errorRate: 1.0,
        errorStatus: 503,
        errorMessage: 'Playground 模拟主节点 503 过载异常'
      })
      mockProfileState.value = 'ERROR_503'
      ElMessage.warning(`[${providerCode}] 已切换为「返回 503 异常」模式，立即发送请求可观察自动回退至备节点`)
    } else if (mode === 'TIMEOUT_5S') {
      await applyMockProfile({
        providerCode,
        profile: 'HIGH_LATENCY',
        ttftMs: 5000,
        hangMs: 5000,
        hangRate: 1.0,
        errorMessage: 'Playground 模拟主节点 5 秒首字超时'
      })
      mockProfileState.value = 'TIMEOUT_5S'
      ElMessage.warning(`[${providerCode}] 已切换为「模拟 5 秒超时」模式，超过 Pre-TTFT 阈值将自动切至备节点`)
    } else {
      await applyMockProfile({
        providerCode,
        profile: 'NORMAL'
      })
      if (primaryChannel) {
        await resetChannelCircuit(primaryChannel.id)
      }
      mockProfileState.value = 'NORMAL'
      ElMessage.success(`[${providerCode}] 已恢复正常响应模式，并同步重置熔断器为 CLOSED`)
    }
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : '切换上游 Mock 模式失败')
  } finally {
    switchingMock.value = false
  }
}

function abortCurrentRequest() {
  if (activeAbortController) {
    activeAbortController.abort()
    ElMessage.info('已主动中断流式生成')
  }
}

function clearChat() {
  if (sending.value) abortCurrentRequest()
  messages.value = []
}

async function sendMessage() {
  if (sending.value || !config.model) return
  const prompt = userInput.value.trim()
  const options = { ...config }
  const context = buildContext(messages.value, options.history, options.system)
  if (!prompt) {
    ElMessage.warning('请输入测试提问内容')
    return
  }
  if (!config.apiKey.trim()) {
    ElMessage.warning('请选择或输入访问凭证 API Key')
    return
  }

  const userMsg: ChatMessage = {
    id: `u-${Date.now()}`,
    role: 'user',
    content: prompt
  }
  const assistantMsg = reactive<ChatMessage>({
    id: `a-${Date.now()}`,
    role: 'assistant',
    content: ''
  })
  messages.value.push(userMsg, assistantMsg)
  scrollToBottom()

  sending.value = true
  activeAbortController = new AbortController()
  const startPerf = performance.now()
  let firstTokenPerf: number | null = null

  const telemetry: TelemetryRecord = {
    id: `tel-${Date.now()}`,
    timestamp: new Date().toLocaleTimeString('zh-CN', { hour12: false }),
    httpStatus: 0,
    traceId: '-',
    requestId: '-',
    provider: '-',
    upstreamModel: '-',
    isFallback: false,
    isCacheHit: false,
    piiRedacted: false,
    ttftMs: null,
    totalLatencyMs: 0,
    remainingRpm: null,
    remainingTpm: null,
    promptTokens: 0,
    completionTokens: 0,
    totalTokens: 0,
    errorMessage: null
  }
  latestTelemetry.value = telemetry

  try {
    const resp = await fetch('/v1/chat/completions', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${options.apiKey.trim()}`
      },
      body: JSON.stringify({
        model: options.model,
        temperature: options.temperature,
        stream: options.stream,
        stream_options: options.stream ? { include_usage: true } : undefined,
        max_tokens: options.maxTokens,
        messages: [...context, { role: 'user', content: prompt }]
      }),
      signal: activeAbortController.signal
    })

    // 解析网关遥测响应头
    telemetry.httpStatus = resp.status
    telemetry.traceId = resp.headers.get('X-Trace-Id') || '-'
    telemetry.requestId = resp.headers.get('X-Request-Id') || '-'
    telemetry.provider = resp.headers.get('X-PrismGate-Provider') || '-'
    telemetry.upstreamModel = resp.headers.get('X-PrismGate-Upstream-Model') || '-'
    telemetry.isFallback = resp.headers.get('X-Prism-Fallback') === 'true'
    telemetry.isCacheHit = (resp.headers.get('X-Prism-Cache') || '').toUpperCase() === 'HIT'
    telemetry.piiRedacted = resp.headers.get('X-Prism-PII-Redacted') === 'true'
    telemetry.remainingRpm = resp.headers.get('X-RateLimit-Remaining-RPM')
    telemetry.remainingTpm = resp.headers.get('X-RateLimit-Remaining-TPM')

    if (!resp.ok) {
      const errText = await resp.text()
      let errMsg = `HTTP ${resp.status}`
      try {
        const parsedErr = JSON.parse(errText)
        errMsg = parsedErr?.error?.message || parsedErr?.message || errMsg
      } catch {
        if (errText) errMsg = errText
      }
      telemetry.errorMessage = errMsg
      telemetry.totalLatencyMs = Math.round(performance.now() - startPerf)
      assistantMsg.content = `[网关返回错误 HTTP ${resp.status}] ${errMsg}`
      latestTelemetry.value = { ...telemetry }
      telemetryHistory.value = [{ ...telemetry }, ...telemetryHistory.value].slice(0, 10)
      return
    }

    const contentType = resp.headers.get('content-type') || ''
    if (options.stream && contentType.includes('text/event-stream') && resp.body) {
      const reader = resp.body.getReader()
      const decoder = new TextDecoder('utf-8')
      let buffer = ''
      let completed = false

      while (true) {
        const { done, value } = await reader.read()
        if (done) break
        buffer += decoder.decode(value, { stream: true })

        const lines = buffer.split(/\r?\n/)
        buffer = lines.pop() ?? ''

        for (const rawLine of lines) {
          const line = rawLine.trim()
          if (!line.startsWith('data:')) continue
          const dataStr = line.slice(5).trim()
          if (dataStr === '[DONE]') { completed = true; continue }
          if (!dataStr) continue
          try {
            const chunk = JSON.parse(dataStr)
            const delta = chunk?.choices?.[0]?.delta?.content
            if (typeof delta === 'string' && delta.length > 0) {
              if (firstTokenPerf === null) {
                firstTokenPerf = performance.now()
                telemetry.ttftMs = Math.max(1, Math.round(firstTokenPerf - startPerf))
                latestTelemetry.value = { ...telemetry }
              }
              assistantMsg.content += delta
              scrollToBottom()
            }
            if (chunk?.usage) {
              telemetry.promptTokens = chunk.usage.prompt_tokens ?? telemetry.promptTokens
              telemetry.completionTokens = chunk.usage.completion_tokens ?? telemetry.completionTokens
              telemetry.totalTokens = chunk.usage.total_tokens ?? telemetry.totalTokens
            }
          } catch {
            // 忽略非 JSON SSE 注释或心跳
          }
        }
      }
      if (!completed) throw new Error("响应提前结束，未收到完成标识")
    } else {
      // 非流式 JSON 响应
      const json = await resp.json()
      firstTokenPerf = performance.now()
      telemetry.ttftMs = Math.max(1, Math.round(firstTokenPerf - startPerf))
      assistantMsg.content = json?.choices?.[0]?.message?.content || JSON.stringify(json, null, 2)
      if (json?.usage) {
        telemetry.promptTokens = json.usage.prompt_tokens ?? 0
        telemetry.completionTokens = json.usage.completion_tokens ?? 0
        telemetry.totalTokens = json.usage.total_tokens ?? 0
      }
    }

    telemetry.totalLatencyMs = Math.max(1, Math.round(performance.now() - startPerf))
    if (telemetry.ttftMs === null) {
      telemetry.ttftMs = telemetry.totalLatencyMs
    }
    userMsg.complete = true
    assistantMsg.complete = true
    assistantMsg.meta = `${telemetry.provider} · TTFT ${telemetry.ttftMs}ms · Total ${telemetry.totalLatencyMs}ms`
    latestTelemetry.value = { ...telemetry }
    telemetryHistory.value = [{ ...telemetry }, ...telemetryHistory.value].slice(0, 10)
    scrollToBottom()
  } catch (err) {
    if (err instanceof DOMException && err.name === 'AbortError') {
      telemetry.errorMessage = '客户端主动取消'
      assistantMsg.content += '\n[已取消]'
    } else {
      const msg = err instanceof Error ? err.message : '请求失败'
      telemetry.errorMessage = msg
      assistantMsg.content += `\n[请求异常] ${msg}`
    }
    telemetry.totalLatencyMs = Math.round(performance.now() - startPerf)
    latestTelemetry.value = { ...telemetry }
  } finally {
    sending.value = false
    activeAbortController = null
  }
}

async function copyTraceId(traceId: string) {
  if (!traceId || traceId === '-') return
  const ok = await copyToClipboard(traceId)
  if (ok) ElMessage.success('TraceId 已复制')
}

function jumpToTraceLog(traceId: string) {
  if (!traceId || traceId === '-') return
  router.push({ path: '/audit', query: { traceId } })
}

onMounted(loadMetadata)
onUnmounted(() => activeAbortController?.abort())
</script>

<template>
  <div class="playground-grid">
    <!-- ==================== 左栏：参数配置 + 上游状态模拟面板 ==================== -->
    <aside class="pg-card panel-col">
      <div class="pg-card-header">
        <div class="pg-card-title">
          <el-icon color="#2563eb"><Setting /></el-icon>
          请求参数与故障演练
        </div>
      </div>
      <div class="pg-card-body config-body">
        <div class="field-block">
          <label class="field-label">访问凭证 (API Key)</label>
          <el-input v-model="config.apiKey" :disabled="sending" type="password" show-password autocomplete="off" placeholder="输入 API Key" />
          <el-select v-if="session.demo" :disabled="sending" placeholder="切换演示租户" @change="(value: string) => config.apiKey = value">
            <el-option v-for="item in presetKeys" :key="item.value" :label="item.label.split(' (')[0]" :value="item.value" />
          </el-select>
        </div>

        <div class="field-block">
          <label class="field-label">逻辑模型别名 (model)</label>
          <el-select :disabled="sending" v-model="config.model" style="width: 100%">
            <el-option v-for="m in modelOptions" :key="m" :label="m" :value="m" />
          </el-select>
        </div>

        <div class="field-block">
          <div class="label-row">
            <label class="field-label">Temperature</label>
            <span class="mono-num temp-val">{{ config.temperature.toFixed(1) }}</span>
          </div>
          <el-slider v-model="config.temperature" :min="0" :max="1" :step="0.1" />
          <el-button
            size="small"
            type="success"
            plain
            style="width: 100%; margin-top: 4px"
            @click="setTemperatureZeroForCache"
          >
            设为 0 验证精确缓存 (Cache HIT)
          </el-button>
        </div>

        <div class="field-block switch-row">
          <label class="field-label" style="margin: 0">SSE 流式输出 (stream)</label>
          <el-switch :disabled="sending" v-model="config.stream" active-text="开启" inactive-text="关闭" inline-prompt />
        </div>

        <el-divider style="margin: 8px 0" />

        <!-- 上游状态模拟面板 -->
        <div class="field-block">
          <label class="field-label">系统提示词</label>
          <el-input type="textarea" v-model="config.system" :disabled="sending" :rows="2" />
          <div class="label-row"><span>保留对话上下文</span><el-switch v-model="config.history" :disabled="sending" /></div>
          <div class="label-row"><span>输出上限</span><el-input-number v-model="config.maxTokens" size="small" :min="1" :max="65536" :disabled="sending" /></div>
        </div>
        <div v-if="session.demo && session.role === 'ADMIN'" class="mock-panel">
          <div class="mock-head">
            <span class="mock-title">上游状态模拟面板</span>
            <el-tag
              :type="mockProfileState === 'NORMAL' ? 'success' : 'danger'"
              size="small"
              effect="dark"
            >
              {{ mockProfileState === 'UNKNOWN' ? '状态未确认' : mockProfileState === 'NORMAL' ? '正常' : mockProfileState === 'ERROR_503' ? '503 故障' : '5s 超时' }}
            </el-tag>
          </div>
          <p class="mock-desc">
            通过 <code>/api/admin/mock/profile</code> 实时注入主节点故障，用于演示 Pre-TTFT 无感回退至备节点。
          </p>
          <div class="mock-btn-stack">
            <el-button
              size="small"
              type="danger"
              plain
              :loading="switchingMock"
              @click="switchMockPrimary('ERROR_503')"
            >
              主节点返回 503 异常
            </el-button>
            <el-button
              size="small"
              type="warning"
              plain
              :loading="switchingMock"
              @click="switchMockPrimary('TIMEOUT_5S')"
            >
              主节点模拟 5 秒超时
            </el-button>
            <el-button
              size="small"
              type="success"
              plain
              :loading="switchingMock"
              @click="switchMockPrimary('NORMAL')"
            >
              恢复正常并重置熔断
            </el-button>
          </div>
        </div>
      </div>
    </aside>

    <!-- ==================== 中栏：实时 SSE 流式对话工作区 ==================== -->
    <section class="pg-card panel-col chat-col">
      <div class="pg-card-header">
        <div class="pg-card-title">
          <span class="status-dot green"></span>
          OpenAI 协议流式对话（POST /v1/chat/completions）
        </div>
        <div class="chat-head-actions">
          <el-button size="small" text @click="clearChat">清空会话</el-button>
        </div>
      </div>

      <div ref="chatScrollRef" class="chat-messages">
        <div v-if="messages.length === 0" class="chat-empty">
          <div class="empty-title">准备就绪 · 实时直连 PrismGate 数据面</div>
          <p class="empty-sub">选择下方快捷测试用例，或在底部输入任意 Prompt 发起真实网关请求</p>
          <div class="quick-list">
            <button
              v-for="q in quickPrompts"
              :key="q.label"
              class="quick-chip"
              @click="userInput = q.text"
            >
              <strong>{{ q.label }}</strong>
              <span>{{ q.text }}</span>
            </button>
          </div>
        </div>

        <div
          v-for="msg in messages"
          :key="msg.id"
          class="msg-bubble"
          :class="msg.role"
        >
          <div class="msg-role">
            <span>{{ msg.role === 'user' ? 'User' : 'PrismGate Assistant' }}</span>
            <span v-if="msg.meta" class="msg-meta mono-num">{{ msg.meta }}</span>
          </div>
          <div class="msg-content" aria-live="polite">
            {{ msg.content || (sending && msg.role === 'assistant' ? '正在等待首字响应 (TTFT)...' : '') }}
            <span v-if="sending && msg.role === 'assistant' && msg.id === messages[messages.length - 1]?.id" class="cursor-blink">▍</span>
          </div>
        </div>
      </div>

      <div class="chat-composer">
        <div class="composer-shortcuts">
          <el-button
            v-for="q in quickPrompts"
            :key="q.label"
            size="small"
            text
            type="primary"
            @click="userInput = q.text"
          >
            {{ q.label }}
          </el-button>
        </div>
        <div class="composer-row">
          <el-input
            v-model="userInput"
            type="textarea"
            :rows="2"
            resize="none"
            placeholder="输入对话内容，按 Ctrl + Enter 立即发送..."
            @keydown.ctrl.enter.prevent="sendMessage"
          />
          <div class="composer-btns">
            <el-button
              v-if="sending"
              type="danger"
              @click="abortCurrentRequest"
            >
              中断
            </el-button>
            <el-button
              v-else
              type="primary"
              @click="sendMessage"
            >
              发送请求
            </el-button>
          </div>
        </div>
      </div>
    </section>

    <!-- ==================== 右栏：实时响应头与性能遥测面板 ==================== -->
    <aside class="pg-card panel-col">
      <div class="pg-card-header">
        <div class="pg-card-title">
          <el-icon color="#10b981"><DataAnalysis /></el-icon>
          实时遥测解析面板
        </div>
      </div>
      <div class="pg-card-body telemetry-body">
        <el-empty v-if="!latestTelemetry" description="发送请求后将在此解析响应头与耗时遥测" :image-size="68" />

        <template v-else>
          <!-- 治理状态醒目标签 -->
          <div class="tel-flags">
            <el-tag
              :type="latestTelemetry.httpStatus >= 200 && latestTelemetry.httpStatus < 300 ? 'success' : 'danger'"
              effect="dark"
              class="mono-num"
            >
              HTTP {{ latestTelemetry.httpStatus || '...' }}
            </el-tag>
            <el-tag :type="latestTelemetry.isFallback ? 'warning' : 'info'" :effect="latestTelemetry.isFallback ? 'dark' : 'plain'">
              {{ latestTelemetry.isFallback ? 'Fallback 已触发' : '未触发 Fallback' }}
            </el-tag>
            <el-tag :type="latestTelemetry.isCacheHit ? 'success' : 'info'" :effect="latestTelemetry.isCacheHit ? 'dark' : 'plain'">
              {{ latestTelemetry.isCacheHit ? 'Cache HIT' : 'Cache MISS' }}
            </el-tag>
          </div>

          <!-- PII 脱敏保护生效提示 -->
          <el-alert
            v-if="latestTelemetry.piiRedacted"
            type="success"
            show-icon
            :closable="false"
            title="PII 字段掩码脱敏已生效"
            description="网关安全护栏已自动识别并掩码手机号/邮箱等敏感信息（X-Prism-PII-Redacted: true）"
          />

          <!-- 核心延迟卡片 -->
          <div class="tel-kpi-grid mono-num">
            <div class="tel-kpi">
              <span class="tk">真实 TTFT</span>
              <span class="tv primary">{{ latestTelemetry.ttftMs !== null ? `${latestTelemetry.ttftMs} ms` : '-' }}</span>
            </div>
            <div class="tel-kpi">
              <span class="tk">端到端总耗时</span>
              <span class="tv">{{ latestTelemetry.totalLatencyMs }} ms</span>
            </div>
            <div class="tel-kpi">
              <span class="tk">Total Tokens</span>
              <span class="tv">{{ latestTelemetry.totalTokens }}</span>
            </div>
            <div class="tel-kpi">
              <span class="tk">剩余 RPM / TPM</span>
              <span class="tv small">{{ latestTelemetry.remainingRpm ?? '-' }} / {{ latestTelemetry.remainingTpm ?? '-' }}</span>
            </div>
          </div>

          <!-- 关键遥测键值表 -->
          <div class="tel-kv-list mono-num">
            <div class="kv-row">
              <span class="kv-k">TraceId</span>
              <div class="kv-v-wrap">
                <span class="kv-v">{{ latestTelemetry.traceId }}</span>
                <el-button size="small" text type="primary" @click="copyTraceId(latestTelemetry.traceId)">复制</el-button>
                <el-button size="small" text type="primary" @click="jumpToTraceLog(latestTelemetry.traceId)">详情</el-button>
              </div>
            </div>
            <div class="kv-row">
              <span class="kv-k">命中渠道</span>
              <span class="kv-v provider-val">{{ latestTelemetry.provider }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-k">上游模型</span>
              <span class="kv-v">{{ latestTelemetry.upstreamModel }}</span>
            </div>
            <div class="kv-row">
              <span class="kv-k">Token 拆解</span>
              <span class="kv-v">In {{ latestTelemetry.promptTokens }} / Out {{ latestTelemetry.completionTokens }}</span>
            </div>
          </div>

          <!-- 最近请求遥测对比 -->
          <div v-if="telemetryHistory.length > 0" class="history-section">
            <div class="history-title">本次会话遥测记录</div>
            <div class="history-list">
              <div v-for="rec in telemetryHistory" :key="rec.id" class="history-item mono-num">
                <span class="h-time">{{ rec.timestamp }}</span>
                <span class="h-prov">{{ rec.provider }}</span>
                <span v-if="rec.isCacheHit" class="h-badge hit">HIT</span>
                <span v-else-if="rec.isFallback" class="h-badge fb">FB</span>
                <span class="h-ms">{{ rec.ttftMs ?? '-' }}ms</span>
              </div>
            </div>
          </div>
        </template>
      </div>
    </aside>
  </div>
</template>

<style scoped>
.playground-grid {
  display: grid;
  grid-template-columns: 300px minmax(0, 1fr) 330px;
  gap: 16px;
  height: calc(100vh - 108px);
  min-height: 580px;
}

@media (max-width: 1280px) {
  .playground-grid {
    grid-template-columns: 270px minmax(0, 1fr) 290px;
  }
}

@media (max-width: 1024px) {
  .playground-grid {
    grid-template-columns: 1fr;
    height: auto;
  }
}

.panel-col {
  display: flex;
  flex-direction: column;
  min-height: 0;
  overflow: hidden;
}

.config-body,
.telemetry-body {
  flex: 1;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.field-block {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.field-label {
  font-size: 12.5px;
  font-weight: 600;
  color: #334155;
}

.label-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.temp-val {
  font-size: 13px;
  font-weight: 700;
  color: #2563eb;
}

.switch-row {
  flex-direction: row;
  align-items: center;
  justify-content: space-between;
}

.mock-panel {
  padding: 12px;
  border-radius: 10px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.mock-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.mock-title {
  font-size: 13px;
  font-weight: 700;
  color: #0f172a;
}

.mock-desc {
  margin: 0;
  font-size: 11.5px;
  color: #64748b;
  line-height: 1.45;
}

.mock-desc code {
  font-family: var(--pg-mono);
  background: #e2e8f0;
  padding: 1px 4px;
  border-radius: 4px;
  color: #0f172a;
}

.mock-btn-stack {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.mock-btn-stack :deep(.el-button + .el-button) {
  margin-left: 0;
}

.chat-col {
  background: #ffffff;
}

.chat-messages {
  flex: 1;
  overflow-y: auto;
  padding: 18px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  background: #f8fafc;
}

.chat-empty {
  margin: auto;
  max-width: 520px;
  text-align: center;
}

.empty-title {
  font-size: 16px;
  font-weight: 700;
  color: #0f172a;
}

.empty-sub {
  font-size: 12.5px;
  color: #64748b;
  margin: 6px 0 16px;
}

.quick-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.quick-chip {
  text-align: left;
  padding: 10px 13px;
  border-radius: 10px;
  border: 1px solid #e2e8f0;
  background: #ffffff;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 3px;
  transition: all 0.15s ease;
}

.quick-chip:hover {
  border-color: #3b82f6;
  background: #eff6ff;
}

.quick-chip strong {
  font-size: 12.5px;
  color: #1d4ed8;
}

.quick-chip span {
  font-size: 12px;
  color: #475569;
}

.msg-bubble {
  max-width: 90%;
  padding: 11px 14px;
  border-radius: 12px;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.msg-bubble.user {
  align-self: flex-end;
  background: #2563eb;
  color: #ffffff;
}

.msg-bubble.assistant {
  align-self: flex-start;
  background: #ffffff;
  color: #0f172a;
  border: 1px solid #e2e8f0;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
}

.msg-role {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 11px;
  font-weight: 600;
  opacity: 0.8;
}

.msg-content {
  font-size: 13.5px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-word;
}

.cursor-blink {
  display: inline-block;
  color: #2563eb;
  animation: blink 0.9s steps(2, start) infinite;
}

@keyframes blink {
  to {
    visibility: hidden;
  }
}

.chat-composer {
  padding: 10px 14px 14px;
  border-top: 1px solid #e2e8f0;
  background: #ffffff;
}

.composer-shortcuts {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-bottom: 6px;
  flex-wrap: wrap;
}

.composer-row {
  display: flex;
  gap: 10px;
  align-items: stretch;
}

.composer-btns {
  display: flex;
  align-items: stretch;
}

.composer-btns .el-button {
  height: 100%;
  min-width: 92px;
}

.tel-flags {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.tel-kpi-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
}

.tel-kpi {
  padding: 10px 11px;
  border-radius: 9px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.tk {
  font-size: 11px;
  color: #64748b;
}

.tv {
  font-size: 16px;
  font-weight: 700;
  color: #0f172a;
}

.tv.primary {
  color: #2563eb;
}

.tv.small {
  font-size: 12.5px;
}

.tel-kv-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 9px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  font-size: 12px;
}

.kv-row {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.kv-k {
  color: #64748b;
  font-size: 11px;
}

.kv-v-wrap {
  display: flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}

.kv-v {
  color: #0f172a;
  font-weight: 600;
  word-break: break-all;
}

.provider-val {
  color: #059669;
}

.history-section {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.history-title {
  font-size: 12px;
  font-weight: 700;
  color: #475569;
}

.history-list {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.history-item {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 6px 8px;
  border-radius: 7px;
  background: #f8fafc;
  border: 1px solid #eef2f6;
  font-size: 11.5px;
}

.h-time {
  color: #94a3b8;
}

.h-prov {
  flex: 1;
  color: #1e293b;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.h-badge {
  font-size: 10px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 4px;
}

.h-badge.hit {
  background: #d1fae5;
  color: #065f46;
}

.h-badge.fb {
  background: #fef3c7;
  color: #92400e;
}

.h-ms {
  font-weight: 700;
  color: #2563eb;
}
</style>
