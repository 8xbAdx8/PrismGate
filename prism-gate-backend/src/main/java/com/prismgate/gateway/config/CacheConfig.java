package com.prismgate.gateway.config;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.prismgate.gateway.domain.entity.ModelRoute;
import com.prismgate.gateway.domain.entity.RateLimitPolicy;
import com.prismgate.gateway.domain.entity.Tenant;
import com.prismgate.gateway.domain.entity.UpstreamProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.List;

/**
 * Caffeine 本地只读热配置缓存，并绑定 Micrometer 指标监控命中率与驱逐情况。
 */
@Configuration
public class CacheConfig {

    @Bean
    public Cache<String, Tenant> tenantByKeyHashCache(GatewayProperties properties, MeterRegistry meterRegistry) {
        Cache<String, Tenant> cache = Caffeine.newBuilder()
                .maximumSize(properties.cache().tenantMaxSize())
                .expireAfterWrite(Duration.ofSeconds(properties.cache().ttlSeconds()))
                .recordStats()
                .build();
        CaffeineCacheMetrics.monitor(meterRegistry, cache, "prismgate.cache.tenant");
        return cache;
    }

    @Bean
    public Cache<Long, UpstreamProvider> providerByIdCache(GatewayProperties properties, MeterRegistry meterRegistry) {
        Cache<Long, UpstreamProvider> cache = Caffeine.newBuilder()
                .maximumSize(properties.cache().providerMaxSize())
                .expireAfterWrite(Duration.ofSeconds(properties.cache().ttlSeconds()))
                .recordStats()
                .build();
        CaffeineCacheMetrics.monitor(meterRegistry, cache, "prismgate.cache.provider");
        return cache;
    }

    @Bean
    public Cache<String, List<ModelRoute>> routesByLogicalModelCache(GatewayProperties properties, MeterRegistry meterRegistry) {
        Cache<String, List<ModelRoute>> cache = Caffeine.newBuilder()
                .maximumSize(properties.cache().routeMaxSize())
                .expireAfterWrite(Duration.ofSeconds(properties.cache().ttlSeconds()))
                .recordStats()
                .build();
        CaffeineCacheMetrics.monitor(meterRegistry, cache, "prismgate.cache.route");
        return cache;
    }

    @Bean
    public Cache<String, RateLimitPolicy> rateLimitPolicyCache(GatewayProperties properties, MeterRegistry meterRegistry) {
        Cache<String, RateLimitPolicy> cache = Caffeine.newBuilder()
                .maximumSize(properties.cache().policyMaxSize())
                .expireAfterWrite(Duration.ofSeconds(properties.cache().ttlSeconds()))
                .recordStats()
                .build();
        CaffeineCacheMetrics.monitor(meterRegistry, cache, "prismgate.cache.policy");
        return cache;
    }
}
