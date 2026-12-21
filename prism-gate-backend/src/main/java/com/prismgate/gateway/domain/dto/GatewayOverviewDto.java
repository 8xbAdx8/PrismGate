package com.prismgate.gateway.domain.dto;

import java.time.Instant;
import java.util.Map;

/**
 * 控制面运行态概览 DTO。
 */
public record GatewayOverviewDto(
        Instant snapshotTime,
        Instant lastCacheRefreshTime,
        int enabledTenantCount,
        int enabledProviderCount,
        int enabledLogicalModelCount,
        int enabledPolicyCount,
        int auditQueueSize,
        int auditQueueCapacity,
        long auditEnqueuedTotal,
        long auditFlushedTotal,
        long auditDroppedTotal,
        Map<String, Double> cacheHitRates
) {
}
