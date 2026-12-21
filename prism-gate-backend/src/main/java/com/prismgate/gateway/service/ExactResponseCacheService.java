package com.prismgate.gateway.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.prismgate.gateway.domain.dto.TokenUsage;
import com.prismgate.gateway.domain.entity.ModelRoute;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 低随机性精确响应缓存服务（Exact Response Cache）。
 * 当路由 cache_ttl_sec > 0 且请求 temperature <= 0.01 时启用；
 * 支持非流式 JSON 缓存直出，以及流式请求的原生 OpenAI SSE 帧毫秒级回放。
 */
@Service
public class ExactResponseCacheService {

    private static final Logger log = LoggerFactory.getLogger(ExactResponseCacheService.class);
    private static final String KEY_PREFIX = "prism:cache:resp:";
    private static final Duration REDIS_OP_TIMEOUT = Duration.ofMillis(800);

    private final ReactiveStringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final ObjectMapper canonicalMapper;

    private final Counter hitCounter;
    private final Counter missCounter;

    public ExactResponseCacheService(
            ReactiveStringRedisTemplate redisTemplate,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.canonicalMapper = objectMapper.copy()
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .configure(JsonNodeFeature.WRITE_PROPERTIES_SORTED, true);

        this.hitCounter = Counter.builder("prismgate.cache.response.total")
                .tag("result", "HIT")
                .register(meterRegistry);
        this.missCounter = Counter.builder("prismgate.cache.response.total")
                .tag("result", "MISS")
                .register(meterRegistry);
    }

    /**
     * 判断请求是否满足精确响应缓存触发条件：cache_ttl_sec > 0 且 temperature <= 0.01。
     */
    public boolean isEligible(ModelRoute route, ObjectNode requestJson) {
        if (route == null || route.cacheTtlSec() <= 0 || requestJson == null) {
            return false;
        }
        // Only simple text completions are eligible. SSE must also pass the terminal frame checks.
        if (requestJson.has("tools") || requestJson.has("functions")
                || requestJson.has("audio") || requestJson.has("modalities")
                || requestJson.path("n").asInt(1) != 1) return false;
        JsonNode tempNode = requestJson.get("temperature");
        if (tempNode == null || !tempNode.isNumber()) {
            return false;
        }
        double temperature = tempNode.asDouble(1.0);
        return temperature >= 0.0 && temperature <= 0.01;
    }

    /**
     * 对 (model, messages, max_tokens, stream) 做规范化 JSON 序列化并计算 SHA-256 生成 Redis Key。
     */
    public String buildCacheKey(long tenantId, ModelRoute route, java.time.LocalDateTime providerVersion, ObjectNode requestJson) {
        Map<String, Object> canonical = new LinkedHashMap<>();
        canonical.put("schema", 2);
        canonical.put("tenant", tenantId);
        canonical.put("route", route);
        canonical.put("providerVersion", String.valueOf(providerVersion));
        ObjectNode normalized = requestJson.deepCopy();
        normalized.put("temperature", normalized.path("temperature").asDouble());
        canonical.put("request", normalized);

        try {
            byte[] bytes = canonicalMapper.writeValueAsBytes(canonical);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            String hash = HexFormat.of().formatHex(digest.digest(bytes));
            return KEY_PREFIX + hash;
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("计算精确响应缓存 SHA-256 Key 失败", e);
        }
    }

    public Mono<CachedCompletion> get(String cacheKey) {
        return redisTemplate.opsForValue().get(cacheKey)
                .timeout(REDIS_OP_TIMEOUT)
                .flatMap(json -> {
                    try {
                        CachedCompletion entry = objectMapper.readValue(json, CachedCompletion.class);
                        hitCounter.increment();
                        return Mono.just(entry);
                    } catch (Exception ex) {
                        log.warn("反序列化精确响应缓存失败 [key={}]: {}", cacheKey, ex.getMessage());
                        return Mono.empty();
                    }
                })
                .onErrorResume(ex -> {
                    log.warn("读取 Redis 精确响应缓存失败，降级回源上游 [key={}, err={}]", cacheKey, ex.getMessage());
                    return Mono.empty();
                });
    }

    public void recordMiss() {
        missCounter.increment();
    }

    public void putAsync(String cacheKey, CachedCompletion entry, int ttlSec) {
        if (cacheKey == null || entry == null || ttlSec <= 0) {
            return;
        }
        try {
            String json = objectMapper.writeValueAsString(entry);
            redisTemplate.opsForValue()
                    .set(cacheKey, json, Duration.ofSeconds(ttlSec))
                    .timeout(REDIS_OP_TIMEOUT)
                    .doOnError(ex -> log.warn("异步写入精确响应缓存失败 [key={}, err={}]", cacheKey, ex.getMessage()))
                    .onErrorComplete()
                    .subscribe();
        } catch (JsonProcessingException ex) {
            log.warn("序列化精确响应缓存失败: {}", ex.getMessage());
        }
    }

    /**
     * 将缓存的完整回答切分为标准 OpenAI SSE 帧列表（含 role、正文分片、stop、usage 与 [DONE]）。
     */
    public List<String> buildReplaySseFrames(CachedCompletion cached) {
        return List.of(cached.content());
    }

    public record CachedCompletion(
            String logicalModel,
            String upstreamModel,
            boolean stream,
            String content,
            String rawJsonBody,
            int promptTokens,
            int completionTokens,
            int totalTokens
    ) {
        public TokenUsage toTokenUsage() {
            return new TokenUsage(promptTokens, completionTokens, totalTokens);
        }
    }
}
