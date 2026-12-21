import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Gauge, Rate, Trend } from 'k6/metrics';

// ============================================================================
// 02-pre-ttft-failover.js: 主渠道异常自动回退与熔断自愈验证
// 阶段编排 (总计 65 秒):
//   - 0s ~ 15s : 正常稳态流量，全部由 mock-llm-primary 承接
//   - 15s      : 通过 /api/admin/mock/profile 将主渠道注入 ~60% 混合故障 (503 + 超时)
//                验证客户端成功率 >= 99%，记录自动回退次数与熔断器进入 OPEN 耗时
//   - 40s      : 恢复主渠道 NORMAL（不手动重置熔断器），等待 15s 冷却后自动经由 HALF_OPEN 恢复 CLOSED
//   - 55s ~ 65s: 验证流量自动切回 mock-llm-primary
// ============================================================================

const GATEWAY_URL = __ENV.GATEWAY_URL || 'http://prism-gate-frontend:80';
const adminOptions = { headers: { 'Content-Type': 'application/json', 'X-Prism-Admin': __ENV.PRISM_ADMIN_TOKEN || 'local-demo-admin' } };
const ADMIN_URL = __ENV.ADMIN_URL || 'http://prism-gate-backend:8080';
const API_KEY = __ENV.API_KEY || 'pg-sk-vip-0002';

const clientSuccessRate = new Rate('failover_client_success_rate');
const totalClientRequests = new Counter('failover_total_requests');
const fallbackTriggeredCount = new Counter('fallback_triggered_count');
const primaryServedCount = new Counter('primary_served_count');
const backupServedCount = new Counter('backup_served_count');
const recoveryPrimaryCount = new Counter('recovery_primary_served_count');
const failoverTtfbMs = new Trend('failover_ttfb_ms', true);
const circuitOpenDetectMs = new Gauge('circuit_open_detect_ms');
const circuitRecoverMs = new Gauge('circuit_recover_ms');

export const options = {
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    steady_traffic: {
      executor: 'constant-vus',
      vus: 10,
      duration: '65s',
      exec: 'sendTraffic',
      startTime: '0s',
    },
    fault_orchestrator: {
      executor: 'per-vu-iterations',
      vus: 1,
      iterations: 1,
      exec: 'orchestrateFaults',
      startTime: '0s',
      maxDuration: '70s',
    },
  },
  thresholds: {
    failover_client_success_rate: ['rate>0.99'],
  },
};

export function setup() {
  // 确保压测前主节点正常且熔断器为 CLOSED
  http.post(
    `${ADMIN_URL}/api/admin/mock/profile`,
    JSON.stringify({ providerCode: 'mock-llm-primary', profile: 'NORMAL' }),
    adminOptions
  );
  http.post(`${ADMIN_URL}/api/admin/channels/1/circuit/reset`, null, adminOptions);
  return { startTimeMs: Date.now() };
}

function getHeader(res, name) {
  const lower = name.toLowerCase();
  for (const [k, v] of Object.entries(res.headers || {})) {
    if (k.toLowerCase() === lower) {
      return Array.isArray(v) ? v[0] : v;
    }
  }
  return '';
}

export function sendTraffic(data) {
  const elapsedSec = (Date.now() - data.startTimeMs) / 1000;
  const payload = JSON.stringify({
    model: 'gpt-4o-mini',
    stream: true,
    temperature: 0.9,
    messages: [{ role: 'user', content: `failover-vu${__VU}-iter${__ITER}-${Date.now()}` }],
  });

  const res = http.post(`${GATEWAY_URL}/v1/chat/completions`, payload, {
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${API_KEY}`,
    },
    timeout: '30s',
  });

  totalClientRequests.add(1);
  const ok = check(res, {
    'failover status is 200': (r) => r.status === 200,
    'failover stream complete': (r) => r.body && r.body.includes('[DONE]'),
  });
  clientSuccessRate.add(ok);
  if (ok) {
    failoverTtfbMs.add(res.timings.waiting);
    const provider = getHeader(res, 'X-PrismGate-Provider');
    const isFallback = getHeader(res, 'X-Prism-Fallback') === 'true';
    if (isFallback) fallbackTriggeredCount.add(1);
    if (provider === 'mock-llm-primary') {
      primaryServedCount.add(1);
      if (elapsedSec >= 45) {
        recoveryPrimaryCount.add(1);
      }
    } else if (provider === 'mock-llm-backup') {
      backupServedCount.add(1);
    }
  }
  sleep(0.12);
}

function fetchPrimaryCircuitState() {
  const res = http.get(`${ADMIN_URL}/api/admin/channels`, adminOptions);
  if (res.status !== 200) return 'UNKNOWN';
  try {
    const body = res.json();
    const list = body?.data || [];
    const primary = list.find((c) => c.providerCode === 'mock-llm-primary');
    return primary ? primary.circuitState : 'UNKNOWN';
  } catch {
    return 'UNKNOWN';
  }
}

export function orchestrateFaults() {
  // 1. 前 15s 正常运行
  sleep(15);

  // 2. 第 15s 注入 ~60% 混合故障（40% 503 + 33% 3.5s 超时，综合失败率 1 - 0.6*0.67 ≈ 60%）
  const injectStart = Date.now();
  http.post(
    `${ADMIN_URL}/api/admin/mock/profile`,
    JSON.stringify({
      providerCode: 'mock-llm-primary',
      profile: 'CUSTOM',
      enabled: true,
      errorRate: 0.4,
      errorStatus: 503,
      errorMessage: 'k6 混合故障注入 HTTP 503',
      hangRate: 0.33,
      hangMs: 3500,
    }),
    adminOptions
  );

  // 轮询监控熔断器何时进入 OPEN
  let openedMs = -1;
  const faultEndTarget = injectStart + 25000; // 第 40s 结束故障期
  while (Date.now() < faultEndTarget) {
    if (openedMs < 0) {
      const state = fetchPrimaryCircuitState();
      if (state === 'OPEN') {
        openedMs = Date.now() - injectStart;
        circuitOpenDetectMs.add(openedMs);
      }
    }
    sleep(0.5);
  }

  // 3. 第 40s 恢复主渠道 NORMAL（保留熔断器自然冷却 -> HALF_OPEN -> CLOSED）
  const recoverStart = Date.now();
  http.post(
    `${ADMIN_URL}/api/admin/mock/profile`,
    JSON.stringify({ providerCode: 'mock-llm-primary', profile: 'NORMAL' }),
    adminOptions
  );

  let recoveredMs = -1;
  while (Date.now() - recoverStart < 24000) {
    const state = fetchPrimaryCircuitState();
    if (state === 'CLOSED') {
      recoveredMs = Date.now() - recoverStart;
      circuitRecoverMs.add(recoveredMs);
      break;
    }
    sleep(0.5);
  }
}

export function teardown() {
  // 压测结束后确保环境恢复干净
  http.post(
    `${ADMIN_URL}/api/admin/mock/profile`,
    JSON.stringify({ providerCode: 'mock-llm-primary', profile: 'NORMAL' }),
    adminOptions
  );
  http.post(`${ADMIN_URL}/api/admin/channels/1/circuit/reset`, null, adminOptions);
}

function fmt(v, d = 2) {
  return typeof v === 'number' && !Number.isNaN(v) ? v.toFixed(d) : 'N/A';
}

export function handleSummary(data) {
  const m = data.metrics;
  const total = m.failover_total_requests?.values?.count || 0;
  const successPct = (m.failover_client_success_rate?.values?.rate || 0) * 100;
  const fallbacks = m.fallback_triggered_count?.values?.count || 0;
  const primaryCnt = m.primary_served_count?.values?.count || 0;
  const backupCnt = m.backup_served_count?.values?.count || 0;
  const recoveredPrimary = m.recovery_primary_served_count?.values?.count || 0;
  const openMs = m.circuit_open_detect_ms?.values?.value;
  const recMs = m.circuit_recover_ms?.values?.value;

  const summary = `
================ [02-pre-ttft-failover 基准汇总] ================
客户端总请求数          : ${total}
客户端整体成功率        : ${fmt(successPct)}%
触发自动回退次数        : ${fallbacks}
主节点服务请求数        : ${primaryCnt}
备节点接管请求数        : ${backupCnt}
恢复期主节点重新接管数  : ${recoveredPrimary}
熔断器进入 OPEN 耗时    : ${openMs !== undefined ? `${fmt(openMs, 0)} ms` : '未检测到'}
故障恢复后自动 CLOSED   : ${recMs !== undefined ? `${fmt(recMs, 0)} ms` : '未检测到'}
端到端 TTFB             : P50=${fmt(m.failover_ttfb_ms?.values?.med)}ms | P95=${fmt(m.failover_ttfb_ms?.values?.['p(95)'])}ms | P99=${fmt(m.failover_ttfb_ms?.values?.['p(99)'])}ms
=================================================================
`;
  return { stdout: summary };
}
