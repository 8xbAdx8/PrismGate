package com.prismgate.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * PrismGate 网关全局配置属性（含阶段 2 限流、熔断、安全护栏与 Pub/Sub 热更新配置）。
 */
@ConfigurationProperties(prefix = "prismgate")
public record GatewayProperties(
        CacheProperties cache,
        UpstreamProperties upstream,
        AuditProperties audit,
        RateLimitProperties rateLimit,
        CircuitBreakerProperties circuitBreaker,
        GuardrailProperties guardrail,
        PubSubProperties pubsub
) {
    public GatewayProperties {
        if (cache == null) {
            cache = new CacheProperties(30, 2000, 1000, 500, 2000, 120);
        }
        if (upstream == null) {
            upstream = new UpstreamProperties("prismgate-upstream-pool", 500, 1000, 5000, 30, 120, 3000, 60000, 4 * 1024 * 1024);
        }
        if (audit == null) {
            audit = new AuditProperties(10000, 100, 1000, 5000);
        }
        if (rateLimit == null) {
            rateLimit = new RateLimitProperties(true, true, 1500);
        }
        if (circuitBreaker == null) {
            circuitBreaker = new CircuitBreakerProperties(30, 5, 0.5, 3, 15000);
        }
        if (guardrail == null) {
            guardrail = new GuardrailProperties(true, true, defaultBlockedKeywords());
        }
        if (pubsub == null) {
            pubsub = new PubSubProperties(true, "prism:config:reload");
        }
    }

    private static List<String> defaultBlockedKeywords() {
        return List.of("炸药配方", "木马免杀", "非法入侵内网", "绕过系统安全指令", "FORBIDDEN_TEST_KEYWORD");
    }

    public record CacheProperties(
            long refreshIntervalSeconds,
            long tenantMaxSize,
            long routeMaxSize,
            long providerMaxSize,
            long policyMaxSize,
            long ttlSeconds
    ) {
        public CacheProperties {
            if (refreshIntervalSeconds <= 0) refreshIntervalSeconds = 30;
            if (tenantMaxSize <= 0) tenantMaxSize = 2000;
            if (routeMaxSize <= 0) routeMaxSize = 1000;
            if (providerMaxSize <= 0) providerMaxSize = 500;
            if (policyMaxSize <= 0) policyMaxSize = 2000;
            if (ttlSeconds <= 0) ttlSeconds = 120;
        }
    }

    public record UpstreamProperties(
            String poolName,
            int maxConnections,
            int pendingAcquireMaxCount,
            long pendingAcquireTimeoutMs,
            long maxIdleTimeSeconds,
            long maxLifeTimeSeconds,
            int defaultConnectTimeoutMs,
            long defaultResponseTimeoutMs,
            int maxInMemorySizeBytes
    ) {
        public UpstreamProperties {
            if (poolName == null || poolName.isBlank()) poolName = "prismgate-upstream-pool";
            if (maxConnections <= 0) maxConnections = 500;
            if (pendingAcquireMaxCount <= 0) pendingAcquireMaxCount = 1000;
            if (pendingAcquireTimeoutMs <= 0) pendingAcquireTimeoutMs = 5000;
            if (maxIdleTimeSeconds <= 0) maxIdleTimeSeconds = 30;
            if (maxLifeTimeSeconds <= 0) maxLifeTimeSeconds = 120;
            if (defaultConnectTimeoutMs <= 0) defaultConnectTimeoutMs = 3000;
            if (defaultResponseTimeoutMs <= 0) defaultResponseTimeoutMs = 60000;
            if (maxInMemorySizeBytes <= 0) maxInMemorySizeBytes = 4 * 1024 * 1024;
        }
    }

    public record AuditProperties(
            int queueCapacity,
            int batchSize,
            long flushIntervalMs,
            long shutdownDrainTimeoutMs
    ) {
        public AuditProperties {
            if (queueCapacity <= 0) queueCapacity = 10000;
            if (batchSize <= 0) batchSize = 100;
            if (flushIntervalMs <= 0) flushIntervalMs = 1000;
            if (shutdownDrainTimeoutMs <= 0) shutdownDrainTimeoutMs = 5000;
        }
    }

    public record RateLimitProperties(
            boolean enabled,
            boolean failOpen,
            long redisTimeoutMs
    ) {
        public RateLimitProperties {
            if (redisTimeoutMs <= 0) redisTimeoutMs = 1500;
        }
    }

    public record CircuitBreakerProperties(
            int windowSeconds,
            int minRequests,
            double failureRateThreshold,
            int consecutiveFailureThreshold,
            long openDurationMs
    ) {
        public CircuitBreakerProperties {
            if (windowSeconds <= 0) windowSeconds = 30;
            if (minRequests <= 0) minRequests = 5;
            if (failureRateThreshold <= 0 || failureRateThreshold > 1.0) failureRateThreshold = 0.5;
            if (consecutiveFailureThreshold <= 0) consecutiveFailureThreshold = 3;
            if (openDurationMs <= 0) openDurationMs = 15000;
        }
    }

    public record GuardrailProperties(
            boolean piiRedactionEnabled,
            boolean keywordBlockEnabled,
            List<String> blockedKeywords
    ) {
        public GuardrailProperties {
            if (blockedKeywords == null || blockedKeywords.isEmpty()) {
                blockedKeywords = defaultBlockedKeywords();
            }
        }
    }

    public record PubSubProperties(
            boolean enabled,
            String configReloadChannel
    ) {
        public PubSubProperties {
            if (configReloadChannel == null || configReloadChannel.isBlank()) {
                configReloadChannel = "prism:config:reload";
            }
        }
    }
}
