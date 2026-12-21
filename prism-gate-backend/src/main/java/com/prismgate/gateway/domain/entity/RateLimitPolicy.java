package com.prismgate.gateway.domain.entity;

import com.prismgate.gateway.domain.enums.EntityStatus;

import java.time.LocalDateTime;

/**
 * 限流与流量治理策略领域实体（映射 pg_rate_limit_policy）。
 */
public record RateLimitPolicy(
        Long id,
        String policyName,
        Long tenantId,
        String logicalModel,
        int rpmLimit,
        int tpmLimit,
        int maxConcurrentStreams,
        int burstCapacity,
        EntityStatus status,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public boolean isEnabled() {
        return status != null && status.isEnabled();
    }
}
