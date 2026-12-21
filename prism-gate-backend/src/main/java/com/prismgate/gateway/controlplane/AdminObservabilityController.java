package com.prismgate.gateway.controlplane;

import com.prismgate.gateway.domain.dto.AdminObservabilityDtos.AlertAckResult;
import com.prismgate.gateway.domain.dto.AdminObservabilityDtos.AlertPageResult;
import com.prismgate.gateway.domain.dto.AdminObservabilityDtos.AuditLogDetail;
import com.prismgate.gateway.domain.dto.AdminObservabilityDtos.AuditLogItem;
import com.prismgate.gateway.domain.dto.AdminObservabilityDtos.BillingDetail;
import com.prismgate.gateway.domain.dto.AdminObservabilityDtos.LatencyBreakdown;
import com.prismgate.gateway.domain.dto.AdminObservabilityDtos.MetricsOverviewResponse;
import com.prismgate.gateway.domain.dto.AdminObservabilityDtos.PageResult;
import com.prismgate.gateway.domain.dto.ApiResponse;
import com.prismgate.gateway.domain.entity.GatewayAlertEvent;
import com.prismgate.gateway.domain.entity.ModelRoute;
import com.prismgate.gateway.domain.entity.RequestAuditLog;
import com.prismgate.gateway.domain.entity.Tenant;
import com.prismgate.gateway.domain.entity.UpstreamProvider;
import com.prismgate.gateway.repository.GatewayAlertEventRepository;
import com.prismgate.gateway.repository.ModelRouteRepository;
import com.prismgate.gateway.repository.RequestAuditLogRepository;
import com.prismgate.gateway.repository.TenantRepository;
import com.prismgate.gateway.repository.UpstreamProviderRepository;
import com.prismgate.gateway.service.ChannelCircuitBreaker;
import com.prismgate.gateway.service.ConfigCacheService;
import com.prismgate.gateway.service.RealtimeMetricsService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 阶段 3A 控制面：请求日志检索、告警事件中心、今日总览聚合统计与每 2 秒 SSE 实时监控推送流。
 */
@RestController
@RequestMapping("/api/admin")
public class AdminObservabilityController {

    private static final DateTimeFormatter SPACE_DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Duration SSE_PUSH_INTERVAL = Duration.ofSeconds(2);

    private final RequestAuditLogRepository auditLogRepository;
    private final GatewayAlertEventRepository alertEventRepository;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final TenantRepository tenantRepository;
    private final UpstreamProviderRepository providerRepository;
    private final ModelRouteRepository modelRouteRepository;
    private final ChannelCircuitBreaker circuitBreaker;
    private final ConfigCacheService configCacheService;
    private final RealtimeMetricsService realtimeMetricsService;
    private final Scheduler jdbcScheduler;

    public AdminObservabilityController(org.springframework.jdbc.core.JdbcTemplate jdbc,
            RequestAuditLogRepository auditLogRepository,
            GatewayAlertEventRepository alertEventRepository,
            TenantRepository tenantRepository,
            UpstreamProviderRepository providerRepository,
            ModelRouteRepository modelRouteRepository,
            ChannelCircuitBreaker circuitBreaker,
            ConfigCacheService configCacheService,
            RealtimeMetricsService realtimeMetricsService,
            @Qualifier("jdbcScheduler") Scheduler jdbcScheduler
    ) {
        this.auditLogRepository = auditLogRepository;
        this.alertEventRepository = alertEventRepository;
        this.jdbc = jdbc;
        this.tenantRepository = tenantRepository;
        this.providerRepository = providerRepository;
        this.modelRouteRepository = modelRouteRepository;
        this.circuitBreaker = circuitBreaker;
        this.configCacheService = configCacheService;
        this.realtimeMetricsService = realtimeMetricsService;
        this.jdbcScheduler = jdbcScheduler;
    }

    /**
     * 分页筛选请求审计日志。
     * 支持 traceId、tenantName、channelId（或 providerCode）、model、statusCode、isFallback、isCacheHit 与时间区间筛选。
     */
    @GetMapping("/logs")
    public Mono<ApiResponse<PageResult<AuditLogItem>>> listLogs(
            @RequestParam(required = false) String traceId,
            @RequestParam(required = false) String tenantName,
            @RequestParam(required = false) String channelId,
            @RequestParam(required = false) String providerCode,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) Integer statusCode,
            @RequestParam(required = false) Boolean isFallback,
            @RequestParam(required = false) Boolean isCacheHit,
            @RequestParam(required = false) String startTime,
            @RequestParam(required = false) String endTime,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, 200));
        int offset = (safePage - 1) * safeSize;

        LocalDateTime parsedStart = parseDateTimeParam("startTime", startTime);
        LocalDateTime parsedEnd = parseDateTimeParam("endTime", endTime);

        return Mono.fromCallable(() -> {
                    Map<Long, String> tenantNameById = new HashMap<>();
                    for (Tenant t : tenantRepository.findAll()) {
                        tenantNameById.put(t.id(), t.tenantName());
                    }

                    Map<String, Long> channelIdByCode = new HashMap<>();
                    Map<Long, String> codeByChannelId = new HashMap<>();
                    for (UpstreamProvider p : providerRepository.findAll()) {
                        channelIdByCode.put(p.providerCode(), p.id());
                        codeByChannelId.put(p.id(), p.providerCode());
                    }

                    String effectiveProviderCode = resolveProviderFilter(channelId, providerCode, codeByChannelId);
                    if ("__UNMATCHED_CHANNEL__".equals(effectiveProviderCode)) {
                        return PageResult.<AuditLogItem>of(safePage, safeSize, 0L, List.of());
                    }

                    List<RequestAuditLog> rows = auditLogRepository.search(
                            traceId,
                            tenantName,
                            effectiveProviderCode,
                            model,
                            statusCode,
                            isFallback,
                            isCacheHit,
                            parsedStart,
                            parsedEnd,
                            safeSize,
                            offset
                    );
                    long total = auditLogRepository.countSearch(
                            traceId,
                            tenantName,
                            effectiveProviderCode,
                            model,
                            statusCode,
                            isFallback,
                            isCacheHit,
                            parsedStart,
                            parsedEnd
                    );

                    List<AuditLogItem> items = rows.stream()
                            .map(row -> toAuditLogItem(row, tenantNameById, channelIdByCode))
                            .toList();
                    return PageResult.of(safePage, safeSize, total, items);
                })
                .subscribeOn(jdbcScheduler)
                .map(ApiResponse::ok);
    }

    /**
     * 按 traceId（兼容 requestId）查询单次请求的完整耗时拆解与账单明细。
     */
    @GetMapping("/logs/{traceId}")
    public Mono<ApiResponse<AuditLogDetail>> getLogDetail(@PathVariable String traceId) {
        return Mono.fromCallable(() -> {
                    RequestAuditLog log = auditLogRepository.findByTraceIdOrRequestId(traceId)
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到对应的请求日志: traceId=" + traceId));

                    String tenantName = log.tenantCode();
                    if (log.tenantId() != null) {
                        tenantName = tenantRepository.findById(log.tenantId())
                                .map(Tenant::tenantName)
                                .orElse(log.tenantCode());
                    }

                    Long resolvedChannelId = null;
                    if (log.resolvedProviderCode() != null && !log.resolvedProviderCode().isBlank()) {
                        resolvedChannelId = providerRepository.findByCode(log.resolvedProviderCode())
                                .map(UpstreamProvider::id)
                                .orElse(null);
                    }

                    BigDecimal inputPricePer1k = BigDecimal.ZERO;
                    BigDecimal outputPricePer1k = BigDecimal.ZERO;
                    var prices = jdbc.queryForList("SELECT input_price,output_price,attempts FROM pg_usage_ledger WHERE request_id=? AND state='SETTLED' AND input_price IS NOT NULL", log.requestId());
                    if (!prices.isEmpty()) {
                        inputPricePer1k = (BigDecimal) prices.getFirst().get("input_price");
                        outputPricePer1k = (BigDecimal) prices.getFirst().get("output_price");
                    } else if (log.requestedModel() != null) {
                        List<ModelRoute> routes = modelRouteRepository.findEnabledByLogicalModel(log.requestedModel());
                        ModelRoute matched = null;
                        if (resolvedChannelId != null) {
                            Long targetId = resolvedChannelId;
                            matched = routes.stream()
                                    .filter(r -> targetId.equals(r.providerId()))
                                    .findFirst()
                                    .orElse(null);
                        }
                        if (matched == null && !routes.isEmpty()) {
                            matched = routes.getFirst();
                        }
                        if (matched != null) {
                            inputPricePer1k = matched.inputPricePer1k();
                            outputPricePer1k = matched.outputPricePer1k();
                        }
                    }

                    long genMs = (log.ttftMs() != null && log.totalLatencyMs() > log.ttftMs())
                            ? (log.totalLatencyMs() - log.ttftMs())
                            : 0L;
                    double tpotMs = computeTpotMs(log.ttftMs(), log.totalLatencyMs(), log.completionTokens());

                    BigDecimal cacheSavedUsd = BigDecimal.ZERO;
                    if (log.cacheHit() && log.totalTokens() > 0) {
                        if (inputPricePer1k.compareTo(BigDecimal.ZERO) > 0 || outputPricePer1k.compareTo(BigDecimal.ZERO) > 0) {
                            BigDecimal promptCost = BigDecimal.valueOf(log.promptTokens())
                                    .multiply(inputPricePer1k)
                                    .divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP);
                            BigDecimal completionCost = BigDecimal.valueOf(log.completionTokens())
                                    .multiply(outputPricePer1k)
                                    .divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP);
                            cacheSavedUsd = promptCost.add(completionCost);
                        } else {
                            cacheSavedUsd = BigDecimal.valueOf(log.totalTokens())
                                    .multiply(BigDecimal.valueOf(0.0005))
                                    .divide(BigDecimal.valueOf(1000), 6, RoundingMode.HALF_UP);
                        }
                    }

                    return new AuditLogDetail(
                            log.id(),
                            log.requestId(),
                            log.traceId(),
                            log.tenantId(),
                            log.tenantCode(),
                            tenantName,
                            log.apiKeyPrefix(),
                            log.requestedModel(),
                            resolvedChannelId,
                            log.resolvedProviderCode(),
                            log.upstreamModel(),
                            log.stream(),
                            log.fallback(),
                            log.cacheHit(),
                            log.httpStatus(),
                            log.finishReason(),
                            log.errorCode(),
                            log.errorMessage(),
                            log.clientIp(),
                            log.createdAt(),
                            new LatencyBreakdown(log.ttftMs(), genMs, log.totalLatencyMs(), tpotMs),
                            prices.isEmpty() || prices.getFirst().get("attempts") == null ? null :
                                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(prices.getFirst().get("attempts").toString()),
                            new BillingDetail(
                                    log.promptTokens(),
                                    log.completionTokens(),
                                    log.totalTokens(),
                                    inputPricePer1k,
                                    outputPricePer1k,
                                    log.estimatedCostUsd() != null ? log.estimatedCostUsd() : BigDecimal.ZERO,
                                    cacheSavedUsd
                            )
                    );
                })
                .subscribeOn(jdbcScheduler)
                .map(ApiResponse::ok);
    }

    /**
     * 查询系统告警事件列表（熔断器状态跃迁、安全护栏拦截等），支持按确认状态与类型筛选。
     */
    @GetMapping("/alerts")
    public Mono<ApiResponse<AlertPageResult>> listAlerts(
            @RequestParam(required = false) Boolean acknowledged,
            @RequestParam(required = false) String eventType,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size
    ) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, 200));
        int offset = (safePage - 1) * safeSize;

        return Mono.fromCallable(() -> {
                    List<GatewayAlertEvent> items = alertEventRepository.findFiltered(acknowledged, eventType, safeSize, offset);
                    long total = alertEventRepository.countFiltered(acknowledged, eventType);
                    long unacknowledgedCount = alertEventRepository.countFiltered(false, null);
                    long totalPages = (total + safeSize - 1) / safeSize;
                    return new AlertPageResult(safePage, safeSize, total, totalPages, unacknowledgedCount, items);
                })
                .subscribeOn(jdbcScheduler)
                .map(ApiResponse::ok);
    }

    /**
     * 一键确认指定系统告警事件。
     */
    @PostMapping("/alerts/{id}/ack")
    public Mono<ApiResponse<AlertAckResult>> acknowledgeAlert(@PathVariable Long id) {
        return Mono.fromCallable(() -> {
                    int updated = alertEventRepository.acknowledge(id);
                    if (updated == 0) {
                        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "告警事件不存在: id=" + id);
                    }
                    return new AlertAckResult(id, true, Instant.now());
                })
                .subscribeOn(jdbcScheduler)
                .map(result -> ApiResponse.ok("告警已确认", result));
    }

    /**
     * 今日总览统计：总请求数、成功率、缓存命中率、回退率、总 Token 用量、缓存节省费用估算、Top 租户排行与近 15 分钟趋势。
     */
    @GetMapping("/metrics/overview")
    public Mono<ApiResponse<MetricsOverviewResponse>> metricsOverview() {
        return Mono.fromCallable(() -> {
                    RequestAuditLogRepository.TodayMetricsSummary today = auditLogRepository.queryTodaySummary();
                    List<RequestAuditLogRepository.TenantCostRank> topTenants = auditLogRepository.queryTopTenantCosts(10);
                    List<RequestAuditLogRepository.MinuteTrendPoint> trend15m = auditLogRepository.queryLast15MinTrend();
                    long unackedAlerts = alertEventRepository.countFiltered(false, null);

                    long total = today.totalRequests();
                    double successRate = total > 0 ? round4((double) today.successRequests() / total) : 0.0;
                    double cacheHitRate = total > 0 ? round4((double) today.cacheHits() / total) : 0.0;
                    double fallbackRate = total > 0 ? round4((double) today.fallbacks() / total) : 0.0;

                    RealtimeMetricsService.RealtimeSnapshot rt = realtimeMetricsService.captureSnapshot(collectAllBreakerSnapshots());

                    return new MetricsOverviewResponse(
                            Instant.now(),
                            total,
                            today.successRequests(),
                            successRate,
                            cacheHitRate,
                            fallbackRate,
                            today.totalTokens(),
                            today.totalCostUsd() != null ? today.totalCostUsd() : BigDecimal.ZERO,
                            today.estimatedSavedUsd() != null ? today.estimatedSavedUsd() : BigDecimal.ZERO,
                            rt.qps(),
                            rt.activeSseStreams(),
                            unackedAlerts,
                            configCacheService.getCachedProviderCount(),
                            configCacheService.getCachedTenantCount(),
                            configCacheService.getCachedLogicalModelCount(),
                            topTenants,
                            trend15m
                    );
                })
                .subscribeOn(jdbcScheduler)
                .map(ApiResponse::ok);
    }

    /**
     * 实时监控 SSE 推送流（每 2 秒推送一帧全内存监控快照 JSON，零数据库阻塞）。
     */
    @GetMapping(value = "/metrics/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public synchronized Flux<ServerSentEvent<RealtimeMetricsService.RealtimeSnapshot>> streamMetrics() {
        if (sharedStream != null) return sharedStream;
        sharedStream = Flux.interval(Duration.ZERO, SSE_PUSH_INTERVAL)
                .map(tick -> {
                    RealtimeMetricsService.RealtimeSnapshot snapshot =
                            realtimeMetricsService.captureSnapshot(collectAllBreakerSnapshots());
                    return ServerSentEvent.<RealtimeMetricsService.RealtimeSnapshot>builder()
                            .id(String.valueOf(tick + 1))
                            .event("metrics")
                            .data(snapshot)
                            .build();
                }).replay(1).refCount(1);
        return sharedStream;
    }

    private Flux<ServerSentEvent<RealtimeMetricsService.RealtimeSnapshot>> sharedStream;

    /**
     * 仅从内存缓存与熔断器状态表收集所有渠道快照（绝对非阻塞）。
     */
    private List<ChannelCircuitBreaker.BreakerSnapshot> collectAllBreakerSnapshots() {
        Map<String, ChannelCircuitBreaker.BreakerSnapshot> merged = new LinkedHashMap<>();
        for (UpstreamProvider provider : configCacheService.getCachedProviders()) {
            merged.put(provider.providerCode(), circuitBreaker.getSnapshot(provider.providerCode()));
        }
        for (ChannelCircuitBreaker.BreakerSnapshot bs : circuitBreaker.getAllSnapshots()) {
            merged.putIfAbsent(bs.providerCode(), bs);
        }
        return new ArrayList<>(merged.values());
    }

    private String resolveProviderFilter(String channelId, String providerCode, Map<Long, String> codeByChannelId) {
        if (providerCode != null && !providerCode.isBlank()) {
            return providerCode.trim();
        }
        if (channelId == null || channelId.isBlank()) {
            return null;
        }
        String trimmed = channelId.trim();
        try {
            long id = Long.parseLong(trimmed);
            String resolved = codeByChannelId.get(id);
            return resolved != null ? resolved : "__UNMATCHED_CHANNEL__";
        } catch (NumberFormatException ignored) {
            return trimmed;
        }
    }

    private AuditLogItem toAuditLogItem(
            RequestAuditLog log,
            Map<Long, String> tenantNameById,
            Map<String, Long> channelIdByCode
    ) {
        String tenantName = log.tenantId() != null
                ? tenantNameById.getOrDefault(log.tenantId(), log.tenantCode())
                : log.tenantCode();
        Long channelId = log.resolvedProviderCode() != null
                ? channelIdByCode.get(log.resolvedProviderCode())
                : null;
        double tpotMs = computeTpotMs(log.ttftMs(), log.totalLatencyMs(), log.completionTokens());

        return new AuditLogItem(
                log.id(),
                log.requestId(),
                log.traceId(),
                log.tenantId(),
                log.tenantCode(),
                tenantName,
                log.apiKeyPrefix(),
                log.requestedModel(),
                channelId,
                log.resolvedProviderCode(),
                log.upstreamModel(),
                log.stream(),
                log.fallback(),
                log.cacheHit(),
                log.httpStatus(),
                log.finishReason(),
                log.ttftMs(),
                log.totalLatencyMs(),
                tpotMs,
                log.promptTokens(),
                log.completionTokens(),
                log.totalTokens(),
                log.estimatedCostUsd() != null ? log.estimatedCostUsd() : BigDecimal.ZERO,
                log.errorCode(),
                log.errorMessage(),
                log.clientIp(),
                log.createdAt()
        );
    }

    private double computeTpotMs(Long ttftMs, long totalLatencyMs, int completionTokens) {
        if (completionTokens <= 0) {
            return 0.0;
        }
        if (ttftMs == null || totalLatencyMs <= ttftMs || completionTokens <= 1) return 0.0;
        long genMs = totalLatencyMs - ttftMs;
        return Math.round(((double) Math.max(0L, genMs) / (completionTokens - 1)) * 100.0) / 100.0;
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private LocalDateTime parseDateTimeParam(String fieldName, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        try {
            return LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(text, SPACE_DATE_TIME);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return OffsetDateTime.parse(text).atZoneSameInstant(ZoneId.systemDefault()).toLocalDateTime();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return Instant.parse(text).atZone(ZoneId.systemDefault()).toLocalDateTime();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDate.parse(text).atStartOfDay();
        } catch (DateTimeParseException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    fieldName + " 时间格式不合法，支持 ISO-8601 或 yyyy-MM-dd HH:mm:ss");
        }
    }
}
