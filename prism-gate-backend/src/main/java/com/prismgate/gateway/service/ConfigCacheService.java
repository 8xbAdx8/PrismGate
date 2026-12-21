package com.prismgate.gateway.service;


import com.prismgate.gateway.config.GatewayProperties;
import com.prismgate.gateway.domain.entity.ModelRoute;
import com.prismgate.gateway.domain.entity.RateLimitPolicy;
import com.prismgate.gateway.domain.entity.Tenant;
import com.prismgate.gateway.domain.entity.UpstreamProvider;
import com.prismgate.gateway.repository.ModelRouteRepository;
import com.prismgate.gateway.repository.RateLimitPolicyRepository;
import com.prismgate.gateway.repository.TenantRepository;
import com.prismgate.gateway.repository.UpstreamProviderRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * 本地热配置缓存服务。
 * 在 JDBC 调度器上用同一读事务加载配置，全部成功后发布不可变快照。
 * 保留刷新来源 scope 供监控使用。
 */
@Service
public class ConfigCacheService {

    private static final Logger log = LoggerFactory.getLogger(ConfigCacheService.class);

    private final TenantRepository tenantRepository;
    private final UpstreamProviderRepository providerRepository;
    private final ModelRouteRepository modelRouteRepository;
    private final RateLimitPolicyRepository policyRepository;

    private final Scheduler jdbcScheduler;
    private final GatewayProperties properties;

    private final AtomicReference<Instant> lastRefreshTime = new AtomicReference<>();
    private final java.util.concurrent.atomic.LongAdder hits = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder lookups = new java.util.concurrent.atomic.LongAdder();
    private final AtomicReference<Snapshot> current = new AtomicReference<>();
    private final org.springframework.transaction.support.TransactionTemplate tx;
    public record Snapshot(Map<String,Tenant> tenants, Map<Long,UpstreamProvider> providers,
                           Map<String,List<ModelRoute>> routes, Map<String,RateLimitPolicy> policies) {}
    public Snapshot snapshot() {
        Snapshot value = current.get();
        if (value == null) throw new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE, "网关配置正在预热");
        return value;
    }
    private volatile Disposable refreshTimer;

    public ConfigCacheService(org.springframework.transaction.support.TransactionTemplate tx,
            TenantRepository tenantRepository,
            UpstreamProviderRepository providerRepository,
            ModelRouteRepository modelRouteRepository,
            RateLimitPolicyRepository policyRepository,
            @Qualifier("jdbcScheduler") Scheduler jdbcScheduler,
            GatewayProperties properties
    ) {
        this.tx = tx;
        this.tenantRepository = tenantRepository;
        this.providerRepository = providerRepository;
        this.modelRouteRepository = modelRouteRepository;
        this.policyRepository = policyRepository;
        this.jdbcScheduler = jdbcScheduler;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        refreshAll()
                .doOnSuccess(snapshot -> log.info(
                        "PrismGate 启动预热完成: scope={}, durationMs={}, tenants={}, providers={}, models={}, policies={}",
                        snapshot.scope(), snapshot.durationMs(), snapshot.tenantCount(),
                        snapshot.providerCount(), snapshot.logicalModelCount(), snapshot.policyCount()))
                .doOnError(err -> log.error("PrismGate 启动预热加载配置失败，将在下次周期刷新重试", err))
                .onErrorComplete()
                .subscribe();

        long intervalSec = properties.cache().refreshIntervalSeconds();
        this.refreshTimer = Flux.interval(Duration.ofSeconds(intervalSec), Duration.ofSeconds(intervalSec))
                .flatMap(tick -> refreshAll()
                        .doOnError(err -> log.warn("定时刷新配置缓存失败: {}", err.getMessage()))
                        .onErrorComplete(), 1)
                .subscribe();
    }

    @PreDestroy
    public void shutdown() {
        if (refreshTimer != null && !refreshTimer.isDisposed()) {
            refreshTimer.dispose();
        }
    }

    /**
     * 在 boundedElastic 线程全量重载并原子替换配置快照。
     */
    public Mono<CacheRefreshSnapshot> refreshAll() {
        return reloadScope("ALL");
    }

    /**
     * 记录变更来源并热重载配置（支持 CHANNEL / API_KEY / ROUTE / POLICY / ALL）。
     */
    public Mono<CacheRefreshSnapshot> reloadScope(String rawScope) {
        String normalized = normalizeScope(rawScope);
        return Mono.fromCallable(() -> reloadScopeBlocking(normalized))
                .subscribeOn(jdbcScheduler);
    }

    private synchronized CacheRefreshSnapshot reloadScopeBlocking(String scope) {
        long startNanos = System.nanoTime();

        Snapshot next = tx.execute(status -> {
            var tenants = tenantRepository.findAllEnabled().stream().collect(Collectors.toUnmodifiableMap(Tenant::apiKeyHash, t -> t));
            var providers = providerRepository.findAllEnabled().stream().collect(Collectors.toUnmodifiableMap(UpstreamProvider::id, p -> p));
            var routes = modelRouteRepository.findAllEnabled().stream().filter(r -> providers.containsKey(r.providerId()))
                    .collect(Collectors.groupingBy(ModelRoute::logicalModel, Collectors.toUnmodifiableList()));
            var policies = policyRepository.findAllEnabled().stream()
                    .collect(Collectors.toUnmodifiableMap(p -> policyCacheKey(p.tenantId(), p.logicalModel()), p -> p));
            return new Snapshot(tenants, providers, Map.copyOf(routes), policies);
        });
        current.set(java.util.Objects.requireNonNull(next));
        Instant now = Instant.now();
        lastRefreshTime.set(now);
        long durationMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));

        return new CacheRefreshSnapshot(
                scope,
                now,
                durationMs,
                getCachedTenantCount(),
                getCachedProviderCount(),
                getCachedLogicalModelCount(),
                getCachedPolicyCount()
        );
    }

    private String normalizeScope(String rawScope) {
        if (rawScope == null || rawScope.isBlank()) {
            return "ALL";
        }
        String upper = rawScope.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "CHANNEL", "PROVIDER", "API_KEY", "TENANT", "ROUTE", "POLICY", "ALL" -> upper;
            default -> "ALL";
        };
    }

    /**
     * 按明文 API Key 查询租户（使用完整配置快照）。
     */
    public Mono<Tenant> findTenantByRawApiKey(String rawApiKey) {
        if (rawApiKey == null || rawApiKey.isBlank()) {
            return Mono.empty();
        }
        String keyHash = ApiKeyHashUtils.sha256Hex(rawApiKey);
        Tenant tenant = snapshot().tenants().get(keyHash);
        lookups.increment();
        if (tenant != null) hits.increment();
        return Mono.justOrEmpty(tenant);
    }

    public Mono<List<ModelRoute>> findEnabledRoutesByLogicalModel(String model) {
        return Mono.just(snapshot().routes().getOrDefault(model, List.of()));
    }

    public Mono<UpstreamProvider> findEnabledProviderById(Long id) {
        return Mono.justOrEmpty(snapshot().providers().get(id));
    }

    public Optional<RateLimitPolicy> matchRateLimitPolicy(Long tenantId, String logicalModel) {
        var policies = snapshot().policies();
        if (tenantId != null && logicalModel != null) {
            RateLimitPolicy exact = policies.get(policyCacheKey(tenantId, logicalModel));
            if (exact != null && exact.isEnabled()) {
                return Optional.of(exact);
            }
        }
        if (tenantId != null) {
            RateLimitPolicy tenantDefault = policies.get(policyCacheKey(tenantId, "*"));
            if (tenantDefault != null && tenantDefault.isEnabled()) {
                return Optional.of(tenantDefault);
            }
        }
        RateLimitPolicy globalDefault = policies.get(policyCacheKey(0L, "*"));
        return globalDefault != null && globalDefault.isEnabled() ? Optional.of(globalDefault) : Optional.empty();
    }

    public List<String> getCachedLogicalModels() {
        List<String> list = new ArrayList<>(snapshot().routes().keySet());
        list.sort(String::compareTo);
        return list;
    }

    public List<UpstreamProvider> getCachedProviders() {
        List<UpstreamProvider> list = new ArrayList<>(snapshot().providers().values());
        list.sort(Comparator.comparingInt(UpstreamProvider::priority).thenComparingLong(UpstreamProvider::id));
        return list;
    }

    public Instant getLastRefreshTime() {
        return lastRefreshTime.get();
    }

    public int getCachedTenantCount() {
        return (int) snapshot().tenants().size();
    }

    public int getCachedProviderCount() {
        return (int) snapshot().providers().size();
    }

    public int getCachedLogicalModelCount() {
        return snapshot().routes().keySet().size();
    }

    public int getCachedPolicyCount() {
        return (int) snapshot().policies().size();
    }

    public Map<String, Double> getCacheHitRates() {
        return Map.of("tenant", (double) hits.sum() / Math.max(1, lookups.sum()));
    }

    private String policyCacheKey(Long tenantId, String logicalModel) {
        return (tenantId != null ? tenantId : 0L) + "::" + (logicalModel != null ? logicalModel : "*");
    }

    public record CacheRefreshSnapshot(
            String scope,
            Instant refreshedAt,
            long durationMs,
            int tenantCount,
            int providerCount,
            int logicalModelCount,
            int policyCount
    ) {
    }
}
