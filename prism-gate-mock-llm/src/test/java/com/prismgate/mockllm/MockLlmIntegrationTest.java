package com.prismgate.mockllm;

import com.prismgate.mockllm.domain.FaultInjectionRule;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Mock LLM 服务流式吐字与故障注入集成测试。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient
class MockLlmIntegrationTest {

    @Autowired
    private WebTestClient webTestClient;

    @Test
    void shouldStreamOpenAiCompatibleSseWithUsageAndDone() {
        Map<String, Object> body = Map.of(
                "model", "mock-gpt-4o-mini-primary",
                "stream", true,
                "messages", List.of(Map.of("role", "user", "content", "测试 SSE 流式吐字"))
        );

        String responseText = webTestClient.post()
                .uri("/v1/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Mock-TTFT-Ms", "5")
                .header("X-Mock-Chunk-Delay-Ms", "2")
                .bodyValue(body)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(responseText).isNotNull();
        assertThat(responseText).contains("data: {");
        assertThat(responseText).contains("\"object\":\"chat.completion.chunk\"");
        assertThat(responseText).contains("\"usage\"");
        assertThat(responseText).contains("data: [DONE]");
    }

    @Test
    void shouldReturnNonStreamCompletionJson() {
        Map<String, Object> body = Map.of(
                "model", "mock-gpt-4o-primary",
                "stream", false,
                "messages", List.of(Map.of("role", "user", "content", "你好 PrismGate"))
        );

        webTestClient.post()
                .uri("/v1/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Mock-TTFT-Ms", "1")
                .bodyValue(body)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody()
                .jsonPath("$.object").isEqualTo("chat.completion")
                .jsonPath("$.model").isEqualTo("mock-gpt-4o-primary")
                .jsonPath("$.usage.total_tokens").isNumber();
    }

    @Test
    void shouldSupportHeaderAndDynamicFaultInjection() {
        Map<String, Object> body = Map.of(
                "model", "mock-gpt-4o-mini-primary",
                "stream", false,
                "messages", List.of(Map.of("role", "user", "content", "故障测试"))
        );

        // 1. 单次 Header 注入 429
        webTestClient.post()
                .uri("/v1/chat/completions")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Mock-Error-Status", "429")
                .bodyValue(body)
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("mock_status_429");

        // 2. 动态全局开启 100% 503 故障
        FaultInjectionRule rule = new FaultInjectionRule(true, 1.0, 503, "Primary overloaded", 0L, 0L, null, 0L, 0.0);
        webTestClient.post()
                .uri("/mock/fault")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(rule)
                .exchange()
                .expectStatus().isOk();

        try {
            webTestClient.post()
                    .uri("/v1/chat/completions")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body)
                    .exchange()
                    .expectStatus().isEqualTo(503)
                    .expectBody()
                    .jsonPath("$.error.message").isEqualTo("Primary overloaded");
        } finally {
            // 3. 重置故障规则
            webTestClient.delete()
                    .uri("/mock/fault")
                    .exchange()
                    .expectStatus().isOk();
        }
    }
}
