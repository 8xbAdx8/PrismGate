-- ============================================================================
-- PrismGate 阶段 2: RPM 滑动窗口 + TPM 令牌桶预占原子脚本
--
-- KEYS[1]: RPM 滑动窗口 ZSET Key (例如 prism:rl:rpm:{tenantId}:{policyScope})
-- KEYS[2]: TPM 令牌桶 HASH Key  (例如 prism:rl:tpm:{tenantId}:{policyScope})
--
-- ARGV[1]: now_ms           当前毫秒时间戳
-- ARGV[2]: rpm_limit        每分钟最大请求数
-- ARGV[3]: tpm_limit        每分钟最大 Token 数（同时作为桶容量上限）
-- ARGV[4]: estimated_tokens 本次请求预估最大消耗 Token 数
-- ARGV[5]: request_id       本次请求唯一标识（ZSET member）
-- ARGV[6]: window_ms        滑动窗口长度（默认 60000 ms）
-- ARGV[7]: ttl_ms           Key 过期时间（默认 120000 ms）
--
-- 返回数组:
--   [1] allowed        (1=放行, 0=拒绝)
--   [2] reason         ("OK" | "RPM_EXCEEDED" | "TPM_EXCEEDED")
--   [3] retry_after    建议客户端等待秒数 (整数 >= 0)
--   [4] remaining_rpm  当前窗口剩余 RPM 配额
--   [5] remaining_tpm  当前窗口剩余 TPM 配额
-- ============================================================================

local rpm_key = KEYS[1]
local tpm_key = KEYS[2]

local now_ms = tonumber(ARGV[1])
local rpm_limit = tonumber(ARGV[2])
local tpm_limit = tonumber(ARGV[3])
local estimated_tokens = tonumber(ARGV[4])
local request_id = ARGV[5]
local window_ms = tonumber(ARGV[6])
local ttl_ms = tonumber(ARGV[7])

-- 1. 清理 60 秒窗口之前的 RPM 历史记录并统计当前窗口请求数
local window_start = now_ms - window_ms
redis.call('ZREMRANGEBYSCORE', rpm_key, '-inf', window_start)
local current_rpm = tonumber(redis.call('ZCARD', rpm_key))

-- 2. 读取并平滑补充 TPM 令牌桶（按每毫秒 tpm_limit / window_ms 速率补充至 tpm_limit）
local stored_tokens = redis.call('HGET', tpm_key, 'tokens')
local stored_last_ms = redis.call('HGET', tpm_key, 'last_refill_ms')

local available_tpm = tpm_limit
if stored_tokens ~= false and stored_last_ms ~= false then
    local last_tokens = tonumber(stored_tokens)
    local last_ms = tonumber(stored_last_ms)
    local elapsed = math.max(0, now_ms - last_ms)
    local refilled = elapsed * (tpm_limit / window_ms)
    available_tpm = math.min(tpm_limit, last_tokens + refilled)
end

-- 3. 校验 RPM 滑动窗口上限
if current_rpm >= rpm_limit then
    local oldest = redis.call('ZRANGE', rpm_key, 0, 0, 'WITHSCORES')
    local retry_after = 1
    if oldest ~= nil and #oldest >= 2 then
        local oldest_score = tonumber(oldest[2])
        local wait_ms = (oldest_score + window_ms) - now_ms
        retry_after = math.max(1, math.ceil(wait_ms / 1000.0))
    end
    return {0, 'RPM_EXCEEDED', retry_after, 0, math.floor(available_tpm)}
end

-- 4. 校验 TPM 余量是否足以预占本次 estimated_tokens
if available_tpm < estimated_tokens then
    local deficit = estimated_tokens - available_tpm
    local tokens_per_sec = tpm_limit / (window_ms / 1000.0)
    local retry_after = math.max(1, math.ceil(deficit / math.max(1, tokens_per_sec)))
    redis.call('HSET', tpm_key, 'tokens', string.format('%.4f', available_tpm), 'last_refill_ms', tostring(now_ms))
    redis.call('PEXPIRE', tpm_key, ttl_ms)
    local rem_rpm = math.max(0, rpm_limit - current_rpm)
    return {0, 'TPM_EXCEEDED', retry_after, rem_rpm, math.floor(available_tpm)}
end

-- 5. 双维度均通过：原子写入 RPM 窗口记录并预扣 estimated_tokens
redis.call('ZADD', rpm_key, now_ms, request_id)
redis.call('PEXPIRE', rpm_key, ttl_ms)

local remaining_tpm = math.max(0, available_tpm - estimated_tokens)
redis.call('HSET', tpm_key, 'tokens', string.format('%.4f', remaining_tpm), 'last_refill_ms', tostring(now_ms))
redis.call('PEXPIRE', tpm_key, ttl_ms)

local remaining_rpm = math.max(0, rpm_limit - current_rpm - 1)
return {1, 'OK', 0, remaining_rpm, math.floor(remaining_tpm)}
