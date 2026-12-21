package com.prismgate.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.gateway.service.ApiKeyHashUtils;
import com.prismgate.gateway.service.ChannelCircuitBreaker;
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
 * 阶段 3A 控制面管理 API 与实时 SSE 监控流全链路集成测试。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureWebTestClient(timeout = "15000")
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:prismgate_stage3_test;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.sql.init.mode=always",
        "spring.sql.init.schema-locations=classpath:test-schema.sql,file:../deploy/mysql/usage_ledger.sql",
        "prismgate.audit.flush-interval-ms=200",
        "prismgate.cache.refresh-interval-seconds=300",
        "spring.profiles.active=demo", "PRISM_ADMIN_TOKEN=test-admin", "PRISM_VIEWER_TOKEN=test-viewer",
        "prismgate.rate-limit.enabled=false",
        "prismgate.pubsub.enabled=false"
})
class Stage3ControlPlaneTest {

    private static final AtomicReference<String> LAST_MOCK_CONFIG_BODY = new AtomicReference<>();
    private static DisposableServer mockServer;
    private static int mockPort;

    @Autowired
    private WebTestClient webTestClient;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ChannelCircuitBreaker circuitBreaker;

    @Autowired
    private ConfigCacheService configCacheService;

    @Autowired
    private ObjectMapper objectMapper;

    @BeforeAll
    static void startMockServer() {
        mockServer = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .route(routes -> routes
                        .get("/actuator/health", (req, res) -> res.status(200)
                                .header("Content-Type", "application/json")
                                .sendString(Mono.just("{\"status\":\"UP\"}"))
                                .then())
                        .post("/mock/config", (req, res) -> req.receive().aggregate().asString(StandardCharsets.UTF_8)
                                .flatMap(body -> {
                                    LAST_MOCK_CONFIG_BODY.set(body);
                                    return res.status(200)
                                            .header("Content-Type", "application/json")
                                            .sendString(Mono.just("{\"nodeId\":\"mock-test\",\"rule\":" + body + "}"))
                                            .then();
                                })))
                .bindNow();
        mockPort = mockServer.port();
    }

    @AfterAll
    static void stopMockServer() {
        if (mockServer != null) {
            mockServer.disposeNow();
        }
    }

    @org.junit.jupiter.api.Test
    void protectsBothAdminPrefixesAndAuthenticatesSession() {
        var anonymous = webTestClient.mutate().defaultHeaders(h -> h.remove("X-Prism-Admin")).build();
        for (var url : java.util.List.of("/api/admin/routes","/api/v1/admin/tenants","/actuator/metrics"))
            anonymous.get().uri(url).exchange().expectStatus().isUnauthorized();
        anonymous.post().uri("/api/admin/routes").header("X-Prism-Admin", "test-viewer")
                .exchange().expectStatus().isForbidden();
        var login = webTestClient.post().uri("/api/session").exchange().expectStatus().isOk()
                .expectHeader().valueEquals("X-Prism-Role", "ADMIN").returnResult(Void.class);
        var session = login.getResponseCookies().getFirst("SESSION").getValue();
        anonymous.get().uri("/api/admin/routes").cookie("SESSION", session).exchange().expectStatus().isOk();
        anonymous.post().uri("/api/admin/routes").cookie("SESSION", session).exchange().expectStatus().isForbidden();
        anonymous.delete().uri("/api/session").cookie("SESSION", session).header("X-Prism-UI","1")
                .exchange().expectStatus().isOk();
        anonymous.get().uri("/api/admin/routes").cookie("SESSION", session).exchange().expectStatus().isUnauthorized();
    }

    @BeforeEach
    void resetUpstreamUrl() {
        webTestClient = webTestClient.mutate().defaultHeader("X-Prism-Admin", "test-admin").build();
        LAST_MOCK_CONFIG_BODY.set(null);
        jdbcTemplate.update("UPDATE pg_upstream_provider SET base_url = ? WHERE id = 1",
                "http://127.0.0.1:" + mockPort);
        configCacheService.refreshAll().block();
    }

    @Test
    void shouldManageChannelsProbeResetBreakerAndSwitchMockProfile() throws Exception {
        // 1. 触发一次失败并强制熔断 OPEN，校验列表接口返回熔断状态与近 30s 失败率
        circuitBreaker.forceState("mock-llm-primary", ChannelCircuitBreaker.State.OPEN);
        byte[] listBytes = webTestClient.get()
                .uri("/api/admin/channels")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .returnResult()
                .getResponseBody();
        JsonNode listJson = objectMapper.readTree(listBytes);
        assertThat(listJson.path("code").asInt()).isEqualTo(0);
        assertThat(listJson.path("data").isArray()).isTrue();
        JsonNode primary = listJson.path("data").get(0);
        assertThat(primary.path("providerCode").asText()).isEqualTo("mock-llm-primary");
        assertThat(primary.path("circuitState").asText()).isEqualTo("OPEN");
        assertThat(primary.has("failureRate30s")).isTrue();

        // 2. 手动重置熔断器为 CLOSED
        webTestClient.post()
                .uri("/api/admin/channels/1/circuit/reset")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0)
                .jsonPath("$.data.state").isEqualTo("CLOSED");

        // 3. 主动健康探测
        webTestClient.post()
                .uri("/api/admin/channels/1/probe")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0)
                .jsonPath("$.data.reachable").isEqualTo(true)
                .jsonPath("$.data.httpStatus").isEqualTo(200)
                .jsonPath("$.data.latencyMs").isNumber();

        // 4. 转发切换 Mock 上游模拟模式
        webTestClient.post()
                .uri("/api/admin/mock/profile")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("channelId", 1, "profile", "ERROR_503"))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0)
                .jsonPath("$.data.appliedProfile").isEqualTo("ERROR_503");
        assertThat(LAST_MOCK_CONFIG_BODY.get()).contains("\"errorStatus\":503").contains("\"errorRate\":1.0");

        // 5. 新增 -> 编辑 -> 删除临时渠道
        byte[] createBytes = webTestClient.post()
                .uri("/api/admin/channels")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(
                        "providerCode", "mock-llm-stage3-temp",
                        "providerName", "临时测试节点",
                        "baseUrl", "http://127.0.0.1:" + mockPort,
                        "priority", 3,
                        "weight", 50
                ))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .returnResult()
                .getResponseBody();
        long tempId = objectMapper.readTree(createBytes).path("data").path("id").asLong();
        assertThat(tempId).isPositive();

        webTestClient.put()
                .uri("/api/admin/channels/" + tempId)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("providerName", "已更新临时节点", "weight", 80))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.providerName").isEqualTo("已更新临时节点")
                .jsonPath("$.data.weight").isEqualTo(80);

        webTestClient.delete()
                .uri("/api/admin/channels/" + tempId)
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0);
    }

    @Test
    void shouldCreateApiKeyWithHashOnlyAndManageQuota() throws Exception {
        byte[] createBytes = webTestClient.post()
                .uri("/api/admin/api-keys")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(
                        "tenantName", "Stage3 测试租户",
                        "rpmLimit", 30,
                        "tpmLimit", 50000,
                        "monthlyBudgetUsd", 250.0
                ))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .returnResult()
                .getResponseBody();

        JsonNode created = objectMapper.readTree(createBytes);
        String rawApiKey = created.path("data").path("rawApiKey").asText();
        long keyId = created.path("data").path("apiKey").path("id").asLong();

        assertThat(rawApiKey).startsWith(ApiKeyHashUtils.PLATFORM_KEY_PREFIX);
        assertThat(rawApiKey.length()).isEqualTo(ApiKeyHashUtils.PLATFORM_KEY_PREFIX.length() + 32);

        String storedHash = jdbcTemplate.queryForObject(
                "SELECT api_key_hash FROM pg_tenant WHERE id = ?", String.class, keyId);
        assertThat(storedHash).isEqualTo(ApiKeyHashUtils.sha256Hex(rawApiKey));
        assertThat(storedHash).doesNotContain(rawApiKey);

        // 编辑配额
        webTestClient.put()
                .uri("/api/admin/api-keys/" + keyId)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("rpmLimit", 99, "tpmLimit", 88888, "monthlyBudgetUsd", 500))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.rpmLimit").isEqualTo(99)
                .jsonPath("$.data.tpmLimit").isEqualTo(88888);

        // 停用 -> 启用 -> 重置已用额度
        webTestClient.post()
                .uri("/api/admin/api-keys/" + keyId + "/disable")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.status").isEqualTo("DISABLED");

        webTestClient.post()
                .uri("/api/admin/api-keys/" + keyId + "/enable")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.status").isEqualTo("ENABLED");

        webTestClient.post()
                .uri("/api/admin/api-keys/" + keyId + "/reset-usage")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.budgetResetAt").isNotEmpty();

        // 列表查询
        webTestClient.get()
                .uri("/api/admin/api-keys")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0)
                .jsonPath("$.data").isArray();

        // 清理
        webTestClient.delete()
                .uri("/api/admin/api-keys/" + keyId)
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    void shouldManageRoutesLogsAlertsOverviewAndSseStream() throws Exception {
        // 1. 路由 CRUD
        byte[] routeCreate = webTestClient.post()
                .uri("/api/admin/routes")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of(
                        "logicalModel", "claude-3-5-sonnet-stage3",
                        "providerId", 1,
                        "upstreamModel", "mock-claude-primary",
                        "priority", 1,
                        "weight", 100,
                        "fallbackChannelIds", List.of(2),
                        "cacheTtlSec", 45,
                        "ttftTimeoutMs", 1800
                ))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .returnResult()
                .getResponseBody();
        JsonNode routeNode = objectMapper.readTree(routeCreate).path("data");
        long routeId = routeNode.path("id").asLong();
        assertThat(routeNode.path("fallbackChannelIds").get(0).asLong()).isEqualTo(2L);
        assertThat(routeNode.path("cacheTtlSec").asInt()).isEqualTo(45);
        assertThat(routeNode.path("ttftTimeoutMs").asInt()).isEqualTo(1800);

        webTestClient.put()
                .uri("/api/admin/routes/" + routeId)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("cacheTtlSec", 90, "ttftTimeoutMs", 2200))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.cacheTtlSec").isEqualTo(90)
                .jsonPath("$.data.ttftTimeoutMs").isEqualTo(2200);

        webTestClient.delete()
                .uri("/api/admin/routes/" + routeId)
                .exchange()
                .expectStatus().isOk();

        // 2. 插入测试日志与告警验证分页筛选、Trace 详情、告警 ACK 和 Overview
        jdbcTemplate.update("""
                INSERT INTO pg_request_audit_log (
                    request_id, trace_id, tenant_id, tenant_code, api_key_prefix,
                    requested_model, resolved_provider_code, upstream_model,
                    is_stream, is_fallback, is_cache_hit, http_status, finish_reason,
                    ttft_ms, total_latency_ms, prompt_tokens, completion_tokens, total_tokens,
                    estimated_cost_usd, client_ip
                ) VALUES (?, ?, 1, 'demo-tenant', 'pg-sk-demo...', 'gpt-4o-mini', 'mock-llm-primary',
                          'mock-gpt-4o-mini-primary', 1, 1, 0, 200, 'COMPLETE', 120, 620, 50, 100, 150, 0.000068, '127.0.0.1')
                """, "req-stage3-001", "trace-stage3-001");

        jdbcTemplate.update("""
                INSERT INTO gateway_alert_event (event_type, severity, provider_code, message, acknowledged)
                VALUES ('CIRCUIT_BREAKER_OPEN', 'CRITICAL', 'mock-llm-primary', 'Stage3 测试熔断告警', 0)
                """);
        Long alertId = jdbcTemplate.queryForObject("SELECT MAX(id) FROM gateway_alert_event", Long.class);

        webTestClient.get()
                .uri("/api/admin/logs?traceId=trace-stage3-001&isFallback=true&page=1&size=10")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.total").isEqualTo(1)
                .jsonPath("$.data.items[0].traceId").isEqualTo("trace-stage3-001");

        webTestClient.get()
                .uri("/api/admin/logs/trace-stage3-001")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.latencyBreakdown.ttftMs").isEqualTo(120)
                .jsonPath("$.data.latencyBreakdown.generationLatencyMs").isEqualTo(500)
                .jsonPath("$.data.billing.totalTokens").isEqualTo(150);

        webTestClient.get()
                .uri("/api/admin/alerts?acknowledged=false")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.unacknowledgedCount").isNumber();

        webTestClient.post()
                .uri("/api/admin/alerts/" + alertId + "/ack")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.acknowledged").isEqualTo(true);

        webTestClient.get()
                .uri("/api/admin/metrics/overview")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.code").isEqualTo(0)
                .jsonPath("$.data.todayTotalRequests").isNumber()
                .jsonPath("$.data.trend15m").isArray();

        // 3. 验证 SSE /api/admin/metrics/stream 持续推送合法 JSON 快照
        FluxExchangeResult<String> sseResult = webTestClient.get()
                .uri("/api/admin/metrics/stream")
                .accept(MediaType.TEXT_EVENT_STREAM)
                .exchange()
                .expectStatus().isOk()
                .returnResult(String.class);

        StepVerifier.create(sseResult.getResponseBody().take(2))
                .assertNext(frame -> {
                    assertThat(frame).contains("\"qps\"").contains("\"ttftP50\"").contains("\"series\"");
                })
                .assertNext(frame -> {
                    assertThat(frame).contains("\"channels\"").contains("\"activeSseStreams\"");
                })
                .expectComplete()
                .verify(Duration.ofSeconds(6));
    }
}
