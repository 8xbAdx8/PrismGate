package com.prismgate.gateway.controlplane;

import com.prismgate.gateway.domain.dto.GatewayOverviewDto;
import com.prismgate.gateway.domain.entity.GatewayAlertEvent;
import com.prismgate.gateway.domain.entity.ModelRoute;
import com.prismgate.gateway.domain.entity.RateLimitPolicy;
import com.prismgate.gateway.domain.entity.RequestAuditLog;
import com.prismgate.gateway.domain.entity.Tenant;
import com.prismgate.gateway.domain.entity.UpstreamProvider;
import com.prismgate.gateway.repository.GatewayAlertEventRepository;
import com.prismgate.gateway.repository.ModelRouteRepository;
import com.prismgate.gateway.repository.RateLimitPolicyRepository;
import com.prismgate.gateway.repository.RequestAuditLogRepository;
import com.prismgate.gateway.repository.TenantRepository;
import com.prismgate.gateway.repository.UpstreamProviderRepository;
import com.prismgate.gateway.service.AuditLogAsyncService;
import com.prismgate.gateway.service.ChannelCircuitBreaker;
import com.prismgate.gateway.service.ConfigCacheService;
import com.prismgate.gateway.service.GatewayConfigCacheService;
import com.prismgate.gateway.service.RateLimitService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 网关控制面管理与可观测接口 (/api/v1/admin/**)。
 * 严格遵守线程隔离铁律：所有涉及 MySQL 的查询均在 jdbcScheduler (boundedElastic) 执行。
 */
@RestController
@RequestMapping("/api/v1/admin")
public class ControlPlaneController {

    private final ConfigCacheService configCacheService;
    private final GatewayConfigCacheService gatewayConfigCacheService;
    private final AuditLogAsyncService auditLogAsyncService;
    private final ChannelCircuitBreaker circuitBreaker;
    private final RateLimitService rateLimitService;
    private final TenantRepository tenantRepository;
    private final UpstreamProviderRepository providerRepository;
    private final ModelRouteRepository modelRouteRepository;
    private final RateLimitPolicyRepository policyRepository;
    private final RequestAuditLogRepository auditLogRepository;
    private final GatewayAlertEventRepository alertEventRepository;
    private final Scheduler jdbcScheduler;

    public ControlPlaneController(
            ConfigCacheService configCacheService,
            GatewayConfigCacheService gatewayConfigCacheService,
            AuditLogAsyncService auditLogAsyncService,
            ChannelCircuitBreaker circuitBreaker,
            RateLimitService rateLimitService,
            TenantRepository tenantRepository,
            UpstreamProviderRepository providerRepository,
            ModelRouteRepository modelRouteRepository,
            RateLimitPolicyRepository policyRepository,
            RequestAuditLogRepository auditLogRepository,
            GatewayAlertEventRepository alertEventRepository,
            @Qualifier("jdbcScheduler") Scheduler jdbcScheduler
    ) {
        this.configCacheService = configCacheService;
        this.gatewayConfigCacheService = gatewayConfigCacheService;
        this.auditLogAsyncService = auditLogAsyncService;
        this.circuitBreaker = circuitBreaker;
        this.rateLimitService = rateLimitService;
        this.tenantRepository = tenantRepository;
        this.providerRepository = providerRepository;
        this.modelRouteRepository = modelRouteRepository;
        this.policyRepository = policyRepository;
        this.auditLogRepository = auditLogRepository;
        this.alertEventRepository = alertEventRepository;
        this.jdbcScheduler = jdbcScheduler;
    }

    @GetMapping("/overview")
    public Mono<GatewayOverviewDto> overview() {
        return Mono.just(new GatewayOverviewDto(
                Instant.now(),
                configCacheService.getLastRefreshTime(),
                configCacheService.getCachedTenantCount(),
                configCacheService.getCachedProviderCount(),
                configCacheService.getCachedLogicalModelCount(),
                configCacheService.getCachedPolicyCount(),
                auditLogAsyncService.getQueueSize(),
                auditLogAsyncService.getQueueCapacity(),
                auditLogAsyncService.getEnqueuedCount(),
                auditLogAsyncService.getFlushedCount(),
                auditLogAsyncService.getDroppedCount(),
                configCacheService.getCacheHitRates()
        ));
    }

    @PostMapping("/cache/refresh")
    public Mono<ConfigCacheService.CacheRefreshSnapshot> refreshCache(
            @RequestParam(defaultValue = "ALL") String scope
    ) {
        return gatewayConfigCacheService.publishAndReload(scope);
    }

    @GetMapping("/circuit-breakers")
    public Mono<List<ChannelCircuitBreaker.BreakerSnapshot>> listCircuitBreakers() {
        return Mono.just(circuitBreaker.getAllSnapshots());
    }

    @PostMapping("/circuit-breakers/{providerCode}/reset")
    public Mono<ChannelCircuitBreaker.BreakerSnapshot> resetCircuitBreaker(@PathVariable String providerCode) {
        return Mono.just(circuitBreaker.reset(providerCode));
    }

    @GetMapping("/rate-limit/tpm")
    public Mono<Map<String, Object>> inspectTenantTpm(
            @RequestParam Long tenantId,
            @RequestParam(defaultValue = "*") String scope
    ) {
        return rateLimitService.getCurrentTpmTokens(tenantId, scope)
                .map(tokens -> Map.of(
                        "tenantId", tenantId,
                        "scope", scope,
                        "remainingTpm", tokens
                ));
    }

    @GetMapping("/alerts")
    public Mono<Map<String, Object>> listAlerts(
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "0") int offset
    ) {
        return Mono.fromCallable(() -> {
            List<GatewayAlertEvent> items = alertEventRepository.findRecent(limit, offset);
            long total = alertEventRepository.countAll();
            return Map.<String, Object>of(
                    "total", total,
                    "limit", limit,
                    "offset", offset,
                    "items", items
            );
        }).subscribeOn(jdbcScheduler);
    }

    @GetMapping("/tenants")
    public Mono<List<Tenant>> listTenants() {
        return Mono.fromCallable(tenantRepository::findAll)
                .subscribeOn(jdbcScheduler);
    }

    @GetMapping("/providers")
    public Mono<List<UpstreamProvider>> listProviders() {
        return Mono.fromCallable(providerRepository::findAll)
                .subscribeOn(jdbcScheduler);
    }

    @GetMapping("/routes")
    public Mono<List<ModelRoute>> listRoutes() {
        return Mono.fromCallable(modelRouteRepository::findAll)
                .subscribeOn(jdbcScheduler);
    }

    @GetMapping("/policies")
    public Mono<List<RateLimitPolicy>> listPolicies() {
        return Mono.fromCallable(policyRepository::findAll)
                .subscribeOn(jdbcScheduler);
    }

    @GetMapping("/audit-logs")
    public Mono<Map<String, Object>> listAuditLogs(
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "0") int offset
    ) {
        return Mono.fromCallable(() -> {
            List<RequestAuditLog> items = auditLogRepository.findRecent(limit, offset);
            long total = auditLogRepository.countAll();
            return Map.<String, Object>of(
                    "total", total,
                    "limit", limit,
                    "offset", offset,
                    "items", items
            );
        }).subscribeOn(jdbcScheduler);
    }
}
