package com.prismgate.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.gateway.service.AuditLogAsyncService;
import com.prismgate.gateway.service.ConfigCacheService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.FluxExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PrismGate 端到端全链路集成测试：
 * 启动真实 Reactor Netty 上游模拟服务 + 内存 H2 (MySQL 模式) + 完整 WebFlux 网关，
 * 覆盖鉴权、模型名重写、非阻塞 SSE 逐片透传、TTFT 与 Usage 采集、客户端提前取消以及异步审计批量落库。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient(timeout = "15000")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:prismgate_test;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.sql.init.mode=always",
        "spring.sql.init.schema-locations=classpath:test-schema.sql,file:../deploy/mysql/usage_ledger.sql",
        "prismgate.audit.flush-interval-ms=200",
        "prismgate.audit.batch-size=10",
        "prismgate.cache.refresh-interval-seconds=300",
        "spring.profiles.active=demo", "PRISM_ADMIN_TOKEN=test-admin", "PRISM_VIEWER_TOKEN=test-viewer",
        "prismgate.rate-limit.enabled=false",
        "prismgate.pubsub.enabled=false"
})
class GatewayEndToEndSseProxyTest {

    private static final String DEMO_API_KEY = "pg-sk-demo-0001";
    private static final AtomicReference<String> LAST_UPSTREAM_BODY = new AtomicReference<>();

    private static DisposableServer mockUpstreamServer;
    private static int mockUpstreamPort;

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ConfigCacheService configCacheService;

    @Autowired
    private AuditLogAsyncService auditLogAsyncService;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeAll
    static void startMockUpstream() {
        mockUpstreamServer = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .route(routes -> routes.post("/v1/chat/completions", (req, res) ->
                        req.receive().aggregate().asString(StandardCharsets.UTF_8).flatMap(bodyStr -> {
                            LAST_UPSTREAM_BODY.set(bodyStr);

                            String errHeader = req.requestHeaders().get("X-Mock-Error-Status");
                            if (errHeader != null) {
                                int status = Integer.parseInt(errHeader);
                                return res.status(status)
                                        .header("Content-Type", "application/json")
                                        .sendString(Mono.just("{\"error\":{\"message\":\"Upstream overloaded\",\"code\":\"mock_" + status + "\"}}"))
                                        .then();
                            }

                            boolean isStream = bodyStr.contains("\"stream\":true");
                            if (isStream) {
                                List<String> sseChunks = List.of(
                                        "data: {\"id\":\"chatcmpl-test\",\"object\":\"chat.completion.chunk\",\"model\":\"mock-gpt-4o-mini-primary\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"\"},\"finish_reason\":null}]}\n\n",
                                        "data: {\"id\":\"chatcmpl-test\",\"object\":\"chat.completion.chunk\",\"model\":\"mock-gpt-4o-mini-primary\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"PrismGate \"},\"finish_reason\":null}]}\n\n",
                                        "data: {\"id\":\"chatcmpl-test\",\"object\":\"chat.completion.chunk\",\"model\":\"mock-gpt-4o-mini-primary\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"SSE 透传成功\"},\"finish_reason\":null}]}\n\n",
                                        "data: {\"id\":\"chatcmpl-test\",\"object\":\"chat.completion.chunk\",\"model\":\"mock-gpt-4o-mini-primary\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n",
                                        "data: {\"id\":\"chatcmpl-test\",\"object\":\"chat.completion.chunk\",\"model\":\"mock-gpt-4o-mini-primary\",\"choices\":[],\"usage\":{\"prompt_tokens\":18,\"completion_tokens\":24,\"total_tokens\":42}}\n\n",
                                        "data: [DONE]\n\n"
                                );
                                Flux<String> stream = Flux.fromIterable(sseChunks)
                                        .delayElements(Duration.ofMillis(20));
                                return res.status(200)
                                        .header("Content-Type", "text/event-stream; charset=UTF-8")
                                        .header("Cache-Control", "no-cache")
                                        .sendString(stream)
                                        .then();
                            }

                            String nonStreamJson = """
                                    {
                                      "id": "chatcmpl-sync-1",
                                      "object": "chat.completion",
                                      "model": "mock-gpt-4o-primary",
                                      "choices": [{"index": 0, "message": {"role": "assistant", "content": "非流式响应OK"}, "finish_reason": "stop"}],
                                      "usage": {"prompt_tokens": 12, "completion_tokens": 16, "total_tokens": 28}
                                    }
                                    """;
                            return res.status(200)
                                    .header("Content-Type", "application/json")
                                    .sendString(Mono.just(nonStreamJson))
                                    .then();
                        })))
                .bindNow();
        mockUpstreamPort = mockUpstreamServer.port();
    }

    @AfterAll
    static void stopMockUpstream() {
        if (mockUpstreamServer != null) {
            mockUpstreamServer.disposeNow();
        }
    }

    @Test
    void usageIsBoundToBearerTenant() {
        webTestClient.get().uri("/v1/usage").exchange().expectStatus().isUnauthorized();
        webTestClient.get().uri("/v1/usage?tenantId=2").header("Authorization","Bearer pg-sk-demo-0001")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.budget").isEqualTo(100.0);
    }

    @BeforeEach
    void pointPrimaryProviderToLocalMock() {
        webTestClient = webTestClient.mutate().defaultHeader("X-Prism-Admin", "test-admin").build();
        jdbcTemplate.update(
                "UPDATE pg_upstream_provider SET base_url = ? WHERE provider_code = 'mock-llm-primary'",
                "http://127.0.0.1:" + mockUpstreamPort);
        jdbcTemplate.update("DELETE FROM pg_request_audit_log");
        configCacheService.refreshAll().block(Duration.ofSeconds(5));
        LAST_UPSTREAM_BODY.set(null);
    }

    @Test
    void shouldRejectMissingOrInvalidApiKey() {
        webTestClient.get()
                .uri("/v1/models")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("missing_api_key");

        webTestClient.get()
                .uri("/v1/models")
                .header("Authorization", "Bearer invalid-key-xyz")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("invalid_api_key");
    }

    @Test
    void shouldProxySseStreamRewriteModelCollectTtftUsageAndPersistAuditLog() throws Exception {
        Map<String, Object> reqBody = Map.of(
                "model", "gpt-4o-mini",
                "stream", true,
                "messages", List.of(Map.of("role", "user", "content", "验证端到端非阻塞 SSE 代理"))
        );

        String ssePayload = webTestClient.post()
                .uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(reqBody)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
                .expectHeader().valueEquals("X-PrismGate-Provider", "mock-llm-primary")
                .expectHeader().valueEquals("X-PrismGate-Upstream-Model", "mock-gpt-4o-mini-primary")
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        assertThat(ssePayload).contains("PrismGate ");
        assertThat(ssePayload).contains("SSE 透传成功");
        assertThat(ssePayload).contains("\"prompt_tokens\":18");
        assertThat(ssePayload).contains("data: [DONE]");

        // 校验网关向真实上游发出的 JSON 已自动重写 model 并注入 stream_options.include_usage=true
        JsonNode forwarded = objectMapper.readTree(LAST_UPSTREAM_BODY.get());
        assertThat(forwarded.path("model").asText()).isEqualTo("mock-gpt-4o-mini-primary");
        assertThat(forwarded.path("stream_options").path("include_usage").asBoolean()).isTrue();

        // 排空异步审计队列并校验落库数据
        auditLogAsyncService.flushNow();

        webTestClient.get()
                .uri("/api/v1/admin/audit-logs?limit=10&offset=0")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.total").isEqualTo(1)
                .jsonPath("$.items[0].tenantCode").isEqualTo("demo-tenant")
                .jsonPath("$.items[0].requestedModel").isEqualTo("gpt-4o-mini")
                .jsonPath("$.items[0].upstreamModel").isEqualTo("mock-gpt-4o-mini-primary")
                .jsonPath("$.items[0].resolvedProviderCode").isEqualTo("mock-llm-primary")
                .jsonPath("$.items[0].stream").isEqualTo(true)
                .jsonPath("$.items[0].finishReason").isEqualTo("COMPLETE")
                .jsonPath("$.items[0].promptTokens").isEqualTo(18)
                .jsonPath("$.items[0].completionTokens").isEqualTo(24)
                .jsonPath("$.items[0].totalTokens").isEqualTo(42)
                .jsonPath("$.items[0].ttftMs").isNumber();
    }

    @Test
    void shouldHandleClientCancelCleanlyDuringSseStream() {
        Map<String, Object> reqBody = Map.of(
                "model", "gpt-4o-mini",
                "stream", true,
                "messages", List.of(Map.of("role", "user", "content", "客户端提前断开测试"))
        );

        FluxExchangeResult<String> result = webTestClient.post()
                .uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(reqBody)
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class);

        StepVerifier.create(result.getResponseBody().take(1))
                .expectNextCount(1)
                .thenCancel()
                .verify(Duration.ofSeconds(5));

        // 等待短时间让 Netty 连接取消回调入队后手动排空
        awaitFlush();
        Integer count = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM pg_request_audit_log", Integer.class);
        assertThat(count).isGreaterThanOrEqualTo(1);
    }

    @Test
    void shouldProxyNonStreamRequestAndPassThroughUpstreamError() {
        Map<String, Object> syncReq = Map.of(
                "model", "gpt-4o",
                "stream", false,
                "messages", List.of(Map.of("role", "user", "content", "非流式测试"))
        );

        webTestClient.post()
                .uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + DEMO_API_KEY)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(syncReq)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-PrismGate-Upstream-Model", "mock-gpt-4o-primary")
                .expectBody()
                .jsonPath("$.usage.total_tokens").isEqualTo(28);

        // 透传上游 503 错误（gpt-4o 无备选渠道，校验最终返回 503 错误）
        webTestClient.post()
                .uri("/v1/chat/completions")
                .header("Authorization", "Bearer " + DEMO_API_KEY)
                .header("X-Mock-Error-Status", "503")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(syncReq)
                .exchange()
                .expectStatus().isEqualTo(503)
                .expectBody()
                .jsonPath("$.error.code").isEqualTo("all_channels_failed");

        // 校验控制面概览与敏感字段脱敏（apiKey / apiKeyHash 不出现在 JSON 中）
        webTestClient.get()
                .uri("/api/v1/admin/overview")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.enabledTenantCount").isEqualTo(2)
                .jsonPath("$.enabledProviderCount").isEqualTo(2)
                .jsonPath("$.enabledLogicalModelCount").isEqualTo(2);

        String providersJson = webTestClient.get()
                .uri("/api/v1/admin/providers")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();
        assertThat(providersJson).doesNotContain("mock-primary-secret");
    }

    private void awaitFlush() {
        try {
            Thread.sleep(250);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        auditLogAsyncService.flushNow();
    }
}
