import { createRouter, createWebHistory, type RouteRecordRaw } from 'vue-router'
import ConsoleLayout from '@/layout/ConsoleLayout.vue'

const routes: RouteRecordRaw[] = [
  { path: '/usage', component: () => import('@/views/UsageView.vue') },
  {
    path: '/',
    component: ConsoleLayout,
    redirect: '/dashboard',
    children: [
      {
        path: 'dashboard',
        name: 'Dashboard',
        component: () => import('@/views/DashboardView.vue'),
        meta: {
          title: '实时观测大盘',
          subtitle: '秒级 QPS、TTFT 分位延迟、上游熔断健康度与成本聚合',
          icon: 'Odometer'
        }
      },
      {
        path: 'channels',
        name: 'Channels',
        component: () => import('@/views/ChannelsView.vue'),
        meta: {
          title: '渠道池与健康治理',
          subtitle: '上游模型节点配置、主动探活测速与三态熔断器运维控制',
          icon: 'Connection'
        }
      },
      {
        path: 'api-keys',
        name: 'ApiKeys',
        component: () => import('@/views/ApiKeysView.vue'),
        meta: {
          title: '访问凭证与配额',
          subtitle: '多租户 API Key 生命周期管理、RPM/TPM 限流与预算追踪',
          icon: 'Key'
        }
      },
      {
        path: 'routes',
        name: 'Routes',
        component: () => import('@/views/RoutesView.vue'),
        meta: {
          title: '路由与回退链',
          subtitle: '逻辑模型主备拓扑编排、Pre-TTFT 超时降级与缓存策略热更新',
          icon: 'Share'
        }
      },
      {
        path: 'audit',
        name: 'Audit',
        component: () => import('@/views/AuditView.vue'),
        meta: {
          title: '请求日志与告警中心',
          subtitle: '全链路 Trace 耗时拆解、Token 账单检索与系统告警确认',
          icon: 'Document'
        }
      },
      {
        path: 'playground',
        name: 'Playground',
        component: () => import('@/views/PlaygroundView.vue'),
        meta: {
          title: '在线流式调试台',
          subtitle: '真实 OpenAI 协议 SSE 逐字调试、故障注入演练与实时遥测面板',
          icon: 'ChatLineRound'
        }
      }
    ]
  }
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

export default router
