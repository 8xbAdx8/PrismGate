package com.prismgate.gateway.domain.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.prismgate.gateway.domain.enums.EntityStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 租户与 API Key 凭证领域实体（映射 pg_tenant）。
 */
public record Tenant(
        Long id,
        String tenantCode,
        String tenantName,
        @JsonIgnore String apiKeyHash,
        String apiKeyPrefix,
        EntityStatus status,
        BigDecimal monthlyBudgetUsd,
        LocalDateTime budgetResetAt,
        String remark,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public boolean isEnabled() {
        return status != null && status.isEnabled();
    }
}
