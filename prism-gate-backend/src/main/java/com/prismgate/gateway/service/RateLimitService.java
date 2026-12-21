package com.prismgate.gateway.service;

import com.prismgate.gateway.config.GatewayProperties;
import com.prismgate.gateway.domain.entity.RateLimitPolicy;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;

/**
 * 基于 Redis + Lua 原子脚本的 RPM 滑动窗口 + TPM 两阶段预占与结算服务。
 * 全链路基于 ReactiveStringRedisTemplate 非阻塞执行。
 */
@Service
public class RateLimitService {

    private static final Logger log = LoggerFactory.getLogger(RateLimitService.class);

    private static final long WINDOW_MS = 60_000L;
    private static final long KEY_TTL_MS = 120_000L;
    private static final int DEFAULT_MAX_TOKENS_ESTIMATE = 512;
    private static final int MAX_TOKENS_CAP = 65536 * 128;

    private final ReactiveStringRedisTemplate redisTemplate;
    private final GatewayProperties.RateLimitProperties rateLimitProperties;
    private final DefaultRedisScript<List> reserveScript;
    private final DefaultRedisScript<List> settleScript;

    private final Counter rpmRejectedCounter;
    private final Counter tpmRejectedCounter;
    private final Counter settledCounter;

    public RateLimitService(
            ReactiveStringRedisTemplate redisTemplate,
            GatewayProperties properties,
            MeterRegistry meterRegistry
    ) {
        this.redisTemplate = redisTemplate;
        this.rateLimitProperties = properties.rateLimit();

        this.reserveScript = new DefaultRedisScript<>();
        this.reserveScript.setLocation(new ClassPathResource("lua/rate_limit_reserve.lua"));
        this.reserveScript.setResultType(List.class);

        this.settleScript = new DefaultRedisScript<>();
        this.settleScript.setLocation(new ClassPathResource("lua/tpm_settle.lua"));
        this.settleScript.setResultType(List.class);

        this.rpmRejectedCounter = Counter.builder("prismgate.ratelimit.rejected.total")
                .tag("reason", "RPM_EXCEEDED")
                .register(meterRegistry);
        this.tpmRejectedCounter = Counter.builder("prismgate.ratelimit.rejected.total")
                .tag("reason", "TPM_EXCEEDED")
                .register(meterRegistry);
        this.settledCounter = Counter.builder("prismgate.ratelimit.tpm.settled.total")
                .register(meterRegistry);
    }

    /**
     * 计算本次请求最大预估 Token 消耗：input_token_estimate + min(max_tokens, 2048)。
     */
    public int estimateReservedTokens(int inputTokenEstimate, Integer requestMaxTokens) {
        int safeInput = Math.max(1, inputTokenEstimate);
        int outputBudget = requestMaxTokens != null && requestMaxTokens > 0
                ? Math.min(requestMaxTokens, MAX_TOKENS_CAP)
                : Math.min(DEFAULT_MAX_TOKENS_ESTIMATE, MAX_TOKENS_CAP);
        return safeInput + outputBudget;
    }

    /**
     * 第一阶段：原子校验 RPM 滑动窗口与 TPM 余量并预占 estimated_tokens。
     */
    public Mono<ReserveResult> tryReserve(
            Long tenantId,
            String requestId,
            RateLimitPolicy policy,
            int estimatedTokens
    ) {
        if (!rateLimitProperties.enabled() || policy == null) {
            return Mono.just(ReserveResult.bypassed(estimatedTokens));
        }

        String scope = policy.logicalModel() != null ? policy.logicalModel() : "*";
        String rpmKey = rpmKey(tenantId, scope);
        String tpmKey = tpmKey(tenantId, scope);
        long nowMs = System.currentTimeMillis();

        List<String> keys = List.of(rpmKey, tpmKey);
        List<String> args = List.of(
                String.valueOf(nowMs),
                String.valueOf(Math.max(1, policy.rpmLimit())),
                String.valueOf(Math.max(1, policy.tpmLimit())),
                String.valueOf(Math.max(1, estimatedTokens)),
                requestId,
                String.valueOf(WINDOW_MS),
                String.valueOf(KEY_TTL_MS)
        );

        return redisTemplate.execute(reserveScript, keys, args)
                .next()
                .timeout(Duration.ofMillis(rateLimitProperties.redisTimeoutMs()))
                .map(raw -> parseReserveResult(raw, tpmKey, policy.tpmLimit(), estimatedTokens))
                .doOnNext(result -> {
                    if (!result.allowed()) {
                        if ("RPM_EXCEEDED".equals(result.reason())) {
                            rpmRejectedCounter.increment();
                        } else if ("TPM_EXCEEDED".equals(result.reason())) {
                            tpmRejectedCounter.increment();
                        }
                    }
                })
                .onErrorResume(ex -> {
                    if (rateLimitProperties.failOpen()) {
                        log.warn("Redis 限流脚本执行异常，触发 fail-open 放行 [tenantId={}, err={}]", tenantId, ex.getMessage());
                        return Mono.just(ReserveResult.bypassed(estimatedTokens));
                    }
                    return Mono.error(ex);
                });
    }

    /**
     * 第二阶段：请求结束/失败/取消后执行 TPM 多退少补原子结算。
     */
    public Mono<SettleResult> settleTpm(ReserveResult reservation, int actualTokens) {
        if (reservation == null || !reservation.reserved() || reservation.tpmKey() == null) {
            return Mono.just(new SettleResult(0, -1));
        }
        long nowMs = System.currentTimeMillis();
        String marker = reservation.tpmKey() + ":settled:" + java.util.UUID.randomUUID();
        List<String> keys = List.of(reservation.tpmKey(), marker);
        List<String> args = List.of(
                String.valueOf(nowMs),
                String.valueOf(reservation.tpmLimit()),
                String.valueOf(reservation.estimatedTokens()),
                String.valueOf(Math.max(0, actualTokens)),
                String.valueOf(WINDOW_MS),
                String.valueOf(KEY_TTL_MS)
        );

        return redisTemplate.execute(settleScript, keys, args)
                .next()
                .timeout(Duration.ofMillis(rateLimitProperties.redisTimeoutMs()))
                .retryWhen(reactor.util.retry.Retry.backoff(2, Duration.ofMillis(100)))
                .map(raw -> {
                    settledCounter.increment();
                    long delta = toLong(raw, 0, 0L);
                    long remaining = toLong(raw, 1, 0L);
                    return new SettleResult(delta, remaining);
                })
                .onErrorResume(ex -> {
                    log.warn("Redis TPM 结算脚本执行异常 [tpmKey={}, err={}]", reservation.tpmKey(), ex.getMessage());
                    return Mono.just(new SettleResult(0, -1));
                });
    }

    /**
     * 查询某租户当前 TPM 桶剩余令牌（供可观测与测试验收）。
     */
    public Mono<Double> getCurrentTpmTokens(Long tenantId, String policyScope) {
        String key = tpmKey(tenantId, policyScope != null ? policyScope : "*");
        return redisTemplate.opsForHash().get(key, "tokens")
                .map(val -> Double.parseDouble(val.toString()))
                .defaultIfEmpty(-1.0);
    }

    public static String rpmKey(Long tenantId, String scope) {
        return "prism:rl:rpm:" + tenantId + ":" + scope;
    }

    public static String tpmKey(Long tenantId, String scope) {
        return "prism:rl:tpm:" + tenantId + ":" + scope;
    }

    private ReserveResult parseReserveResult(List<?> raw, String tpmKey, int tpmLimit, int estimatedTokens) {
        if (raw == null || raw.size() < 5) {
            return ReserveResult.bypassed(estimatedTokens);
        }
        boolean allowed = toLong(raw, 0, 1L) == 1L;
        String reason = raw.get(1) != null ? raw.get(1).toString() : "OK";
        long retryAfter = toLong(raw, 2, 0L);
        long remainingRpm = toLong(raw, 3, 0L);
        long remainingTpm = toLong(raw, 4, 0L);
        return new ReserveResult(allowed, allowed, reason, retryAfter, remainingRpm, remainingTpm, tpmKey, tpmLimit, estimatedTokens);
    }

    private long toLong(List<?> list, int idx, long defaultVal) {
        if (list == null || idx >= list.size() || list.get(idx) == null) {
            return defaultVal;
        }
        Object v = list.get(idx);
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return (long) Double.parseDouble(v.toString());
        } catch (NumberFormatException e) {
            return defaultVal;
        }
    }

    public record ReserveResult(
            boolean allowed,
            boolean reserved,
            String reason,
            long retryAfterSec,
            long remainingRpm,
            long remainingTpm,
            String tpmKey,
            int tpmLimit,
            int estimatedTokens
    ) {
        public static ReserveResult bypassed(int estimatedTokens) {
            return new ReserveResult(true, false, "BYPASSED", 0, -1, -1, null, 0, estimatedTokens);
        }
    }

    public record SettleResult(long delta, long remainingTpm) {
    }
}
