package com.prismgate.gateway.controlplane;

import com.prismgate.gateway.domain.dto.AdminChannelDtos.ChannelProbeResult;
import com.prismgate.gateway.domain.dto.AdminChannelDtos.ChannelView;
import com.prismgate.gateway.domain.dto.AdminChannelDtos.CreateChannelRequest;
import com.prismgate.gateway.domain.dto.AdminChannelDtos.MockProfileRequest;
import com.prismgate.gateway.domain.dto.AdminChannelDtos.MockProfileResult;
import com.prismgate.gateway.domain.dto.AdminChannelDtos.UpdateChannelRequest;
import com.prismgate.gateway.domain.dto.ApiResponse;
import com.prismgate.gateway.domain.entity.UpstreamProvider;
import com.prismgate.gateway.domain.enums.EntityStatus;
import com.prismgate.gateway.repository.ModelRouteRepository;
import com.prismgate.gateway.repository.UpstreamProviderRepository;
import com.prismgate.gateway.service.ChannelCircuitBreaker;
import com.prismgate.gateway.service.GatewayConfigCacheService;
import com.prismgate.gateway.service.RealtimeMetricsService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 阶段 3A 控制面：上游渠道管理、熔断器控制、主动健康探测与 Mock 节点模式切换。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminChannelController {

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(4);
    private static final Duration MOCK_TIMEOUT = Duration.ofSeconds(5);
    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE = new ParameterizedTypeReference<>() {};

    private final UpstreamProviderRepository providerRepository;
    private final ModelRouteRepository modelRouteRepository;
    private final ChannelCircuitBreaker circuitBreaker;
    private final RealtimeMetricsService realtimeMetricsService;
    private final GatewayConfigCacheService gatewayConfigCacheService;
    private final WebClient upstreamWebClient;
    private final Scheduler jdbcScheduler;

    public AdminChannelController(
            UpstreamProviderRepository providerRepository,
            ModelRouteRepository modelRouteRepository,
            ChannelCircuitBreaker circuitBreaker,
            RealtimeMetricsService realtimeMetricsService,
            GatewayConfigCacheService gatewayConfigCacheService,
            @Qualifier("upstreamWebClient") WebClient upstreamWebClient,
            @Qualifier("jdbcScheduler") Scheduler jdbcScheduler
    ) {
        this.providerRepository = providerRepository;
        this.modelRouteRepository = modelRouteRepository;
        this.circuitBreaker = circuitBreaker;
        this.realtimeMetricsService = realtimeMetricsService;
        this.gatewayConfigCacheService = gatewayConfigCacheService;
        this.upstreamWebClient = upstreamWebClient;
        this.jdbcScheduler = jdbcScheduler;
    }

    /**
     * 列表查询上游渠道，附带内存中的熔断器状态与近 30 秒失败率。
     */
    @GetMapping("/channels")
    public Mono<ApiResponse<List<ChannelView>>> listChannels() {
        return Mono.fromCallable(providerRepository::findAll)
                .subscribeOn(jdbcScheduler)
                .map(providers -> providers.stream().map(this::toChannelView).toList())
                .map(ApiResponse::ok);
    }

    /**
     * 新增上游渠道，写库成功后自动广播 Redis Pub/Sub 配置热更新。
     */
    @PostMapping("/channels")
    public Mono<ApiResponse<ChannelView>> createChannel(@RequestBody CreateChannelRequest req) {
        if (req == null || isBlank(req.providerCode()) || isBlank(req.providerName()) || isBlank(req.baseUrl())) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "providerCode、providerName 与 baseUrl 均不能为空"));
        }
        String normalizedUrl = normalizeBaseUrl(req.baseUrl());
        if (!normalizedUrl.startsWith("http://") && !normalizedUrl.startsWith("https://")) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "baseUrl 必须以 http:// 或 https:// 开头"));
        }

        String status = normalizeStatus(req.status(), "ENABLED");
        return Mono.fromCallable(() -> {
                    try {
                        Long id = providerRepository.insert(
                                req.providerCode().trim(),
                                req.providerName().trim(),
                                isBlank(req.protocol()) ? "OPENAI_COMPATIBLE" : req.protocol().trim(),
                                normalizedUrl,
                                req.apiKey() != null ? req.apiKey().trim() : "",
                                req.weight() != null ? req.weight() : 100,
                                req.priority() != null ? req.priority() : 1,
                                req.connectTimeoutMs() != null ? req.connectTimeoutMs() : 3000,
                                req.readTimeoutMs() != null ? req.readTimeoutMs() : 60000,
                                req.maxConnections() != null ? req.maxConnections() : 200,
                                status
                        );
                        return providerRepository.findById(id)
                                .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "渠道创建后回查失败"));
                    } catch (DuplicateKeyException ex) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT,
                                "渠道编码已存在: " + req.providerCode().trim());
                    }
                })
                .subscribeOn(jdbcScheduler)
                .flatMap(created -> gatewayConfigCacheService.publishAndReload("CHANNEL")
                        .thenReturn(ApiResponse.ok("渠道创建成功", toChannelView(created))));
    }

    /**
     * 编辑上游渠道，写库成功后自动广播 Redis Pub/Sub 配置热更新。
     */
    @PutMapping("/channels/{id}")
    public Mono<ApiResponse<ChannelView>> updateChannel(
            @PathVariable Long id,
            @RequestBody UpdateChannelRequest req
    ) {
        if (req == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        }
        return Mono.fromCallable(() -> {
                    UpstreamProvider existing = providerRepository.findById(id)
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "上游渠道不存在: id=" + id));

                    String baseUrl = isBlank(req.baseUrl()) ? existing.baseUrl() : normalizeBaseUrl(req.baseUrl());
                    if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "baseUrl 必须以 http:// 或 https:// 开头");
                    }

                    if (!baseUrl.equals(existing.baseUrl()) && !isBlank(existing.apiKey()) && isBlank(req.apiKey())) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "变更地址时必须重新指定密钥");
                    }
                    String providerName = isBlank(req.providerName()) ? existing.providerName() : req.providerName().trim();
                    String protocol = isBlank(req.protocol()) ? existing.protocol() : req.protocol().trim();
                    int weight = req.weight() != null && req.weight() > 0 ? req.weight() : existing.weight();
                    int priority = req.priority() != null && req.priority() > 0 ? req.priority() : existing.priority();
                    int connectTimeoutMs = req.connectTimeoutMs() != null && req.connectTimeoutMs() > 0
                            ? req.connectTimeoutMs() : existing.connectTimeoutMs();
                    int readTimeoutMs = req.readTimeoutMs() != null && req.readTimeoutMs() > 0
                            ? req.readTimeoutMs() : existing.readTimeoutMs();
                    int maxConnections = req.maxConnections() != null && req.maxConnections() > 0
                            ? req.maxConnections() : existing.maxConnections();
                    String status = normalizeStatus(req.status(), existing.status().name());

                    providerRepository.update(
                            id,
                            providerName,
                            protocol,
                            baseUrl,
                            req.apiKey(),
                            weight,
                            priority,
                            connectTimeoutMs,
                            readTimeoutMs,
                            maxConnections,
                            status
                    );
                    return providerRepository.findById(id)
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "上游渠道不存在: id=" + id));
                })
                .subscribeOn(jdbcScheduler)
                .flatMap(updated -> gatewayConfigCacheService.publishAndReload("CHANNEL")
                        .thenReturn(ApiResponse.ok("渠道更新成功", toChannelView(updated))));
    }

    /**
     * 删除上游渠道（若仍被路由规则引用则拒绝删除），成功后自动广播热更新。
     */
    @DeleteMapping("/channels/{id}")
    public Mono<ApiResponse<Map<String, Object>>> deleteChannel(@PathVariable Long id) {
        return Mono.fromCallable(() -> {
                    UpstreamProvider existing = providerRepository.findById(id)
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "上游渠道不存在: id=" + id));
                    long refRoutes = modelRouteRepository.countByProviderId(id);
                    if (refRoutes > 0) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT,
                                "渠道 [" + existing.providerCode() + "] 仍被 " + refRoutes + " 条路由规则引用，请先解绑或删除关联路由");
                    }
                    providerRepository.deleteById(id);
                    return existing;
                })
                .subscribeOn(jdbcScheduler)
                .flatMap(deleted -> gatewayConfigCacheService.publishAndReload("CHANNEL")
                        .thenReturn(ApiResponse.ok("渠道删除成功", Map.of(
                                "deletedId", deleted.id(),
                                "providerCode", deleted.providerCode()
                        ))));
    }

    /**
     * 向指定渠道健康检查端点发起一次非阻塞探活，返回连通状态与毫秒延迟。
     */
    @PostMapping("/channels/{id}/probe")
    public Mono<ApiResponse<ChannelProbeResult>> probeChannel(@PathVariable Long id) {
        return Mono.fromCallable(() -> providerRepository.findById(id)
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "上游渠道不存在: id=" + id)))
                .subscribeOn(jdbcScheduler)
                .flatMap(this::executeProbe)
                .map(ApiResponse::ok);
    }

    /**
     * 手动重置指定渠道的熔断器为 CLOSED 状态。
     */
    @PostMapping("/channels/{id}/circuit/reset")
    public Mono<ApiResponse<ChannelCircuitBreaker.BreakerSnapshot>> resetCircuitBreaker(@PathVariable Long id) {
        return Mono.fromCallable(() -> providerRepository.findById(id)
                        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "上游渠道不存在: id=" + id)))
                .subscribeOn(jdbcScheduler)
                .map(provider -> circuitBreaker.reset(provider.providerCode()))
                .map(snapshot -> ApiResponse.ok("熔断器已重置为 CLOSED", snapshot));
    }

    /**
     * 查询指定 Mock 上游节点当前的模拟配置 (/mock/config)。
     */
    @GetMapping("/mock/profile")
    public Mono<ApiResponse<MockProfileResult>> getMockProfile(
            @RequestParam(required = false) Long channelId,
            @RequestParam(required = false) String providerCode,
            @RequestParam(required = false) String baseUrl
    ) {
        return resolveMockTarget(channelId, providerCode, baseUrl)
                .flatMap(target -> {
                    String configUrl = target.baseUrl() + "/mock/config";
                    return upstreamWebClient.get()
                            .uri(configUrl)
                            .retrieve()
                            .bodyToMono(MAP_TYPE)
                            .timeout(MOCK_TIMEOUT)
                            .map(resp -> ApiResponse.ok(new MockProfileResult(
                                    target.channelId(),
                                    target.providerCode(),
                                    configUrl,
                                    "CURRENT",
                                    resp,
                                    Instant.now()
                            )))
                            .onErrorMap(ex -> new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                                    "获取 Mock 节点配置失败 [" + configUrl + "]: " + ex.getMessage()));
                });
    }

    /**
     * 转发请求到对应 Mock 上游服务的 /mock/config 接口，支持一键切换正常 / 高延迟 / 返回错误码模式。
     */
    @PostMapping("/mock/profile")
    public Mono<ApiResponse<MockProfileResult>> applyMockProfile(@RequestBody MockProfileRequest req) {
        if (req == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        }
        return resolveMockTarget(req.channelId(), req.providerCode(), req.baseUrl())
                .flatMap(target -> {
                    String appliedProfile = resolveProfileLabel(req.profile());
                    Map<String, Object> payload = buildMockConfigPayload(req, appliedProfile);
                    String configUrl = target.baseUrl() + "/mock/config";

                    return upstreamWebClient.post()
                            .uri(configUrl)
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(payload)
                            .retrieve()
                            .bodyToMono(MAP_TYPE)
                            .timeout(MOCK_TIMEOUT)
                            .map(resp -> ApiResponse.ok("Mock 节点模式切换成功", new MockProfileResult(
                                    target.channelId(),
                                    target.providerCode(),
                                    configUrl,
                                    appliedProfile,
                                    resp,
                                    Instant.now()
                            )))
                            .onErrorMap(ex -> new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                                    "转发 Mock 节点配置失败 [" + configUrl + "]: " + ex.getMessage()));
                });
    }

    private Mono<ChannelProbeResult> executeProbe(UpstreamProvider provider) {
        String baseUrl = provider.normalizedBaseUrl();
        String healthUrl = baseUrl + "/actuator/health";
        String modelsUrl = provider.apiRoot() + "/models";

        return probeSingleUrl(provider, healthUrl, false)
                .flatMap(first -> {
                    // 若目标节点不是 Spring Boot Actuator（返回 404），降级探测 OpenAI 标准的 /v1/models
                    if (!first.reachable() && Integer.valueOf(404).equals(first.httpStatus())) {
                        return probeSingleUrl(provider, modelsUrl, true);
                    }
                    return Mono.just(first);
                });
    }

    private Mono<ChannelProbeResult> probeSingleUrl(UpstreamProvider provider, String url, boolean withAuth) {
        long startNanos = System.nanoTime();
        WebClient.RequestHeadersSpec<?> spec = upstreamWebClient.get().uri(url);
        if (withAuth && provider.apiKey() != null && !provider.apiKey().isBlank()) {
            spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + provider.apiKey());
        }
        return spec.exchangeToMono(resp -> {
                    int status = resp.statusCode().value();
                    boolean reachable = resp.statusCode().is2xxSuccessful();
                    long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                    return resp.releaseBody()
                            .thenReturn(new ChannelProbeResult(
                                    provider.id(),
                                    provider.providerCode(),
                                    provider.normalizedBaseUrl(),
                                    url,
                                    reachable,
                                    status,
                                    latencyMs,
                                    reachable ? "上游健康检查通过" : "上游返回非 2xx 状态码: HTTP " + status,
                                    Instant.now()
                            ));
                })
                .timeout(PROBE_TIMEOUT)
                .onErrorResume(ex -> {
                    long latencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                    return Mono.just(new ChannelProbeResult(
                            provider.id(),
                            provider.providerCode(),
                            provider.normalizedBaseUrl(),
                            url,
                            false,
                            null,
                            latencyMs,
                            "探测失败: " + ex.getMessage(),
                            Instant.now()
                    ));
                });
    }

    private Mono<MockTarget> resolveMockTarget(Long channelId, String providerCode, String rawBaseUrl) {
        if (channelId != null) {
            return Mono.fromCallable(() -> providerRepository.findById(channelId)
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "上游渠道不存在: id=" + channelId)))
                    .subscribeOn(jdbcScheduler)
                    .map(p -> new MockTarget(p.id(), p.providerCode(), p.normalizedBaseUrl()));
        }
        if (!isBlank(providerCode)) {
            return Mono.fromCallable(() -> providerRepository.findByCode(providerCode.trim())
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "上游渠道不存在: code=" + providerCode.trim())))
                    .subscribeOn(jdbcScheduler)
                    .map(p -> new MockTarget(p.id(), p.providerCode(), p.normalizedBaseUrl()));
        }
        if (!isBlank(rawBaseUrl)) {
            String normalized = normalizeBaseUrl(rawBaseUrl);
            if (!normalized.startsWith("http://") && !normalized.startsWith("https://")) {
                return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "baseUrl 必须以 http:// 或 https:// 开头"));
            }
            return Mono.just(new MockTarget(null, "custom-mock", normalized));
        }
        return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "必须指定 channelId、providerCode 或 baseUrl 之一"));
    }

    private String resolveProfileLabel(String rawProfile) {
        if (isBlank(rawProfile)) {
            return "CUSTOM";
        }
        return rawProfile.trim().toUpperCase(Locale.ROOT);
    }

    private Map<String, Object> buildMockConfigPayload(MockProfileRequest req, String profile) {
        Map<String, Object> payload = new LinkedHashMap<>();
        switch (profile) {
            case "NORMAL", "RESET", "HEALTHY" -> {
                payload.put("enabled", false);
                payload.put("errorRate", 0.0);
                payload.put("errorStatus", 503);
                payload.put("errorMessage", "Normal profile");
                payload.put("ttftMs", req.ttftMs());
                payload.put("chunkDelayMs", req.chunkDelayMs());
                payload.put("failAfterChunks", null);
                payload.put("hangMs", 0L);
                payload.put("hangRate", 0.0);
            }
            case "HIGH_LATENCY", "SLOW", "LATENCY", "TIMEOUT" -> {
                long ttft = req.ttftMs() != null ? req.ttftMs() : 3500L;
                long chunkDelay = req.chunkDelayMs() != null ? req.chunkDelayMs() : 120L;
                long hangMs = req.hangMs() != null ? req.hangMs() : 3500L;
                double hangRate = req.hangRate() != null ? req.hangRate() : 1.0;
                payload.put("enabled", true);
                payload.put("errorRate", req.errorRate() != null ? req.errorRate() : 0.0);
                payload.put("errorStatus", req.errorStatus() != null ? req.errorStatus() : 503);
                payload.put("errorMessage", isBlank(req.errorMessage()) ? "Simulated high latency" : req.errorMessage());
                payload.put("ttftMs", ttft);
                payload.put("chunkDelayMs", chunkDelay);
                payload.put("failAfterChunks", req.failAfterChunks());
                payload.put("hangMs", hangMs);
                payload.put("hangRate", hangRate);
            }
            case "ERROR", "FAULT", "ERROR_500", "ERROR_503", "ERROR_429" -> {
                int defaultStatus = switch (profile) {
                    case "ERROR_429" -> 429;
                    case "ERROR_500" -> 500;
                    default -> 503;
                };
                int errorStatus = req.errorStatus() != null ? req.errorStatus() : defaultStatus;
                double errorRate = req.errorRate() != null ? req.errorRate() : 1.0;
                payload.put("enabled", true);
                payload.put("errorRate", errorRate);
                payload.put("errorStatus", errorStatus);
                payload.put("errorMessage", isBlank(req.errorMessage())
                        ? "Simulated upstream HTTP " + errorStatus + " fault" : req.errorMessage());
                payload.put("ttftMs", req.ttftMs());
                payload.put("chunkDelayMs", req.chunkDelayMs());
                payload.put("failAfterChunks", req.failAfterChunks());
                payload.put("hangMs", req.hangMs() != null ? req.hangMs() : 0L);
                payload.put("hangRate", req.hangRate() != null ? req.hangRate() : 0.0);
            }
            default -> {
                boolean enabled = req.enabled() != null
                        ? req.enabled()
                        : ((req.errorRate() != null && req.errorRate() > 0)
                        || (req.hangRate() != null && req.hangRate() > 0)
                        || (req.ttftMs() != null && req.ttftMs() > 0)
                        || (req.hangMs() != null && req.hangMs() > 0));
                payload.put("enabled", enabled);
                payload.put("errorRate", req.errorRate() != null ? req.errorRate() : 0.0);
                payload.put("errorStatus", req.errorStatus() != null ? req.errorStatus() : 503);
                payload.put("errorMessage", isBlank(req.errorMessage()) ? "Custom mock fault rule" : req.errorMessage());
                payload.put("ttftMs", req.ttftMs());
                payload.put("chunkDelayMs", req.chunkDelayMs());
                payload.put("failAfterChunks", req.failAfterChunks());
                payload.put("hangMs", req.hangMs() != null ? req.hangMs() : 0L);
                payload.put("hangRate", req.hangRate() != null ? req.hangRate() : 0.0);
            }
        }
        return payload;
    }

    private ChannelView toChannelView(UpstreamProvider provider) {
        ChannelCircuitBreaker.BreakerSnapshot breaker = circuitBreaker.getSnapshot(provider.providerCode());
        RealtimeMetricsService.ChannelWindowSummary rt = realtimeMetricsService.getChannelSummary(provider.providerCode());
        double roundedFailureRate = Math.round(breaker.failureRate() * 10000.0) / 10000.0;
        double roundedSuccessRate = Math.round(rt.successRate() * 10000.0) / 10000.0;

        return new ChannelView(
                provider.id(),
                provider.providerCode(),
                provider.providerName(),
                provider.protocol(),
                provider.baseUrl(),
                provider.apiKey() != null && !provider.apiKey().isBlank(),
                provider.weight(),
                provider.priority(),
                provider.connectTimeoutMs(),
                provider.readTimeoutMs(),
                provider.maxConnections(),
                provider.status().name(),
                breaker.state(),
                roundedFailureRate,
                breaker.windowTotal(),
                breaker.windowFailures(),
                breaker.consecutiveFailures(),
                breaker.remainingOpenMs(),
                breaker.lastStateChangeAt(),
                rt.requests60s(),
                roundedSuccessRate,
                rt.avgTtftMs(),
                provider.createdAt(),
                provider.updatedAt()
        );
    }

    private String normalizeBaseUrl(String baseUrl) {
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private String normalizeStatus(String status, String fallback) {
        if (isBlank(status)) {
            return fallback;
        }
        return EntityStatus.fromString(status).name();
    }

    private boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private record MockTarget(Long channelId, String providerCode, String baseUrl) {
    }
}
