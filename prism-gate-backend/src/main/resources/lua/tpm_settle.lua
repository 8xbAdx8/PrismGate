-- ============================================================================
-- PrismGate 阶段 2: TPM 两阶段结算原子脚本（多退少补）
--
-- KEYS[1]: TPM 令牌桶 HASH Key (例如 prism:rl:tpm:{tenantId}:{policyScope})
--
-- ARGV[1]: now_ms           当前毫秒时间戳
-- ARGV[2]: tpm_limit        每分钟最大 Token 数（桶容量上限）
-- ARGV[3]: estimated_tokens 第一阶段预扣的 Token 数
-- ARGV[4]: actual_tokens    实际消耗 Token 数（未发往上游失败或缓存命中时传 0 全额退还）
-- ARGV[5]: window_ms        滑动窗口长度（默认 60000 ms）
-- ARGV[6]: ttl_ms           Key 过期时间（默认 120000 ms）
--
-- 返回数组:
--   [1] delta         退还/补扣差额 (estimated_tokens - actual_tokens)
--   [2] remaining_tpm 结算后当前桶内剩余 TPM
-- ============================================================================

local tpm_key = KEYS[1]

local now_ms = tonumber(ARGV[1])
local tpm_limit = tonumber(ARGV[2])
local estimated_tokens = tonumber(ARGV[3])
local actual_tokens = tonumber(ARGV[4])
local window_ms = tonumber(ARGV[5])
local ttl_ms = tonumber(ARGV[6])

-- Replays after a lost connection must not apply the same delta twice.
if KEYS[2] and redis.call('EXISTS', KEYS[2]) == 1 then
    return {0, math.floor(tonumber(redis.call('HGET', tpm_key, 'tokens')) or 0)}
end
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

local delta = estimated_tokens - actual_tokens
local settled_tpm = math.min(tpm_limit, available_tpm + delta)

redis.call('HSET', tpm_key, 'tokens', string.format('%.4f', settled_tpm), 'last_refill_ms', tostring(now_ms))
redis.call('PEXPIRE', tpm_key, ttl_ms)
if KEYS[2] then redis.call('SET', KEYS[2], '1', 'PX', ttl_ms) end

return {delta, math.floor(settled_tpm)}
