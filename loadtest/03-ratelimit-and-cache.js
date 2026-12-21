import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';

// ============================================================================
// 03-ratelimit-and-cache.js: 精确响应缓存加速与限流准确度验证
// 阶段编排:
//   1. cache_miss_phase (0s~12s)   : temperature=0 唯一请求 (Cache MISS 基线)
//   2. cache_hit_phase  (14s~26s)  : temperature=0 热点请求 (Cache HIT 加速对比)
//   3. ratelimit_phase  (28s~36s)  : 低配额 Key (std-tenant: 5 RPM) 高频请求验证 429 与 Retry-After
// ============================================================================

const GATEWAY_URL = __ENV.GATEWAY_URL || 'http://prism-gate-frontend:80';
const VIP_API_KEY = __ENV.VIP_API_KEY || 'pg-sk-vip-0002';
const LOW_QUOTA_KEY = __ENV.LOW_QUOTA_KEY || 'sk-prism-demo-std-002';

const HOT_PROMPTS = [
  'cache-bench-hot-prompt-alpha-01',
  'cache-bench-hot-prompt-beta-02',
  'cache-bench-hot-prompt-gamma-03',
  'cache-bench-hot-prompt-delta-04',
  'cache-bench-hot-prompt-epsilon-05',
];

const cacheMissDurationMs = new Trend('cache_miss_duration_ms', true);
const cacheMissRequests = new Counter('cache_miss_requests');

const cacheHitDurationMs = new Trend('cache_hit_duration_ms', true);
const cacheHitRequests = new Counter('cache_hit_requests');
const cacheHitAccurateRate = new Rate('cache_hit_accurate_rate');

const rlTotalRequests = new Counter('ratelimit_total_requests');
const rlAllowed200Count = new Counter('ratelimit_allowed_200_count');
const rlBlocked429Count = new Counter('ratelimit_blocked_429_count');
const rlRetryAfterValidRate = new Rate('ratelimit_retry_after_valid_rate');

export const options = {
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  scenarios: {
    cache_miss_phase: {
      executor: 'constant-vus',
      vus: 15,
      duration: '12s',
      exec: 'runCacheMiss',
      startTime: '0s',
    },
    cache_hit_phase: {
      executor: 'constant-vus',
      vus: 15,
      duration: '12s',
      exec: 'runCacheHit',
      startTime: '14s',
    },
    ratelimit_phase: {
      executor: 'shared-iterations',
      vus: 5,
      iterations: 25,
      maxDuration: '12s',
      exec: 'runRateLimitCheck',
      startTime: '28s',
    },
  },
  thresholds: {
    cache_hit_accurate_rate: ['rate>0.95'],
    ratelimit_retry_after_valid_rate: ['rate==1.0'],
  },
};

function getHeader(res, name) {
  const lower = name.toLowerCase();
  for (const [k, v] of Object.entries(res.headers || {})) {
    if (k.toLowerCase() === lower) {
      return Array.isArray(v) ? v[0] : v;
    }
  }
  return '';
}

export function setup() {
  // 预热 5 个热点 Prompt 到 Redis 精确响应缓存
  for (const prompt of HOT_PROMPTS) {
    http.post(
      `${GATEWAY_URL}/v1/chat/completions`,
      JSON.stringify({
        model: 'gpt-4o-mini',
        stream: false,
        temperature: 0,
        messages: [{ role: 'user', content: prompt }],
      }),
      {
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${VIP_API_KEY}`,
        },
        timeout: '20s',
      }
    );
  }
  // 留出 0.5 秒让异步缓存写完成
  sleep(0.5);
}

export function runCacheMiss() {
  const uniquePrompt = `cache-miss-unique-${__VU}-${__ITER}-${Date.now()}-${Math.random()}`;
  const res = http.post(
    `${GATEWAY_URL}/v1/chat/completions`,
    JSON.stringify({
      model: 'gpt-4o-mini',
      stream: false,
      temperature: 0,
      messages: [{ role: 'user', content: uniquePrompt }],
    }),
    {
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${VIP_API_KEY}`,
      },
      timeout: '20s',
    }
  );

  const ok = check(res, {
    'miss status 200': (r) => r.status === 200,
    'miss header not HIT': (r) => getHeader(r, 'X-Prism-Cache').toUpperCase() !== 'HIT',
  });
  if (ok) {
    cacheMissRequests.add(1);
    cacheMissDurationMs.add(res.timings.duration);
  }
}

export function runCacheHit() {
  const prompt = HOT_PROMPTS[(__VU + __ITER) % HOT_PROMPTS.length];
  const res = http.post(
    `${GATEWAY_URL}/v1/chat/completions`,
    JSON.stringify({
      model: 'gpt-4o-mini',
      stream: false,
      temperature: 0,
      messages: [{ role: 'user', content: prompt }],
    }),
    {
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${VIP_API_KEY}`,
      },
      timeout: '20s',
    }
  );

  const isHit = res.status === 200 && getHeader(res, 'X-Prism-Cache').toUpperCase() === 'HIT';
  cacheHitAccurateRate.add(isHit);
  check(res, {
    'hit status 200': (r) => r.status === 200,
    'hit header is HIT': () => isHit,
  });
  if (res.status === 200) {
    cacheHitRequests.add(1);
    cacheHitDurationMs.add(res.timings.duration);
  }
}

export function runRateLimitCheck() {
  const res = http.post(
    `${GATEWAY_URL}/v1/chat/completions`,
    JSON.stringify({
      model: 'gpt-4o-mini',
      stream: false,
      temperature: 0.7,
      messages: [{ role: 'user', content: `rl-check-${__VU}-${__ITER}-${Date.now()}` }],
    }),
    {
      headers: {
        'Content-Type': 'application/json',
        Authorization: `Bearer ${LOW_QUOTA_KEY}`,
      },
      timeout: '20s',
    }
  );

  rlTotalRequests.add(1);
  if (res.status === 200) {
    rlAllowed200Count.add(1);
  } else if (res.status === 429) {
    rlBlocked429Count.add(1);
    const retryAfter = parseInt(getHeader(res, 'Retry-After'), 10);
    const validRetry = !Number.isNaN(retryAfter) && retryAfter >= 1;
    rlRetryAfterValidRate.add(validRetry);
    check(res, {
      '429 has valid Retry-After': () => validRetry,
    });
  }
}

function fmt(v, d = 2) {
  return typeof v === 'number' && !Number.isNaN(v) ? v.toFixed(d) : 'N/A';
}

export function handleSummary(data) {
  const m = data.metrics;
  const missReqs = m.cache_miss_requests?.values?.count || 0;
  const hitReqs = m.cache_hit_requests?.values?.count || 0;
  const missQps = missReqs / 12.0;
  const hitQps = hitReqs / 12.0;
  const qpsSpeedup = missQps > 0 ? hitQps / missQps : 0;

  const missP50 = m.cache_miss_duration_ms?.values?.med;
  const missP95 = m.cache_miss_duration_ms?.values?.['p(95)'];
  const missP99 = m.cache_miss_duration_ms?.values?.['p(99)'];

  const hitP50 = m.cache_hit_duration_ms?.values?.med;
  const hitP95 = m.cache_hit_duration_ms?.values?.['p(95)'];
  const hitP99 = m.cache_hit_duration_ms?.values?.['p(99)'];
  const p99ReductionPct = missP99 > 0 ? ((missP99 - hitP99) / missP99) * 100 : 0;

  const rlTotal = m.ratelimit_total_requests?.values?.count || 0;
  const rl200 = m.ratelimit_allowed_200_count?.values?.count || 0;
  const rl429 = m.ratelimit_blocked_429_count?.values?.count || 0;
  const rlRetryPct = (m.ratelimit_retry_after_valid_rate?.values?.rate || 0) * 100;

  const summary = `
================ [03-ratelimit-and-cache 基准汇总] ================
[缓存加速对比 (15 VUs × 12s)]
Cache MISS 请求数 / QPS : ${missReqs} reqs | ${fmt(missQps)} req/s
Cache HIT  请求数 / QPS : ${hitReqs} reqs | ${fmt(hitQps)} req/s (QPS 提升 ${fmt(qpsSpeedup)}x)
Cache MISS 延迟         : P50=${fmt(missP50)}ms | P95=${fmt(missP95)}ms | P99=${fmt(missP99)}ms
Cache HIT  延迟         : P50=${fmt(hitP50)}ms | P95=${fmt(hitP95)}ms | P99=${fmt(hitP99)}ms (P99 降低 ${fmt(p99ReductionPct)}%)
缓存命中准确度          : ${fmt((m.cache_hit_accurate_rate?.values?.rate || 0) * 100)}%
-------------------------------------------------------------------
[限流准确度验证 (std-tenant: 5 RPM)]
发送请求总数            : ${rlTotal}
放行 (HTTP 200)         : ${rl200}
限流拦截 (HTTP 429)     : ${rl429}
429 携带合法 Retry-After: ${fmt(rlRetryPct)}%
===================================================================
`;
  return { stdout: summary };
}
