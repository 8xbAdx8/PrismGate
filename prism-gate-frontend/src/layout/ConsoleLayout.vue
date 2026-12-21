<script setup lang="ts">
import { session } from "@/stores/session"
function logout() { window.dispatchEvent(new Event("logout")) }
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useRealtimeStore } from '@/stores/realtime'
import { fetchAlerts } from '@/api/admin'

const route = useRoute()
const router = useRouter()
const realtimeStore = useRealtimeStore()
const collapsed = ref(false)

const navItems = [
  { path: '/dashboard', label: '实时观测大盘', icon: 'Odometer', group: '可观测性' },
  { path: '/channels', label: '渠道池与健康治理', icon: 'Connection', group: '流量治理' },
  { path: '/api-keys', label: '访问凭证与配额', icon: 'Key', group: '流量治理' },
  { path: '/routes', label: '路由与回退链', icon: 'Share', group: '流量治理' },
  { path: '/audit', label: '日志与告警中心', icon: 'Document', group: '审计监控' },
  { path: '/playground', label: '在线流式调试台', icon: 'ChatLineRound', group: '联调演练' }
]

const pageTitle = computed(() => (route.meta.title as string) || 'PrismGate 控制台')
const pageSubtitle = computed(() => (route.meta.subtitle as string) || '')

const sseBadgeClass = computed(() => {
  if (realtimeStore.status === 'connected') return 'live'
  if (realtimeStore.status === 'reconnecting') return 'reconnecting'
  return 'offline'
})

const sseBadgeLabel = computed(() => {
  if (realtimeStore.status === 'connected') return 'Live'
  if (realtimeStore.status === 'reconnecting') return '重连中...'
  return '已断开'
})

function handleReconnect() {
  realtimeStore.connect()
}

onMounted(async () => {
  try {
    const res = await fetchAlerts({ acknowledged: false, page: 1, size: 1 })
    realtimeStore.setUnacknowledgedAlerts(res.unacknowledgedCount)
  } catch {
    // 忽略初始化告警角标获取异常
  }
})
</script>

<template>
  <div class="console-shell">
    <!-- 深色云原生侧边导航栏 -->
    <aside class="console-sidebar" :class="{ collapsed }">
      <div class="brand-area" @click="router.push('/dashboard')">
        <div class="brand-logo">
          <svg viewBox="0 0 32 32" width="24" height="24" fill="none">
            <path d="M16 3L29 26H3L16 3Z" stroke="#60a5fa" stroke-width="2.2" fill="rgba(59,130,246,0.2)" />
            <path d="M16 9L24 23H8L16 9Z" fill="url(#pgGrad)" />
            <defs>
              <linearGradient id="pgGrad" x1="8" y1="9" x2="24" y2="23" gradientUnits="userSpaceOnUse">
                <stop stop-color="#38bdf8" />
                <stop offset="1" stop-color="#6366f1" />
              </linearGradient>
            </defs>
          </svg>
        </div>
        <div v-if="!collapsed" class="brand-text">
          <div class="brand-name">PrismGate</div>
          <div class="brand-tag">AI GATEWAY CONSOLE</div>
        </div>
      </div>

      <nav class="nav-list">
        <button
          v-for="item in navItems"
          :key="item.path"
          class="nav-item"
          :class="{ active: route.path === item.path }"
          @click="router.push(item.path)"
        >
          <el-icon class="nav-icon"><component :is="item.icon" /></el-icon>
          <span v-if="!collapsed" class="nav-label">{{ item.label }}</span>
          <span
            v-if="!collapsed && item.path === '/audit' && realtimeStore.unacknowledgedAlerts > 0"
            class="nav-badge mono-num"
          >
            {{ realtimeStore.unacknowledgedAlerts > 99 ? '99+' : realtimeStore.unacknowledgedAlerts }}
          </span>
        </button>
      </nav>

      <div class="sidebar-footer">
        <div v-if="!collapsed" class="runtime-chip">
          <span class="status-dot green"></span>
          <span>WebFlux · Netty</span>
        </div>
        <button class="collapse-btn" :title="collapsed ? '展开菜单' : '折叠菜单'" @click="collapsed = !collapsed">
          <el-icon><component :is="collapsed ? 'Expand' : 'Fold'" /></el-icon>
        </button>
      </div>
    </aside>

    <!-- 右侧明亮高对比工作区 -->
    <div class="console-main">
      <header class="console-topbar">
        <div class="topbar-left">
          <h2 class="topbar-title">{{ pageTitle }}</h2>
          <span v-if="pageSubtitle" class="topbar-divider">/</span>
          <span v-if="pageSubtitle" class="topbar-sub">{{ pageSubtitle }}</span>
        </div>

        <div class="topbar-right">
          <el-button text @click="logout">{{ session.role }} · 退出</el-button>
          <div v-if="realtimeStore.snapshot" class="mini-telemetry mono-num">
            <span class="mini-label">QPS</span>
            <span class="mini-val">{{ realtimeStore.snapshot.qps.toFixed(1) }}</span>
            <span class="mini-sep">|</span>
            <span class="mini-label">SSE</span>
            <span class="mini-val">{{ realtimeStore.snapshot.activeSseStreams }}</span>
          </div>

          <el-tooltip
            :content="realtimeStore.isLive
              ? `SSE 实时监控流已连接 · 已接收 ${realtimeStore.frameCount} 帧（每 2s 推送），点击重新连接`
              : 'SSE 监控流连接中断，正在自动重连，点击立即重连'"
            placement="bottom"
          >
            <button class="sse-pill" :class="sseBadgeClass" @click="handleReconnect">
              <span
                class="status-dot"
                :class="{
                  'green pulse': realtimeStore.status === 'connected',
                  amber: realtimeStore.status === 'reconnecting',
                  red: realtimeStore.status === 'disconnected'
                }"
              ></span>
              <span class="sse-text">{{ sseBadgeLabel }}</span>
              <span class="sse-meta mono-num">SSE</span>
            </button>
          </el-tooltip>

          <el-badge
            :value="realtimeStore.unacknowledgedAlerts"
            :hidden="realtimeStore.unacknowledgedAlerts === 0"
            :max="99"
          >
            <el-button
              size="small"
              plain
              @click="router.push({ path: '/audit', query: { tab: 'alerts' } })"
            >
              <el-icon style="margin-right: 4px"><Bell /></el-icon>
              告警
            </el-button>
          </el-badge>

          <el-button
            v-if="route.path !== '/playground'"
            type="primary"
            size="small"
            @click="router.push('/playground')"
          >
            <el-icon style="margin-right: 4px"><Promotion /></el-icon>
            流式调试台
          </el-button>
        </div>
      </header>

      <main class="console-content">
        <router-view />
      </main>
    </div>
  </div>
</template>

<style scoped>
.console-shell {
  display: flex;
  width: 100%;
  height: 100vh;
  overflow: hidden;
  background: var(--pg-canvas-bg);
}

.console-sidebar {
  width: 242px;
  flex-shrink: 0;
  background: linear-gradient(180deg, #0b1220 0%, #0f172a 100%);
  color: var(--pg-sidebar-text);
  display: flex;
  flex-direction: column;
  border-right: 1px solid var(--pg-sidebar-border);
  transition: width 0.2s ease;
}

.console-sidebar.collapsed {
  width: 68px;
}

.brand-area {
  height: 60px;
  padding: 0 16px;
  display: flex;
  align-items: center;
  gap: 12px;
  cursor: pointer;
  border-bottom: 1px solid var(--pg-sidebar-border);
}

.brand-logo {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: rgba(59, 130, 246, 0.14);
  border: 1px solid rgba(96, 165, 250, 0.25);
  display: flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.brand-name {
  font-size: 16px;
  font-weight: 700;
  color: #f8fafc;
  letter-spacing: -0.02em;
  line-height: 1.15;
}

.brand-tag {
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.08em;
  color: #60a5fa;
  margin-top: 2px;
}

.nav-list {
  flex: 1;
  padding: 14px 10px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  overflow-y: auto;
}

.nav-item {
  width: 100%;
  height: 42px;
  padding: 0 12px;
  border: none;
  border-radius: 9px;
  background: transparent;
  color: #94a3b8;
  display: flex;
  align-items: center;
  gap: 11px;
  cursor: pointer;
  font-size: 13.5px;
  font-weight: 500;
  transition: all 0.16s ease;
  text-align: left;
}

.nav-item:hover {
  background: rgba(148, 163, 184, 0.1);
  color: #f1f5f9;
}

.nav-item.active {
  background: linear-gradient(90deg, rgba(37, 99, 235, 0.92), rgba(59, 130, 246, 0.85));
  color: #ffffff;
  box-shadow: 0 4px 12px rgba(37, 99, 235, 0.35);
}

.nav-icon {
  font-size: 17px;
  flex-shrink: 0;
}

.nav-label {
  flex: 1;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.nav-badge {
  background: #ef4444;
  color: #fff;
  font-size: 11px;
  font-weight: 700;
  padding: 1px 6px;
  border-radius: 999px;
}

.sidebar-footer {
  padding: 12px;
  border-top: 1px solid var(--pg-sidebar-border);
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.runtime-chip {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 11.5px;
  color: #cbd5e1;
  background: rgba(15, 23, 42, 0.65);
  border: 1px solid rgba(148, 163, 184, 0.16);
  padding: 5px 10px;
  border-radius: 8px;
  white-space: nowrap;
}

.collapse-btn {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  border: 1px solid rgba(148, 163, 184, 0.2);
  background: rgba(148, 163, 184, 0.08);
  color: #cbd5e1;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  margin-left: auto;
}

.collapse-btn:hover {
  background: rgba(148, 163, 184, 0.18);
  color: #fff;
}

.console-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  height: 100vh;
}

.console-topbar {
  height: 60px;
  flex-shrink: 0;
  background: #ffffff;
  border-bottom: 1px solid var(--pg-border);
  padding: 0 22px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}

.topbar-left {
  display: flex;
  align-items: baseline;
  gap: 10px;
  min-width: 0;
}

.topbar-title {
  margin: 0;
  font-size: 16px;
  font-weight: 700;
  color: var(--pg-text-primary);
  white-space: nowrap;
}

.topbar-divider {
  color: #cbd5e1;
}

.topbar-sub {
  font-size: 12.5px;
  color: var(--pg-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.topbar-right {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-shrink: 0;
}

.mini-telemetry {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border-radius: 8px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  font-size: 12px;
}

.mini-label {
  color: #64748b;
  font-weight: 500;
}

.mini-val {
  color: #0f172a;
  font-weight: 700;
}

.mini-sep {
  color: #cbd5e1;
}

.sse-pill {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  height: 30px;
  padding: 0 11px;
  border-radius: 999px;
  border: 1px solid;
  cursor: pointer;
  font-size: 12px;
  font-weight: 600;
  transition: all 0.15s ease;
}

.sse-pill.live {
  background: #ecfdf5;
  border-color: #a7f3d0;
  color: #065f46;
}

.sse-pill.reconnecting {
  background: #fffbeb;
  border-color: #fde68a;
  color: #92400e;
}

.sse-pill.offline {
  background: #fef2f2;
  border-color: #fecaca;
  color: #991b1b;
}

.sse-meta {
  font-size: 10.5px;
  opacity: 0.72;
}

.console-content {
  flex: 1;
  overflow-y: auto;
  padding: 20px 22px 28px;
}
@media (max-width: 1050px) {
  .topbar-sub, .topbar-divider, .mini-telemetry, .sse-meta { display:none }
  .topbar-right { gap:5px }
}
@media (max-width: 760px) {
  .console-sidebar { width:56px }
  .brand-area { padding:0 9px }
  .brand-area > div:not(.brand-logo), .nav-label, .sidebar-footer, .nav-badge, .topbar-left, .topbar-right > .el-button:last-child { display:none }
  .nav-list { padding:12px 6px }
  .nav-item { justify-content:center; padding:0 }
  .console-content { padding:12px }
  .console-topbar { padding:0 6px; justify-content:flex-end }
  .sse-pill { padding:0 6px }
  .console-shell, .console-main { height:100dvh }
}
</style>
