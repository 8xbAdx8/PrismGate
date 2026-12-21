import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

// ============================================================================
// 01-sse-concurrency.js: 高并发 SSE 长连接吞吐与延迟基准
// 目标:
//   1. 先测直连 Mock 上游基线 TTFB / 总耗时 (direct_baseline)
//   2. 再以 20 -> 50 -> 100 梯度并发持续 60s 压测网关流式接口 (gateway_sse_ramp)
//   3. 对比两组 TTFB 分位数 (P50 / P95 / P99) 与平均 QPS
// ============================================================================

const GATEWAY_URL = __ENV.GATEWAY_URL || 'http://prism-gate-frontend:80';
const MOCK_PRIMARY_URL = __ENV.MOCK_PRIMARY_URL || 'http://mock-llm-primary:9001';
const API_KEY = __ENV.API_KEY || 'pg-sk-vip-0002';

const directTtfbMs = new Trend('direct_ttfb_ms', true);
const directTotalMs = new Trend('direct_total_ms', true);
const directSuccessRate = new Rate('direct_success_rate');

const gatewayTtfbMs = new Trend('gateway_ttfb_ms', true);
const gatewayTotalMs = new Trend('gateway_total_ms', true);
const gatewaySuccessRate = new Rate('gateway_success_rate');
const gatewayTotalRequests = new Counter('gateway_total_requests');
const gatewayErrorRequests = new Counter('gateway_error_requests');

export const options = {
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    direct_baseline: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '10s', target: 20 },
        { duration: '15s', target: 50 },
        { duration: '35s', target: 100 },
        { duration: '5s', target: 0 },
      ],
      exec: 'runDirectBaseline',
      startTime: '0s',
    },
    gateway_sse_ramp: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '10s', target: 20 },
        { duration: '15s', target: 50 },
        { duration: '35s', target: 100 },
        { duration: '5s', target: 0 },
      ],
      exec: 'runGatewaySse',
      startTime: '100s',
    },
  },
  thresholds: {
    gateway_success_rate: ['rate>0.99'],
    gateway_ttfb_ms: ['p(99)<500'],
  },
};

export function setup() {
  // 预热 Mock 上游与网关 JIT/连接池，避免冷启动影响基线公平性
  const body = JSON.stringify({
    model: 'gpt-4o-mini',
    stream: true,
    temperature: 0.8,
    messages: [{ role: 'user', content: 'warmup' }],
  });
  for (let i = 0; i < 10; i++) {
    http.post(`${MOCK_PRIMARY_URL}/v1/chat/completions`, body, { headers: { 'Content-Type': 'application/json' } });
    http.post(`${GATEWAY_URL}/v1/chat/completions`, body, {
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${API_KEY}` },
    });
  }
}

export function runDirectBaseline() {
  const payload = JSON.stringify({
    model: 'mock-gpt-4o-mini-primary',
    stream: true,
    temperature: 0.8,
    messages: [{ role: 'user', content: 'PrismGate streaming benchmark' }],
  });

  const res = http.post(`${MOCK_PRIMARY_URL}/v1/chat/completions`, payload, {
    headers: { 'Content-Type': 'application/json' },
    timeout: '30s',
  });

  const ok = check(res, {
    'direct status is 200': (r) => r.status === 200,
    'direct stream contains DONE': (r) => r.body && r.body.includes('[DONE]'),
  });
  directSuccessRate.add(ok);
  if (ok) {
    directTtfbMs.add(res.timings.waiting);
    directTotalMs.add(res.timings.duration);
  }
  sleep(0.05);
}

export function runGatewaySse() {
  const payload = JSON.stringify({
    model: 'gpt-4o-mini',
    stream: true,
    temperature: 0.8,
    messages: [{ role: 'user', content: 'PrismGate streaming benchmark' }],
  });

  const res = http.post(`${GATEWAY_URL}/v1/chat/completions`, payload, {
    headers: {
      'Content-Type': 'application/json',
      Authorization: `Bearer ${API_KEY}`,
    },
    timeout: '30s',
  });

  gatewayTotalRequests.add(1);
  const ok = check(res, {
    'gateway status is 200': (r) => r.status === 200,
    'gateway stream contains DONE': (r) => r.body && r.body.includes('[DONE]'),
  });
  gatewaySuccessRate.add(ok);
  if (ok) {
    gatewayTtfbMs.add(res.timings.waiting);
    gatewayTotalMs.add(res.timings.duration);
  } else {
    gatewayErrorRequests.add(1);
  }
  sleep(0.05);
}

function fmt(v, digits = 2) {
  return typeof v === 'number' && !Number.isNaN(v) ? v.toFixed(digits) : 'N/A';
}

export function handleSummary(data) {
  const m = data.metrics;
  const gwReqs = m.gateway_total_requests?.values?.count || 0;
  const gwErrs = m.gateway_error_requests?.values?.count || 0;
  const gwRate = (m.gateway_success_rate?.values?.rate || 0) * 100;
  const gwQps = gwReqs / 65.0; // gateway_sse_ramp 总持续 65 秒

  const dP50 = m.direct_ttfb_ms?.values?.med;
  const dP95 = m.direct_ttfb_ms?.values?.['p(95)'];
  const dP99 = m.direct_ttfb_ms?.values?.['p(99)'];

  const gP50 = m.gateway_ttfb_ms?.values?.med;
  const gP95 = m.gateway_ttfb_ms?.values?.['p(95)'];
  const gP99 = m.gateway_ttfb_ms?.values?.['p(99)'];
  const gTotalP50 = m.gateway_total_ms?.values?.med;
  const gTotalP95 = m.gateway_total_ms?.values?.['p(95)'];
  const gTotalP99 = m.gateway_total_ms?.values?.['p(99)'];

  const summary = `
================ [01-sse-concurrency 基准汇总] ================
目标入口: ${GATEWAY_URL}
直连基线: ${MOCK_PRIMARY_URL}
---------------------------------------------------------------
网关总请求数       : ${gwReqs} (失败: ${gwErrs})
网关平均 QPS (65s) : ${fmt(gwQps)} req/s
网关成功率         : ${fmt(gwRate)}%
---------------------------------------------------------------
直连基线 TTFB      : P50=${fmt(dP50)}ms | P95=${fmt(dP95)}ms | P99=${fmt(dP99)}ms
网关端到端 TTFB    : P50=${fmt(gP50)}ms | P95=${fmt(gP95)}ms | P99=${fmt(gP99)}ms
两组 TTFB 分位差 : P50=${fmt(gP50 - dP50)}ms | P95=${fmt(gP95 - dP95)}ms | P99=${fmt(gP99 - dP99)}ms
网关流式总耗时     : P50=${fmt(gTotalP50)}ms | P95=${fmt(gTotalP95)}ms | P99=${fmt(gTotalP99)}ms
===============================================================
`;
  return {
    stdout: summary,
  };
}
