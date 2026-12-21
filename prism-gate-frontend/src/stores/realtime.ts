import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import type { RealtimeSnapshot } from '@/types/api'

export type SseConnectionState = 'connected' | 'reconnecting' | 'disconnected'

export const useRealtimeStore = defineStore('realtime', () => {
  const status = ref<SseConnectionState>('disconnected')
  const snapshot = ref<RealtimeSnapshot | null>(null)
  const lastUpdatedAt = ref<string | null>(null)
  const frameCount = ref(0)
  const unacknowledgedAlerts = ref(0)

  let eventSource: EventSource | null = null
  let reconnectTimer: number | null = null
  let manualClosed = false
  let retryDelayMs = 2000

  const isLive = computed(() => status.value === 'connected')

  function clearReconnectTimer() {
    if (reconnectTimer !== null) {
      window.clearTimeout(reconnectTimer)
      reconnectTimer = null
    }
  }

  function handleMessage(rawData: string) {
    try {
      const parsed = JSON.parse(rawData) as RealtimeSnapshot
      snapshot.value = parsed
      lastUpdatedAt.value = parsed.timestamp || new Date().toISOString()
      frameCount.value += 1
      status.value = 'connected'
      retryDelayMs = 2000
    } catch (err) {
      console.warn('[PrismGate SSE] 解析实时监控帧失败:', err)
    }
  }

  function connect() {
    manualClosed = false
    clearReconnectTimer()
    if (eventSource) {
      eventSource.close()
      eventSource = null
    }

    status.value = 'reconnecting'
    const es = new EventSource('/api/admin/metrics/stream')
    eventSource = es

    es.onopen = () => {
      status.value = 'connected'
      retryDelayMs = 2000
    }

    es.addEventListener('metrics', (evt: MessageEvent) => {
      handleMessage(evt.data)
    })

    es.onmessage = (evt: MessageEvent) => {
      handleMessage(evt.data)
    }

    es.onerror = () => {
      if (eventSource !== es) return
      void fetch("/api/session").then(r => {
        if (r.status === 401 && !manualClosed) window.dispatchEvent(new Event("expired"))
      }).catch(() => {})
      es.close()
      eventSource = null
      if (manualClosed) {
        status.value = 'disconnected'
        return
      }
      status.value = 'reconnecting'
      clearReconnectTimer()
      const wait = retryDelayMs
      retryDelayMs = Math.min(retryDelayMs * 1.5, 10000)
      reconnectTimer = window.setTimeout(() => {
        if (!manualClosed) {
          connect()
        }
      }, wait)
    }
  }

  function disconnect() {
    manualClosed = true
    clearReconnectTimer()
    if (eventSource) {
      eventSource.close()
      eventSource = null
    }
    status.value = 'disconnected'
  }

  function setUnacknowledgedAlerts(count: number) {
    unacknowledgedAlerts.value = Math.max(0, count)
  }

  return {
    status,
    isLive,
    snapshot,
    lastUpdatedAt,
    frameCount,
    unacknowledgedAlerts,
    connect,
    disconnect,
    setUnacknowledgedAlerts
  }
})
