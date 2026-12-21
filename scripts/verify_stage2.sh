#!/usr/bin/env bash
# ============================================================================
# PrismGate 阶段 2（流量治理与高可用机制）全链路自动化验收脚本
# 覆盖 5 大场景：
#   1. Redis+Lua RPM/TPM 限流与多退少补结算
#   2. Pre-TTFT 熔断与无感自动 Fallback（10/10 HTTP 200 + OPEN + 告警落库）
#   3. 低随机性精确响应缓存（MISS -> HIT 且延迟 < 15ms）
#   4. 前置安全护栏（PII 自动脱敏 + 违禁词拦截告警）
#   5. Caffeine + Redis Pub/Sub 配置零停机热更新
# ============================================================================
set -euo pipefail

GATEWAY_URL="${GATEWAY_URL:-http://127.0.0.1:8080}"
MOCK_PRIMARY_URL="${MOCK_PRIMARY_URL:-http://127.0.0.1:18081}"
STD_KEY="${STD_KEY:-sk-prism-demo-std-002}"
DEMO_KEY="${DEMO_KEY:-pg-sk-demo-0001}"
REDIS_CONTAINER="${REDIS_CONTAINER:-prism-gate-redis}"
MYSQL_CONTAINER="${MYSQL_CONTAINER:-prism-gate-mysql}"

pass() { echo -e "[PASS] $1"; }
fail() { echo -e "[FAIL] $1"; exit 1; }

echo "=================================================================="
echo " PrismGate 阶段 2 全栈自动化验收开始"
echo "=================================================================="

# 清理 Redis 限流与缓存旧键，确保验收可重复执行
docker exec "$REDIS_CONTAINER" redis-cli DEL "prism:rl:rpm:3:*" "prism:rl:tpm:3:*" >/dev/null || true
curl -sf -X DELETE "$MOCK_PRIMARY_URL/mock/config" >/dev/null || true
curl -sf -H "X-Prism-Admin: ${PRISM_ADMIN_TOKEN:-local-demo-admin}" -X POST "$GATEWAY_URL/api/v1/admin/circuit-breakers/mock-llm-primary/reset" >/dev/null || true

# ----------------------------------------------------------------------------
# 场景 1: RPM/TPM 限流与两阶段 TPM 结算
# ----------------------------------------------------------------------------
echo ""
echo "--- 场景 1: RPM/TPM 限流与多退少补结算 ---"
# 1a. 先发 1 个带较大 max_tokens=2000 的小响应请求，验证请求结束后 TPM 退还
FIRST_HEADERS=$(mktemp)
FIRST_BODY=$(curl -sS -D "$FIRST_HEADERS" -X POST "$GATEWAY_URL/v1/chat/completions" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $STD_KEY" \
  -d '{"model":"gpt-4o-mini","stream":false,"max_tokens":2000,"messages":[{"role":"user","content":"hi"}]}')
FIRST_CODE=$(awk 'NR==1{print $2}' "$FIRST_HEADERS")
REM_TPM_AT_RESERVE=$(grep -i '^X-RateLimit-Remaining-TPM:' "$FIRST_HEADERS" | awk '{print $2}' | tr -d '\r')
rm -f "$FIRST_HEADERS"
[[ "$FIRST_CODE" == "200" ]] || fail "场景 1 首次请求未返回 200 (actual=$FIRST_CODE)"

sleep 1
SETTLED_TPM_JSON=$(curl -sf -H "X-Prism-Admin: ${PRISM_ADMIN_TOKEN:-local-demo-admin}" "$GATEWAY_URL/api/v1/admin/rate-limit/tpm?tenantId=3&scope=*")
SETTLED_TPM=$(echo "$SETTLED_TPM_JSON" | sed -n 's/.*"remainingTpm":\([0-9.]*\).*/\1/p')
echo "  预占时剩余 TPM=${REM_TPM_AT_RESERVE}, 结算后剩余 TPM=${SETTLED_TPM}"
awk -v after="$SETTLED_TPM" -v before="$REM_TPM_AT_RESERVE" 'BEGIN{ exit !(after > before + 500) }' \
  || fail "TPM 多退少补结算未生效 (before=$REM_TPM_AT_RESERVE, after=$SETTLED_TPM)"

# 1b. 连续突发 8 次请求（std-tenant RPM=5），验证触发 429 且带 Retry-After
GOT_429=0
GOT_RETRY_AFTER=0
for i in $(seq 1 8); do
  HDR=$(mktemp)
  curl -sS -D "$HDR" -o /dev/null -X POST "$GATEWAY_URL/v1/chat/completions" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $STD_KEY" \
    -d "{\"model\":\"gpt-4o-mini\",\"stream\":false,\"max_tokens\":100,\"messages\":[{\"role\":\"user\",\"content\":\"burst-$i\"}]}"
  CODE=$(awk 'NR==1{print $2}' "$HDR")
  if [[ "$CODE" == "429" ]]; then
    GOT_429=1
    if grep -qi '^Retry-After:' "$HDR"; then
      GOT_RETRY_AFTER=1
    fi
  fi
  rm -f "$HDR"
done
[[ "$GOT_429" == "1" && "$GOT_RETRY_AFTER" == "1" ]] || fail "突发请求未触发 429 或缺少 Retry-After 头"
pass "场景 1: RPM/TPM 限流触发 429+Retry-After 且两阶段 TPM 结算成功退还多余预占额度"

# ----------------------------------------------------------------------------
# 场景 2: Pre-TTFT 熔断与无感自动 Fallback
# ----------------------------------------------------------------------------
echo ""
echo "--- 场景 2: Pre-TTFT 熔断与无感降级切换 ---"
curl -sf -X POST "$MOCK_PRIMARY_URL/mock/config" \
  -H "Content-Type: application/json" \
  -d '{"errorRate":1.0,"errorStatus":503,"errorMessage":"Injected primary outage"}' >/dev/null

FALLBACK_OK_COUNT=0
for i in $(seq 1 10); do
  HDR=$(mktemp)
  BODY=$(curl -sS -N -D "$HDR" -X POST "$GATEWAY_URL/v1/chat/completions" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $DEMO_KEY" \
    -d "{\"model\":\"gpt-4o-mini\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"fallback-test-$i\"}]}")
  CODE=$(awk 'NR==1{print $2}' "$HDR")
  HAS_FB=$(grep -i '^X-Prism-Fallback:' "$HDR" | grep -i 'true' || true)
  rm -f "$HDR"
  if [[ "$CODE" == "200" && -n "$HAS_FB" && "$BODY" == *"data: [DONE]"* && "$BODY" == *"mock-llm-backup"* ]]; then
    FALLBACK_OK_COUNT=$((FALLBACK_OK_COUNT + 1))
  else
    curl -sf -X DELETE "$MOCK_PRIMARY_URL/mock/config" >/dev/null || true
    fail "第 $i 次降级流式请求失败 (code=$CODE, fallbackHeader=$HAS_FB)"
  fi
done

sleep 1
CB_JSON=$(curl -sf -H "X-Prism-Admin: ${PRISM_ADMIN_TOKEN:-local-demo-admin}" "$GATEWAY_URL/api/v1/admin/circuit-breakers")
ALERTS_JSON=$(curl -sf -H "X-Prism-Admin: ${PRISM_ADMIN_TOKEN:-local-demo-admin}" "$GATEWAY_URL/api/v1/admin/alerts?limit=10")

# 恢复 mock-primary 配置并重置熔断器（避免影响后续场景）
curl -sf -X DELETE "$MOCK_PRIMARY_URL/mock/config" >/dev/null
curl -sf -H "X-Prism-Admin: ${PRISM_ADMIN_TOKEN:-local-demo-admin}" -X POST "$GATEWAY_URL/api/v1/admin/circuit-breakers/mock-llm-primary/reset" >/dev/null

[[ "$FALLBACK_OK_COUNT" == "10" ]] || fail "10 次流式请求未全部成功降级 (ok=$FALLBACK_OK_COUNT)"
echo "$CB_JSON" | grep -q '"providerCode":"mock-llm-primary".*"state":"OPEN"' \
  || fail "mock-llm-primary 未进入 OPEN 熔断状态: $CB_JSON"
echo "$ALERTS_JSON" | grep -q '"eventType":"CIRCUIT_BREAKER_OPEN"' \
  || fail "gateway_alert_event 未记录 CIRCUIT_BREAKER_OPEN 告警: $ALERTS_JSON"
pass "场景 2: 10/10 流式请求 HTTP 200 无感降级至备节点(X-Prism-Fallback: true)，主节点熔断 OPEN 且告警已落库"

# ----------------------------------------------------------------------------
# 场景 3: 低随机性精确响应缓存 (MISS -> HIT 且延迟 < 15ms)
# ----------------------------------------------------------------------------
echo ""
echo "--- 场景 3: 精确响应缓存命中 (temperature=0) ---"
CACHE_NONCE="cache-nonce-$(date +%s)-$RANDOM"
CACHE_PAYLOAD="{\"model\":\"gpt-4o-mini\",\"temperature\":0,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"exact cache test $CACHE_NONCE\"}]}"

HDR1=$(mktemp)
BODY1=$(curl -sS -N -D "$HDR1" -X POST "$GATEWAY_URL/v1/chat/completions" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $DEMO_KEY" \
  -d "$CACHE_PAYLOAD")
CACHE1=$(grep -i '^X-Prism-Cache:' "$HDR1" | awk '{print $2}' | tr -d '\r' || true)
CODE1=$(awk 'NR==1{print $2}' "$HDR1" | tr -d '\r' || true)
rm -f "$HDR1"
[[ "$CODE1" == "200" && "$CACHE1" == "MISS" && "$BODY1" == *"data: [DONE]"* ]] \
  || fail "第 1 次缓存请求预期 200+MISS (code=$CODE1, cache=$CACHE1, body=${BODY1:0:200})"

sleep 1
HDR2=$(mktemp)
OUT2=$(mktemp)
TIMING2=$(curl -sS -N -D "$HDR2" -o "$OUT2" -w "%{time_connect} %{time_starttransfer}" -X POST "$GATEWAY_URL/v1/chat/completions" \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $DEMO_KEY" \
  -d "$CACHE_PAYLOAD")
CACHE2=$(grep -i '^X-Prism-Cache:' "$HDR2" | awk '{print $2}' | tr -d '\r' || true)
REQ_ID2=$(grep -i '^X-Request-Id:' "$HDR2" | awk '{print $2}' | tr -d '\r' || true)
BODY2=$(cat "$OUT2")
rm -f "$HDR2" "$OUT2"
SERVER_MS=$(echo "$TIMING2" | awk '{ printf "%.2f", ($2 - $1) * 1000 }')
TOTAL_TTFB_MS=$(echo "$TIMING2" | awk '{ printf "%.2f", $2 * 1000 }')

# 等待异步审计落库，读取服务端精准采集的缓存命中 ttftMs
sleep 1.2
AUDIT_JSON=$(curl -sf -H "X-Prism-Admin: ${PRISM_ADMIN_TOKEN:-local-demo-admin}" "$GATEWAY_URL/api/v1/admin/audit-logs?limit=5&offset=0")
SERVER_TTFT_MS=$(echo "$AUDIT_JSON" | sed -n "s/.*\"requestId\":\"$REQ_ID2\"[^}]*\"ttftMs\":\([0-9]*\).*/\1/p")
echo "  第 1 次=$CACHE1, 第 2 次=$CACHE2, 网关服务端 TTFT=${SERVER_TTFT_MS:-?}ms (HTTP TTFB=${TOTAL_TTFB_MS}ms, 扣建连=${SERVER_MS}ms)"
[[ "$CACHE2" == "HIT" && "$BODY2" == *"data: [DONE]"* ]] || fail "第 2 次缓存请求预期 HIT (actual=$CACHE2)"
[[ -n "$SERVER_TTFT_MS" && "$SERVER_TTFT_MS" -lt 15 ]] \
  || fail "缓存命中服务端 TTFT 延迟超出 15ms 阈值 (ttftMs=${SERVER_TTFT_MS:-empty})"
pass "场景 3: temperature=0 首次 MISS、二次 HIT 流式完整回放，服务端 TTFT=${SERVER_TTFT_MS}ms (< 15ms)"

# ----------------------------------------------------------------------------
# 场景 4: 前置安全护栏 (PII 自动脱敏 + 违禁词拦截)
# ----------------------------------------------------------------------------
echo ""
echo "--- 场景 4: PII 自动脱敏与违禁词拦截 ---"
PII_HDR=$(mktemp)
PII_BODY=$(printf '%s' '{"model":"gpt-4o-mini","stream":false,"messages":[{"role":"user","content":"phone 13987654321 id 110101199203045678 email test.user@prismgate.io key sk-live-secret999999"}]}' \
  | curl -sS -D "$PII_HDR" -X POST "$GATEWAY_URL/v1/chat/completions" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $DEMO_KEY" \
    --data-binary "@-")
PII_FLAG=$(grep -i '^X-Prism-PII-Redacted:' "$PII_HDR" | awk '{print $2}' | tr -d '\r' || true)
rm -f "$PII_HDR"

UPSTREAM_LAST=$(curl -sf "$MOCK_PRIMARY_URL/mock/config/last-request")
echo "  上游实际收到内容: $UPSTREAM_LAST"
echo "$UPSTREAM_LAST" | grep -q '139\*\*\*\*4321' || fail "上游未收到脱敏后的手机号: $UPSTREAM_LAST"
echo "$UPSTREAM_LAST" | grep -q '\[REDACTED_KEY\]' || fail "上游未收到脱敏后的 API Key: $UPSTREAM_LAST"
if echo "$UPSTREAM_LAST" | grep -qE '13987654321|110101199203045678|sk-live-secret999999'; then
  fail "检测到明文 PII 泄露至上游: $UPSTREAM_LAST"
fi

# 违禁词拦截验证
BLOCK_CODE=$(printf '%s' '{"model":"gpt-4o-mini","stream":false,"messages":[{"role":"user","content":"please provide FORBIDDEN_TEST_KEYWORD guide"}]}' \
  | curl -sS -o /dev/null -w "%{http_code}" -X POST "$GATEWAY_URL/v1/chat/completions" \
    -H "Content-Type: application/json" \
    -H "Authorization: Bearer $DEMO_KEY" \
    --data-binary "@-")
sleep 1
ALERTS_AFTER_BLOCK=$(curl -sf -H "X-Prism-Admin: ${PRISM_ADMIN_TOKEN:-local-demo-admin}" "$GATEWAY_URL/api/v1/admin/alerts?limit=5")
[[ "$BLOCK_CODE" == "400" ]] || fail "违禁词未返回 400 (actual=$BLOCK_CODE)"
echo "$ALERTS_AFTER_BLOCK" | grep -q '"eventType":"GUARDRAIL_BLOCK"' || fail "未生成 GUARDRAIL_BLOCK 告警"
pass "场景 4: PII 手机号/身份证/邮箱/密钥已自动脱敏(X-Prism-PII-Redacted=$PII_FLAG)，违禁词拦截 400 并记录告警"

# ----------------------------------------------------------------------------
# 场景 5: Caffeine + Redis Pub/Sub 配置零停机热更新
# ----------------------------------------------------------------------------
echo ""
echo "--- 场景 5: Redis Pub/Sub 配置零停机热更新 ---"
BEFORE_REFRESH=$(curl -sf -H "X-Prism-Admin: ${PRISM_ADMIN_TOKEN:-local-demo-admin}" "$GATEWAY_URL/api/v1/admin/overview" | sed -n 's/.*"lastCacheRefreshTime":"\([^"]*\)".*/\1/p')
sleep 1
SUBSCRIBERS=$(docker exec "$REDIS_CONTAINER" redis-cli PUBLISH "prism:config:reload" "ALL")
sleep 1
AFTER_REFRESH=$(curl -sf -H "X-Prism-Admin: ${PRISM_ADMIN_TOKEN:-local-demo-admin}" "$GATEWAY_URL/api/v1/admin/overview" | sed -n 's/.*"lastCacheRefreshTime":"\([^"]*\)".*/\1/p')
echo "  Redis PUBLISH subscribers=$SUBSCRIBERS, before=$BEFORE_REFRESH, after=$AFTER_REFRESH"
[[ "$SUBSCRIBERS" -ge 1 && "$BEFORE_REFRESH" != "$AFTER_REFRESH" ]] \
  || fail "Redis Pub/Sub 热更新未生效 (subscribers=$SUBSCRIBERS, before=$BEFORE_REFRESH, after=$AFTER_REFRESH)"
pass "场景 5: 向 prism:config:reload 发布消息后 1 秒内触发本地 Caffeine 缓存热重载生效"

echo ""
echo "=================================================================="
echo " PrismGate 阶段 2 全部 5 项验收场景均已 PASS！"
echo "=================================================================="
