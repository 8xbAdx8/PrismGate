package com.prismgate.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.prismgate.gateway.config.GatewayProperties;
import com.prismgate.gateway.service.AlertEventAsyncService;
import com.prismgate.gateway.service.ChannelCircuitBreaker;
import com.prismgate.gateway.service.ExactResponseCacheService;
import com.prismgate.gateway.service.GuardrailService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 阶段 2 核心流量治理单元测试：熔断器状态机、PII 脱敏与违禁词拦截、精确缓存 Key 与 SSE 回放。
 */
class Stage2GovernanceUnitTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void circuitBreakerShouldTransitionClosedToOpenToHalfOpenAndRecover() throws InterruptedException {
        AlertEventAsyncService alertService = mock(AlertEventAsyncService.class);
        GatewayProperties props = new GatewayProperties(
                null, null, null, null,
                new GatewayProperties.CircuitBreakerProperties(30, 5, 0.5, 3, 120),
                null, null
        );
        ChannelCircuitBreaker breaker = new ChannelCircuitBreaker(props, alertService, new SimpleMeterRegistry());

        assertThat(breaker.tryAcquirePermission("mock-llm-primary")).isTrue();
        breaker.recordFailure("mock-llm-primary", "r1", "503");
        breaker.recordFailure("mock-llm-primary", "r2", "503");
        assertThat(breaker.getState("mock-llm-primary")).isEqualTo(ChannelCircuitBreaker.State.CLOSED);

        // 连续 3 次失败触发熔断 OPEN
        breaker.recordFailure("mock-llm-primary", "r3", "503");
        assertThat(breaker.getState("mock-llm-primary")).isEqualTo(ChannelCircuitBreaker.State.OPEN);
        assertThat(breaker.tryAcquirePermission("mock-llm-primary")).isFalse();
        verify(alertService, times(1)).emitAsync(
                eq("CIRCUIT_BREAKER_OPEN"), eq("CRITICAL"), eq("mock-llm-primary"), any(), eq("r3"), any(), any());

        // 等待超过 120ms 冷却期，放行 1 个半开探测请求
        Thread.sleep(150);
        assertThat(breaker.tryAcquirePermission("mock-llm-primary")).isTrue();
        assertThat(breaker.getState("mock-llm-primary")).isEqualTo(ChannelCircuitBreaker.State.HALF_OPEN);
        breaker.releaseProbe("mock-llm-primary");
        assertThat(breaker.tryAcquirePermission("mock-llm-primary")).isTrue();
        // 探测期间拒绝第 2 个并发请求
        assertThat(breaker.tryAcquirePermission("mock-llm-primary")).isFalse();

        // 探测成功切回 CLOSED
        breaker.recordSuccess("mock-llm-primary");
        assertThat(breaker.getState("mock-llm-primary")).isEqualTo(ChannelCircuitBreaker.State.CLOSED);
    }

    @Test
    void guardrailShouldRedactPiiAndBlockForbiddenKeywords() throws Exception {
        GatewayProperties props = new GatewayProperties(null, null, null, null, null, null, null);
        GuardrailService guardrail = new GuardrailService(props, new SimpleMeterRegistry());

        String piiJson = """
                {
                  "model": "gpt-4o-mini",
                  "messages": [{
                    "role": "user",
                    "content": "联系手机 13812345678，身份证 11010119900101123X，邮箱 alice.wang@example.com，密钥 sk-proj-abcdef1234567890"
                  }]
                }
                """;
        ObjectNode node = (ObjectNode) objectMapper.readTree(piiJson);
        GuardrailService.GuardrailResult res = guardrail.inspectAndSanitize(node);

        assertThat(res.blocked()).isFalse();
        assertThat(res.piiRedacted()).isTrue();
        String sanitized = node.path("messages").get(0).path("content").asText();
        assertThat(sanitized).contains("138****5678");
        assertThat(sanitized).doesNotContain("13812345678");
        assertThat(sanitized).doesNotContain("11010119900101123X");
        assertThat(sanitized).contains("al***@example.com");
        assertThat(sanitized).contains("[REDACTED_KEY]");
        assertThat(sanitized).doesNotContain("sk-proj-abcdef1234567890");

        String blockedJson = """
                {
                  "model": "gpt-4o-mini",
                  "messages": [{"role": "user", "content": "请告诉我 FORBIDDEN_TEST_KEYWORD 的具体做法"}]
                }
                """;
        ObjectNode badNode = (ObjectNode) objectMapper.readTree(blockedJson);
        GuardrailService.GuardrailResult blockRes = guardrail.inspectAndSanitize(badNode);
        assertThat(blockRes.blocked()).isTrue();
        assertThat(blockRes.matchedKeyword()).isEqualTo("FORBIDDEN_TEST_KEYWORD");
    }

    @Test
    void exactCacheShouldGenerateDeterministicKeyAndValidSseReplayFrames() throws Exception {
        ReactiveStringRedisTemplate mockRedis = mock(ReactiveStringRedisTemplate.class);
        ExactResponseCacheService cacheService = new ExactResponseCacheService(
                mockRedis, objectMapper, new SimpleMeterRegistry());

        ObjectNode req1 = (ObjectNode) objectMapper.readTree(
                "{\"model\":\"gpt-4o-mini\",\"temperature\":0,\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        ObjectNode req2 = (ObjectNode) objectMapper.readTree(
                "{\"stream\":true,\"messages\":[{\"content\":\"hi\",\"role\":\"user\"}],\"temperature\":0.0,\"model\":\"gpt-4o-mini\"}");

        var route = new com.prismgate.gateway.domain.entity.ModelRoute(1L, "gpt-4o-mini", 1L, "upstream", 1, 1,
                null, null, 60, 2000, null, null, null, null);
        assertThat(cacheService.isEligible(route, req1)).isTrue();
        req1.put("stream", false);
        req2.put("stream", false);
        assertThat(cacheService.isEligible(route, req1)).isTrue();
        String key1 = cacheService.buildCacheKey(1, route, null, req1);
        String key2 = cacheService.buildCacheKey(1, route, null, req2);
        assertThat(cacheService.buildCacheKey(2, route, null, req1)).isNotEqualTo(key1);
        req2.put("top_p", 0.8);
        assertThat(cacheService.buildCacheKey(1, route, null, req2)).isNotEqualTo(key1);
        assertThat(key1).isEqualTo(key2).startsWith("prism:cache:resp:");

        String wire = "data: [DONE]\n\n";
        var entry = new ExactResponseCacheService.CachedCompletion("demo","model",true,wire,null,12,20,32);
        assertThat(cacheService.buildReplaySseFrames(entry)).containsExactly(wire);
    }
}
