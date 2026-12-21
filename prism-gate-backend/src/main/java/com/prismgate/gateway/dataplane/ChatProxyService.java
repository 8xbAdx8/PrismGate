package com.prismgate.gateway.dataplane;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.prismgate.gateway.domain.dto.ApiErrorResponse;
import com.prismgate.gateway.domain.dto.TokenUsage;
import com.prismgate.gateway.domain.entity.ModelRoute;
import com.prismgate.gateway.domain.entity.RateLimitPolicy;
import com.prismgate.gateway.domain.entity.Tenant;
import com.prismgate.gateway.domain.entity.UpstreamProvider;
import com.prismgate.gateway.domain.enums.FinishReason;
import com.prismgate.gateway.service.AlertEventAsyncService;
import com.prismgate.gateway.service.ChannelCircuitBreaker;
import com.prismgate.gateway.service.ConfigCacheService;
import com.prismgate.gateway.service.ExactResponseCacheService;
import com.prismgate.gateway.service.GuardrailService;
import com.prismgate.gateway.service.ModelRouterService;
import com.prismgate.gateway.service.RateLimitService;
import com.prismgate.gateway.service.RealtimeMetricsService;
import com.prismgate.gateway.service.SseUsageTap;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

import com.prismgate.gateway.service.UsageLedger;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

/**
 * PrismGate 核心数据面非阻塞代理与流量治理编排服务。
 * 完整执行链路：
 * JSON 校验 -> 前置安全与 PII 脱敏护栏 -> Redis+Lua RPM/TPM 两阶段预占 ->
 * 路由候选链解析 -> 低随机性精确响应缓存 -> Pre-TTFT 熔断筛选与无感降级切换 ->
 * 非阻塞 SSE 逐片透传 -> 异步 TPM 结算、缓存回写与有界队列审计落库。
 */
@Service
public class ChatProxyService {

    private static final Logger log = LoggerFactory.getLogger(ChatProxyService.class);
    private static final MediaType TEXT_EVENT_STREAM_UTF8 = new MediaType("text", "event-stream", StandardCharsets.UTF_8);


    private final UsageLedger ledger;
    private final UpstreamAdapter upstream;
    private final ConfigCacheService configCacheService;
    private final ModelRouterService modelRouterService;
    private final RateLimitService rateLimitService;
    private final ChannelCircuitBreaker circuitBreaker;
    private final ExactResponseCacheService exactCacheService;
    private final GuardrailService guardrailService;
    private final AlertEventAsyncService alertEventAsyncService;
    private final ProxyObservability observability;
    private final RealtimeMetricsService realtimeMetricsService;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    private final AtomicInteger activeSseStreams = new AtomicInteger(0);

    public ChatProxyService(UsageLedger ledger,
            UpstreamAdapter upstream,
            ConfigCacheService configCacheService,
            ModelRouterService modelRouterService,
            RateLimitService rateLimitService,
            ChannelCircuitBreaker circuitBreaker,
            ExactResponseCacheService exactCacheService,
            GuardrailService guardrailService,
            AlertEventAsyncService alertEventAsyncService,
            ProxyObservability observability,
            RealtimeMetricsService realtimeMetricsService,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.ledger = ledger;
        this.upstream = upstream;
        this.configCacheService = configCacheService;
        this.modelRouterService = modelRouterService;
        this.rateLimitService = rateLimitService;
        this.circuitBreaker = circuitBreaker;
        this.exactCacheService = exactCacheService;
        this.guardrailService = guardrailService;
        this.alertEventAsyncService = alertEventAsyncService;
        this.observability = observability;
        this.realtimeMetricsService = realtimeMetricsService;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;

        Gauge.builder("prismgate.proxy.sse.active", activeSseStreams, AtomicInteger::get)
                .description("当前活跃的 SSE 流式代理连接数")
                .register(meterRegistry);
    }

    /**
     * 代理处理 /v1/chat/completions（全链路 100% 非阻塞）。
     */
    public Mono<Void> proxyChatCompletions(ServerWebExchange exchange, byte[] rawBody) {
        Tenant tenant = GatewayExchangeAttributes.getTenant(exchange);

        ObjectNode requestJson;
        try {
            JsonNode parsed = objectMapper.readTree(rawBody);
            if (parsed == null || !parsed.isObject()) {
                return writeGatewayError(exchange, tenant, null, null, false, false,
                        HttpStatus.BAD_REQUEST, "invalid_request_error", "invalid_json",
                        "请求体必须为合法的 JSON 对象");
            }
            requestJson = (ObjectNode) parsed;
        } catch (Exception ex) {
            return writeGatewayError(exchange, tenant, null, null, false, false,
                    HttpStatus.BAD_REQUEST, "invalid_request_error", "malformed_json",
                    "无法解析请求 JSON");
        }

        String logicalModel = requestJson.path("model").asText("").trim();
        boolean isStream = requestJson.path("stream").asBoolean(false);
        if (logicalModel.isEmpty()) {
            return writeGatewayError(exchange, tenant, null, null, isStream, false,
                    HttpStatus.BAD_REQUEST, "invalid_request_error", "missing_model",
                    "请求参数 model 不能为空");
        }

        // 1. 前置安全与 PII 自动脱敏护栏
        GuardrailService.GuardrailResult guardrail = guardrailService.inspectAndSanitize(requestJson);
        if (guardrail.blocked()) {
            String requestId = GatewayExchangeAttributes.getRequestId(exchange);
            alertEventAsyncService.emitAsync(
                    "GUARDRAIL_BLOCK",
                    "WARN",
                    null,
                    tenant != null ? tenant.id() : null,
                    requestId,
                    "请求触发安全护栏违禁词拦截: keyword=" + guardrail.matchedKeyword(),
                    "{\"keyword\":\"" + guardrail.matchedKeyword() + "\",\"model\":\"" + logicalModel + "\"}"
            );
            return writeGatewayError(exchange, tenant, logicalModel, null, isStream, false,
                    HttpStatus.BAD_REQUEST, "guardrail_error", "guardrail_blocked",
                    "请求内容触发安全合规护栏拦截，已拒绝转发");
        }
        if (guardrail.piiRedacted()) {
            exchange.getResponse().getHeaders().set(GatewayExchangeAttributes.HEADER_PII_REDACTED, "true");
        }

        int estimatedPromptTokens = estimatePromptTokens(requestJson);
        JsonNode maximum = requestJson.has("max_completion_tokens") ? requestJson.get("max_completion_tokens") : requestJson.get("max_tokens");
        JsonNode count = requestJson.path("n");
        if ((maximum != null && !maximum.isNull() && (!maximum.isInt() || maximum.asInt() <= 0 || maximum.asInt() > 65536))
                || (!count.isMissingNode() && (!count.isInt() || count.asInt() < 1 || count.asInt() > 128))
                || (requestJson.has("stream") && !requestJson.get("stream").isBoolean())
                || logicalModel.length() > 128) {
            return writeGatewayError(exchange, tenant, null, null, isStream, false,
                    HttpStatus.BAD_REQUEST, "invalid_request_error", "invalid_parameters",
                    "请检查 model、stream、n 和输出长度");
        }
        int maxTokens = (maximum == null || maximum.isNull() ? 512 : maximum.asInt()) * count.asInt(1);
        int reservedTokens = rateLimitService.estimateReservedTokens(estimatedPromptTokens, maxTokens);

        // 2. Redis + Lua 原子限流预占（RPM 滑动窗口 + TPM 令牌桶）
        RateLimitPolicy policy = tenant != null
                ? configCacheService.matchRateLimitPolicy(tenant.id(), logicalModel).orElse(null)
                : null;
        String requestId = GatewayExchangeAttributes.getRequestId(exchange);

        if (policy == null) {
            return writeGatewayError(exchange, tenant, logicalModel, null, isStream, false,
                    HttpStatus.SERVICE_UNAVAILABLE, "gateway_error", "missing_policy", "限流策略未就绪");
        }
        return rateLimitService.tryReserve(tenant != null ? tenant.id() : 0L, requestId, policy, reservedTokens)
                .flatMap(reservation -> {
                    if (!reservation.allowed()) {
                        return writeRateLimitRejected(exchange, tenant, logicalModel, isStream, reservation);
                    }
                    if (reservation.remainingRpm() >= 0) {
                        exchange.getResponse().getHeaders().set(
                                GatewayExchangeAttributes.HEADER_REMAINING_RPM, String.valueOf(reservation.remainingRpm()));
                    }
                    if (reservation.remainingTpm() >= 0) {
                        exchange.getResponse().getHeaders().set(
                                GatewayExchangeAttributes.HEADER_REMAINING_TPM, String.valueOf(reservation.remainingTpm()));
                    }

                    // 幂等 TPM 结算闭包：保证无论完成、异常、取消或缓存命中均精确结算一次
                    AtomicBoolean settled = new AtomicBoolean(false);
                    IntConsumer settleOnce = actualTokens -> {
                        if (settled.compareAndSet(false, true)) {
                            rateLimitService.settleTpm(reservation, actualTokens).subscribe();
                        }
                    };

                    return resolveAndDispatch(
                            exchange, tenant, logicalModel, requestJson, isStream, estimatedPromptTokens, settleOnce)
                            .doFinally(signal -> settleOnce.accept(0));
                });
    }

    private Mono<Void> resolveAndDispatch(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            ObjectNode requestJson,
            boolean isStream,
            int estimatedPromptTokens,
            IntConsumer settleOnce
    ) {
        return modelRouterService.resolveCandidates(logicalModel)
                .flatMap(candidates -> {
                    if (candidates.isEmpty()) {
                        settleOnce.accept(0);
                        return writeGatewayError(exchange, tenant, logicalModel, null, isStream, false,
                                HttpStatus.NOT_FOUND, "invalid_request_error", "model_not_found",
                                "未找到模型 [" + logicalModel + "] 的可用路由配置");
                    }

                    ModelRoute primaryRoute = candidates.getFirst().route();
                    boolean cacheEligible = exactCacheService.isEligible(primaryRoute, requestJson);

                    if (!cacheEligible) {
                        return dispatchWithFallback(
                                exchange, tenant, logicalModel, requestJson, isStream,
                                estimatedPromptTokens, candidates, null, 0, settleOnce);
                    }

                    String cacheKey = exactCacheService.buildCacheKey(tenant.id(), primaryRoute,
                            candidates.getFirst().provider().updatedAt(), requestJson);
                    return exactCacheService.get(cacheKey)
                            .map(Optional::of)
                            .defaultIfEmpty(Optional.empty())
                            .flatMap(optCached -> {
                                if (optCached.isPresent()) {
                                    // 缓存命中：全额退还 TPM，毫秒级直接回放响应
                                    settleOnce.accept(0);
                                    return serveFromExactCache(
                                            exchange, tenant, logicalModel, isStream, optCached.get());
                                }
                                exactCacheService.recordMiss();
                                exchange.getResponse().getHeaders().set(GatewayExchangeAttributes.HEADER_CACHE, "MISS");
                                return dispatchWithFallback(
                                        exchange, tenant, logicalModel, requestJson, isStream,
                                        estimatedPromptTokens, candidates, cacheKey, primaryRoute.cacheTtlSec(), settleOnce);
                            });
                });
    }

    /**
     * 精确响应缓存命中直出（支持流式 SSE 帧回放与非流式 JSON 直出）。
     */
    private Mono<Void> serveFromExactCache(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            boolean isStream,
            ExactResponseCacheService.CachedCompletion cached
    ) {
        ServerHttpResponse response = exchange.getResponse();
        long startNanos = GatewayExchangeAttributes.getStartNanos(exchange);
        long ttftMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        String upstreamModel = cached.upstreamModel() != null ? cached.upstreamModel() : logicalModel;

        response.setStatusCode(HttpStatus.OK);
        response.getHeaders().set(GatewayExchangeAttributes.HEADER_CACHE, "HIT");
        response.getHeaders().set(GatewayExchangeAttributes.HEADER_PROVIDER, "exact-cache");
        response.getHeaders().set(GatewayExchangeAttributes.HEADER_UPSTREAM_MODEL, upstreamModel);

        if (isStream) {
            response.getHeaders().setContentType(TEXT_EVENT_STREAM_UTF8);
            response.getHeaders().setCacheControl("no-cache, no-transform");
            response.getHeaders().set("X-Accel-Buffering", "no");

            List<String> frames = exactCacheService.buildReplaySseFrames(cached);
            Flux<DataBuffer> replayFlux = Flux.fromIterable(frames)
                    .map(frame -> response.bufferFactory().wrap(frame.getBytes(StandardCharsets.UTF_8)))
                    .doFinally(sig -> {
                        long totalMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                        observability.recordProxyMetrics(logicalModel, "exact-cache", true, 200, FinishReason.COMPLETE, totalMs);
                        observability.enqueueCacheHitAudit(exchange, tenant, logicalModel, upstreamModel, true, ttftMs, totalMs, cached.toTokenUsage());
                    });
            return response.writeAndFlushWith(replayFlux.map(Mono::just));
        }

        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        byte[] jsonBytes = cached.rawJsonBody() != null
                ? cached.rawJsonBody().getBytes(StandardCharsets.UTF_8)
                : "{}".getBytes(StandardCharsets.UTF_8);
        long totalMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        observability.recordProxyMetrics(logicalModel, "exact-cache", false, 200, FinishReason.COMPLETE, totalMs);
        observability.enqueueCacheHitAudit(exchange, tenant, logicalModel, upstreamModel, false, ttftMs, totalMs, cached.toTokenUsage());
        return response.writeWith(Mono.just(response.bufferFactory().wrap(jsonBytes)));
    }

    /**
     * 按有序候选渠道链执行 Pre-TTFT 熔断过滤与透明降级切换。
     */
    private Mono<Void> dispatchWithFallback(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            ObjectNode requestJson,
            boolean isStream,
            int estimatedPromptTokens,
            List<ModelRouterService.ResolvedRoute> candidates,
            String cacheKey,
            int cacheTtlSec,
            IntConsumer settleOnce
    ) {
        int output = requestJson.path("max_completion_tokens").asInt(requestJson.path("max_tokens").asInt(512))
                * requestJson.path("n").asInt(1);
        var estimated = new TokenUsage(estimatedPromptTokens, output, estimatedPromptTokens + output);
        var hold = candidates.stream().map(c -> estimated.calculateCostUsd(c.route().inputPricePer1k(), c.route().outputPricePer1k()))
                .max(BigDecimal::compareTo).orElseThrow();
        int limit = configCacheService.matchRateLimitPolicy(tenant.id(), logicalModel)
                .map(RateLimitPolicy::maxConcurrentStreams).orElse(0);
        return Mono.usingWhen(ledger.reserve(GatewayExchangeAttributes.getRequestId(exchange), tenant.id(), isStream, limit, hold),
                charge -> {
                    exchange.getAttributes().put(UsageLedger.Charge.class.getName(), charge);
                    return tryCandidateAt(exchange, tenant, logicalModel, requestJson, isStream,
                            estimatedPromptTokens, candidates, 0, false, null, cacheKey, cacheTtlSec, settleOnce)
                            .timeout(Duration.ofMinutes(10));
                }, charge -> {
                    settleOnce.accept(charge.usage().totalTokens());
                    return ledger.settle(charge);
                });
    }

    private Mono<Void> tryCandidateAt(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            ObjectNode requestJson,
            boolean isStream,
            int estimatedPromptTokens,
            List<ModelRouterService.ResolvedRoute> candidates,
            int index,
            boolean fallbackTriggered,
            Throwable lastError,
            String cacheKey,
            int cacheTtlSec,
            IntConsumer settleOnce
    ) {
        if (index >= candidates.size()) {
            settleOnce.accept(0);
            String reason = "所有上游候选渠道均不可用或已熔断";
            ModelRouterService.ResolvedRoute lastRoute = candidates.getLast();
            if (lastError instanceof PreTtftFailureException pre && pre.httpStatus() >= 400) {
                HttpStatus status = HttpStatus.resolve(pre.httpStatus());
                return writeGatewayError(exchange, tenant, logicalModel, lastRoute, isStream, fallbackTriggered,
                        status != null ? status : HttpStatus.BAD_GATEWAY,
                        "upstream_error", "all_channels_failed", reason);
            }
            return writeGatewayError(exchange, tenant, logicalModel, lastRoute, isStream, fallbackTriggered,
                    HttpStatus.SERVICE_UNAVAILABLE, "upstream_unavailable", "all_channels_unavailable", reason);
        }

        ModelRouterService.ResolvedRoute candidate = candidates.get(index);
        String providerCode = candidate.provider().providerCode();

        // 检查渠道熔断器：若处于 OPEN 状态则直接跳过并自动切换下一候选渠道（同时标记 fallback=true）
        var charge = exchange.<UsageLedger.Charge>getRequiredAttribute(UsageLedger.Charge.class.getName());
        long started = System.nanoTime();
        if (!circuitBreaker.tryAcquirePermission(providerCode)) {
            charge.attempt(providerCode, "OPEN", started);
            log.debug("跳过处于熔断 OPEN 态的上游渠道: provider={}, logicalModel={}", providerCode, logicalModel);
            return tryCandidateAt(
                    exchange, tenant, logicalModel, requestJson, isStream,
                    estimatedPromptTokens, candidates, index + 1, true,
                    new PreTtftFailureException(503, "渠道 [" + providerCode + "] 处于熔断 OPEN 状态"),
                    cacheKey, cacheTtlSec, settleOnce);
        }

        boolean isFallback = fallbackTriggered || index > 0;
        Mono<Void> attempt = Mono.defer(() -> isStream
                ? attemptStreamCandidate(exchange, tenant, logicalModel, requestJson, estimatedPromptTokens,
                candidate, isFallback, cacheKey, cacheTtlSec, settleOnce)
                : attemptNonStreamCandidate(exchange, tenant, logicalModel, requestJson,
                candidate, isFallback, cacheKey, cacheTtlSec, settleOnce));

        return attempt.doOnSuccess(ignored -> charge.attempt(providerCode,
                        String.valueOf(exchange.getResponse().getStatusCode()), started))
                .doOnError(e -> charge.attempt(providerCode, e instanceof PreTtftFailureException pre
                        ? "PRE_" + pre.httpStatus() : "INTERRUPTED", started))
                .doOnCancel(() -> charge.attempt(providerCode, "CANCELLED", started))
                .doFinally(signal -> circuitBreaker.releaseProbe(providerCode)).onErrorResume(PreTtftFailureException.class, preErr -> {
            // 关键流式协议边界：仅在尚未向客户端输出任何字节（response 未提交）时允许无缝切换下一渠道！
            if (exchange.getResponse().isCommitted()) {
                log.warn("响应已提交后捕获异常，锁定透传绝不重发 [requestId={}, provider={}]: {}",
                        GatewayExchangeAttributes.getRequestId(exchange), providerCode, preErr.getMessage());
                settleOnce.accept(0);
                return Mono.empty();
            }
            log.warn("Pre-TTFT 失败触发无感降级切换 [requestId={}, failedProvider={}, nextIdx={}, reason={}]",
                    GatewayExchangeAttributes.getRequestId(exchange), providerCode, index + 1, preErr.getMessage());
            return tryCandidateAt(
                    exchange, tenant, logicalModel, requestJson, isStream,
                    estimatedPromptTokens, candidates, index + 1, true, preErr, cacheKey, cacheTtlSec, settleOnce);
        });
    }

    /**
     * 单个候选渠道的流式 Pre-TTFT 探测与锁定透传。
     */
    private Mono<Void> attemptStreamCandidate(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            ObjectNode originalJson,
            int estimatedPromptTokens,
            ModelRouterService.ResolvedRoute resolved,
            boolean isFallback,
            String cacheKey,
            int cacheTtlSec,
            IntConsumer settleOnce
    ) {
        ModelRoute route = resolved.route();
        UpstreamProvider provider = resolved.provider();
        String providerCode = provider.providerCode();
        String requestId = GatewayExchangeAttributes.getRequestId(exchange);

        byte[] upstreamBodyBytes = upstream.buildUpstreamRequestBody(originalJson, route, true);
        if (upstreamBodyBytes == null) {
            return Mono.error(new PreTtftFailureException(500, "序列化上游请求体失败"));
        }

        Duration ttftTimeout = Duration.ofMillis(route.effectiveTtftTimeoutMs());
        Duration readTimeout = Duration.ofMillis(Math.max(1000, provider.readTimeoutMs()));

        WebClient.RequestHeadersSpec<?> requestSpec = upstream.buildUpstreamRequest(exchange, provider, upstreamBodyBytes, true);

        long startNanos = GatewayExchangeAttributes.getStartNanos(exchange);
        boolean captureForCache = cacheKey != null && cacheTtlSec > 0;
        SseUsageTap usageTap = new SseUsageTap(objectMapper, estimatedPromptTokens, captureForCache);
        AtomicLong ttftMsHolder = new AtomicLong(-1L);
        AtomicReference<Throwable> streamErrorRef = new AtomicReference<>();
        AtomicBoolean audited = new AtomicBoolean(false);

        Flux<DataBuffer> upstreamDataFlux = requestSpec.exchangeToFlux(clientResponse -> {
                    HttpStatusCode status = clientResponse.statusCode();
                    if (isRetryableUpstreamStatus(status)) {
                        return clientResponse.bodyToMono(String.class)
                                .defaultIfEmpty("Upstream HTTP " + status.value())
                                .flatMapMany(errBody -> {
                                    circuitBreaker.recordFailure(providerCode, requestId, "HTTP " + status.value());
                                    return Flux.error(new PreTtftFailureException(status.value(),
                                            "上游 [" + providerCode + "] 返回 HTTP " + status.value()));
                                });
                    }
                    if (status.is4xxClientError()) {
                        return clientResponse.bodyToMono(byte[].class)
                                .defaultIfEmpty(new byte[0])
                                .flatMapMany(errBytes -> Flux.error(new UpstreamClientErrorException(
                                        status, clientResponse.headers().contentType().orElse(MediaType.APPLICATION_JSON), errBytes)));
                    }
                    if (!status.is2xxSuccessful()) return Flux.error(new IllegalStateException("Unexpected upstream status"));
                    return FirstOutputGate.apply(clientResponse.bodyToFlux(DataBuffer.class), objectMapper);
                })
                // 核心双阶段超时：首帧采用 Pre-TTFT 超时，首帧到达后自动切换为流式读超时
                .timeout(Mono.delay(ttftTimeout), item -> Mono.delay(readTimeout));

        return PreTtftStreamSplitter.awaitFirstChunk(upstreamDataFlux)
                .switchIfEmpty(Mono.defer(() -> {
                    circuitBreaker.recordFailure(providerCode, requestId, "上游返回空流");
                    return Mono.error(new PreTtftFailureException(502, "上游 [" + providerCode + "] 返回空流"));
                }))
                .onErrorResume(err -> {
                    if (err instanceof UpstreamClientErrorException clientErr) {
                        settleOnce.accept(0);
                        return writeClientErrorPassThrough(exchange, tenant, logicalModel, true, resolved, isFallback, clientErr)
                                .then(Mono.empty());
                    }
                    if (err instanceof PreTtftFailureException pre) {
                        return Mono.error(pre);
                    }
                    String failMsg = err instanceof TimeoutException
                            ? "Pre-TTFT 超时 (" + ttftTimeout.toMillis() + "ms)"
                            : (err.getMessage() != null ? err.getMessage() : "上游流初始化失败");
                    circuitBreaker.recordFailure(providerCode, requestId, failMsg);
                    return Mono.error(new PreTtftFailureException(504, failMsg));
                })
                .flatMap(fullFlux -> {
                    // 边界 2：第一帧有效数据已到达！立即上报渠道成功并锁定为纯流式透传模式（绝不再重发）
                    exchange.<UsageLedger.Charge>getRequiredAttribute(UsageLedger.Charge.class.getName()).track(route, usageTap::resolveFinalUsage);
                    circuitBreaker.recordSuccess(providerCode);
                    long ttft = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                    if (ttftMsHolder.compareAndSet(-1L, ttft)) {
                        observability.recordTtftMetric(logicalModel, providerCode, ttft);
                    }

                    ServerHttpResponse response = exchange.getResponse();
                    response.setStatusCode(HttpStatus.OK);
                    response.getHeaders().setContentType(TEXT_EVENT_STREAM_UTF8);
                    response.getHeaders().setCacheControl("no-cache, no-transform");
                    response.getHeaders().set("X-Accel-Buffering", "no");
                    response.getHeaders().set(GatewayExchangeAttributes.HEADER_PROVIDER, providerCode);
                    response.getHeaders().set(GatewayExchangeAttributes.HEADER_UPSTREAM_MODEL, route.upstreamModel());
                    if (isFallback) {
                        response.getHeaders().set(GatewayExchangeAttributes.HEADER_FALLBACK, "true");
                    }

                    activeSseStreams.incrementAndGet();
                    realtimeMetricsService.incrementActiveStreams();

                    Flux<DataBuffer> tappedFlux = fullFlux
                            .doOnNext(usageTap::inspect)
                            .doOnError(streamErrorRef::set)
                            .doFinally(signalType -> {
                                activeSseStreams.decrementAndGet();
                                realtimeMetricsService.decrementActiveStreams();
                                if (audited.compareAndSet(false, true)) {
                                    long totalLatencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                                    Long ttftMs = ttftMsHolder.get() >= 0 ? ttftMsHolder.get() : null;
                                    TokenUsage usage = usageTap.resolveFinalUsage();
                                    Throwable err = streamErrorRef.get();

                                    FinishReason finishReason;
                                    String errorCode = null;
                                    String errorMessage = null;

                                    if (signalType == SignalType.CANCEL) {
                                        finishReason = FinishReason.CLIENT_CANCELLED;
                                    } else if (signalType == SignalType.ON_ERROR || err != null || !usageTap.complete()) {
                                        finishReason = FinishReason.UPSTREAM_ERROR;
                                        errorCode = "upstream_stream_interrupted";
                                        errorMessage = err != null ? err.getMessage() : "SSE 流式传输中途异常中断";
                                    } else {
                                        finishReason = FinishReason.COMPLETE;
                                    }

                                    // 第二阶段 TPM 多退少补原子结算
                                    settleOnce.accept(usage.totalTokens());

                                    // 若满足缓存条件且正常结束，异步回写精确响应缓存
                                    if (captureForCache && !isFallback && finishReason == FinishReason.COMPLETE && usageTap.cacheable()) {
                                        String fullContent = usageTap.replay();
                                        if (!fullContent.isEmpty()) {
                                            exactCacheService.putAsync(
                                                    cacheKey,
                                                    new ExactResponseCacheService.CachedCompletion(
                                                            logicalModel,
                                                            route.upstreamModel(),
                                                            true,
                                                            fullContent,
                                                            null,
                                                            usage.promptTokens(),
                                                            usage.completionTokens(),
                                                            usage.totalTokens()
                                                    ),
                                                    cacheTtlSec
                                            );
                                        }
                                    }

                                    observability.recordProxyMetrics(logicalModel, providerCode, true, 200, finishReason, totalLatencyMs);
                                    observability.enqueueAudit(exchange, tenant, logicalModel, resolved, true, isFallback, false, 200,
                                            finishReason, ttftMs, totalLatencyMs, usage, errorCode, errorMessage);
                                }
                            });

                    return response.writeAndFlushWith(tappedFlux.map(Mono::just));
                });
    }

    /**
     * 单个候选渠道的非流式代理（同样支持 Pre-TTFT 熔断与无感 Fallback）。
     */
    private Mono<Void> attemptNonStreamCandidate(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            ObjectNode originalJson,
            ModelRouterService.ResolvedRoute resolved,
            boolean isFallback,
            String cacheKey,
            int cacheTtlSec,
            IntConsumer settleOnce
    ) {
        ModelRoute route = resolved.route();
        UpstreamProvider provider = resolved.provider();
        String providerCode = provider.providerCode();
        String requestId = GatewayExchangeAttributes.getRequestId(exchange);

        byte[] upstreamBodyBytes = upstream.buildUpstreamRequestBody(originalJson, route, false);
        if (upstreamBodyBytes == null) {
            return Mono.error(new PreTtftFailureException(500, "序列化上游请求体失败"));
        }

        Duration timeout = Duration.ofMillis(Math.max(route.effectiveTtftTimeoutMs(), provider.readTimeoutMs()));
        WebClient.RequestHeadersSpec<?> requestSpec = upstream.buildUpstreamRequest(exchange, provider, upstreamBodyBytes, false);
        long startNanos = GatewayExchangeAttributes.getStartNanos(exchange);

        return requestSpec.exchangeToMono(clientResponse -> {
                    HttpStatusCode status = clientResponse.statusCode();
                    if (isRetryableUpstreamStatus(status)) {
                        return clientResponse.bodyToMono(String.class)
                                .defaultIfEmpty("Upstream HTTP " + status.value())
                                .flatMap(errBody -> {
                                    circuitBreaker.recordFailure(providerCode, requestId, "HTTP " + status.value());
                                    return Mono.<Void>error(new PreTtftFailureException(status.value(),
                                            "上游 [" + providerCode + "] 返回 HTTP " + status.value()));
                                });
                    }
                    if (status.is4xxClientError()) {
                        return clientResponse.bodyToMono(byte[].class)
                                .defaultIfEmpty(new byte[0])
                                .flatMap(errBytes -> {
                                    settleOnce.accept(0);
                                    return writeClientErrorPassThrough(exchange, tenant, logicalModel, false, resolved, isFallback,
                                            new UpstreamClientErrorException(
                                                    status, clientResponse.headers().contentType().orElse(MediaType.APPLICATION_JSON), errBytes));
                                });
                    }
                    return DataBufferUtils.join(clientResponse.bodyToFlux(DataBuffer.class), 4 * 1024 * 1024)
                            .defaultIfEmpty(exchange.getResponse().bufferFactory().wrap(new byte[0]))
                            .flatMap(joinedBuffer -> {
                                byte[] bodyBytes = new byte[joinedBuffer.readableByteCount()];
                                joinedBuffer.read(bodyBytes);
                                DataBufferUtils.release(joinedBuffer);

                                circuitBreaker.recordSuccess(providerCode);
                                long totalLatencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                                TokenUsage usage = SseUsageTap.usageOrEstimate(objectMapper, bodyBytes, estimatePromptTokens(originalJson));
                                exchange.<UsageLedger.Charge>getRequiredAttribute(UsageLedger.Charge.class.getName()).track(route, () -> usage);
                                settleOnce.accept(usage.totalTokens());

                                if (!isFallback && status.value() == 200 && cacheKey != null && cacheTtlSec > 0 && usage.totalTokens() > 0) {
                                    exactCacheService.putAsync(
                                            cacheKey,
                                            new ExactResponseCacheService.CachedCompletion(
                                                    logicalModel,
                                                    route.upstreamModel(),
                                                    false,
                                                    null,
                                                    new String(bodyBytes, StandardCharsets.UTF_8),
                                                    usage.promptTokens(),
                                                    usage.completionTokens(),
                                                    usage.totalTokens()
                                            ),
                                            cacheTtlSec
                                    );
                                }

                                ServerHttpResponse response = exchange.getResponse();
                                response.setStatusCode(status);
                                response.getHeaders().setContentType(
                                        clientResponse.headers().contentType().orElse(MediaType.APPLICATION_JSON));
                                response.getHeaders().set(GatewayExchangeAttributes.HEADER_PROVIDER, providerCode);
                                response.getHeaders().set(GatewayExchangeAttributes.HEADER_UPSTREAM_MODEL, route.upstreamModel());
                                if (isFallback) {
                                    response.getHeaders().set(GatewayExchangeAttributes.HEADER_FALLBACK, "true");
                                }

                                observability.recordProxyMetrics(logicalModel, providerCode, false, status.value(), FinishReason.COMPLETE, totalLatencyMs);
                                observability.enqueueAudit(exchange, tenant, logicalModel, resolved, false, isFallback, false, status.value(),
                                        FinishReason.COMPLETE, totalLatencyMs, totalLatencyMs, usage, null, null);

                                return response.writeWith(Mono.just(response.bufferFactory().wrap(bodyBytes)));
                            });
                })
                .timeout(timeout)
                .onErrorMap(ex -> !(ex instanceof PreTtftFailureException), ex -> {
                    String msg = ex instanceof TimeoutException ? "非流式上游超时" : ex.getMessage();
                    circuitBreaker.recordFailure(providerCode, requestId, msg);
                    return new PreTtftFailureException(504, "上游 [" + providerCode + "] 请求异常: " + msg);
                });
    }

    private boolean isRetryableUpstreamStatus(HttpStatusCode status) {
        return status.is5xxServerError() || status.value() == HttpStatus.TOO_MANY_REQUESTS.value();
    }

    private Mono<Void> writeClientErrorPassThrough(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            boolean isStream,
            ModelRouterService.ResolvedRoute resolved,
            boolean isFallback,
            UpstreamClientErrorException clientErr
    ) {
        long totalLatencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - GatewayExchangeAttributes.getStartNanos(exchange)));
        int statusCode = clientErr.status().value();
        String rawMsg = clientErr.body().length > 0
                ? new String(clientErr.body(), StandardCharsets.UTF_8)
                : "Upstream HTTP " + statusCode;

        observability.recordProxyMetrics(logicalModel, resolved.provider().providerCode(), isStream, statusCode,
                FinishReason.UPSTREAM_ERROR, totalLatencyMs);
        observability.enqueueAudit(exchange, tenant, logicalModel, resolved, isStream, isFallback, false, statusCode,
                FinishReason.UPSTREAM_ERROR, null, totalLatencyMs, TokenUsage.ZERO,
                "upstream_http_" + statusCode, rawMsg);

        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(clientErr.status());
        response.getHeaders().setContentType(clientErr.contentType());
        response.getHeaders().set(GatewayExchangeAttributes.HEADER_PROVIDER, resolved.provider().providerCode());
        response.getHeaders().set(GatewayExchangeAttributes.HEADER_UPSTREAM_MODEL, resolved.route().upstreamModel());
        if (isFallback) {
            response.getHeaders().set(GatewayExchangeAttributes.HEADER_FALLBACK, "true");
        }
        byte[] payload = clientErr.body().length > 0
                ? clientErr.body()
                : serializeError(rawMsg, "upstream_error", "upstream_http_" + statusCode,
                GatewayExchangeAttributes.getRequestId(exchange));
        return response.writeWith(Mono.just(response.bufferFactory().wrap(payload)));
    }

    private Mono<Void> writeRateLimitRejected(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            boolean isStream,
            RateLimitService.ReserveResult reservation
    ) {
        long totalLatencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - GatewayExchangeAttributes.getStartNanos(exchange)));
        String message = "RPM_EXCEEDED".equals(reservation.reason())
                ? "请求频率超出当前租户 RPM 限流配额，请稍后重试"
                : "Token 消耗速率超出当前租户 TPM 限流配额，请稍后重试";

        observability.recordProxyMetrics(logicalModel, "rate-limiter", isStream, 429, FinishReason.GATEWAY_ERROR, totalLatencyMs);
        observability.enqueueAudit(exchange, tenant, logicalModel, null, isStream, false, false, 429,
                FinishReason.GATEWAY_ERROR, null, totalLatencyMs, TokenUsage.ZERO, reservation.reason(), message);

        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().set(GatewayExchangeAttributes.HEADER_RETRY_AFTER,
                String.valueOf(Math.max(1L, reservation.retryAfterSec())));
        response.getHeaders().set(GatewayExchangeAttributes.HEADER_REMAINING_RPM,
                String.valueOf(Math.max(0L, reservation.remainingRpm())));
        response.getHeaders().set(GatewayExchangeAttributes.HEADER_REMAINING_TPM,
                String.valueOf(Math.max(0L, reservation.remainingTpm())));

        byte[] payload = serializeError(message, "rate_limit_error", reservation.reason(),
                GatewayExchangeAttributes.getRequestId(exchange));
        return response.writeWith(Mono.just(response.bufferFactory().wrap(payload)));
    }

    private Mono<Void> writeGatewayError(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            ModelRouterService.ResolvedRoute resolved,
            boolean isStream,
            boolean isFallback,
            HttpStatus status,
            String errorType,
            String errorCode,
            String message
    ) {
        long totalLatencyMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - GatewayExchangeAttributes.getStartNanos(exchange)));
        String providerCode = resolved != null ? resolved.provider().providerCode() : "none";

        observability.recordProxyMetrics(
                logicalModel,
                providerCode,
                isStream,
                status.value(),
                FinishReason.GATEWAY_ERROR,
                totalLatencyMs);

        observability.enqueueAudit(exchange, tenant, logicalModel, resolved, isStream, isFallback, false, status.value(),
                FinishReason.GATEWAY_ERROR, null, totalLatencyMs, TokenUsage.ZERO, errorCode, message);

        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(status);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);

        byte[] payload = serializeError(message, errorType, errorCode, GatewayExchangeAttributes.getRequestId(exchange));
        return response.writeWith(Mono.just(response.bufferFactory().wrap(payload)));
    }

    private byte[] serializeError(String message, String type, String code, String requestId) {
        try {
            return objectMapper.writeValueAsBytes(ApiErrorResponse.of(message, type, code, requestId));
        } catch (Exception e) {
            return ("{\"error\":{\"message\":\"Gateway Error\",\"type\":\"" + type + "\",\"code\":\"" + code + "\"}}")
                    .getBytes(StandardCharsets.UTF_8);
        }
    }

    private int estimatePromptTokens(ObjectNode requestJson) {
        JsonNode messages = requestJson.get("messages");
        if (messages == null || !messages.isArray()) {
            return 8;
        }
        int totalChars = 0;
        for (JsonNode msg : messages) {
            JsonNode content = msg.get("content");
            if (content != null) {
                totalChars += content.isTextual() ? content.asText("").length() : content.toString().length();
            }
        }
        return Math.max(8, totalChars / 2 + 6);
    }


    /**
     * 首字到达前可触发自动 Fallback 切换的上游异常（建连失败、429/5xx、Pre-TTFT 超时）。
     */
    private static final class PreTtftFailureException extends RuntimeException {
        private final int httpStatus;

        PreTtftFailureException(int httpStatus, String message) {
            super(message);
            this.httpStatus = httpStatus;
        }

        int httpStatus() {
            return httpStatus;
        }
    }

    /**
     * 非 429 的上游 4xx 客户端参数错误，直接透传不触发渠道熔断与降级。
     */
    private static final class UpstreamClientErrorException extends RuntimeException {
        private final HttpStatusCode status;
        private final MediaType contentType;
        private final byte[] body;

        UpstreamClientErrorException(HttpStatusCode status, MediaType contentType, byte[] body) {
            super("Upstream client error " + status.value());
            this.status = status;
            this.contentType = contentType;
            this.body = body != null ? body : new byte[0];
        }

        HttpStatusCode status() {
            return status;
        }

        MediaType contentType() {
            return contentType;
        }

        byte[] body() {
            return body;
        }
    }
}
