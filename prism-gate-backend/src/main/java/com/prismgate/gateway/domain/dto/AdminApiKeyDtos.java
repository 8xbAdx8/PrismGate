package com.prismgate.gateway.domain.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 阶段 3A 控制面：访问凭证（API Key）与配额管理 DTO 集合。
 */
public final class AdminApiKeyDtos {

    private AdminApiKeyDtos() {
    }

    /**
     * 访问凭证与配额列表视图（严禁回传 API Key 哈希或明文）。
     */
    public record ApiKeyView(
            Long id,
            String tenantCode,
            String tenantName,
            String apiKeyPrefix,
            int rpmLimit,
            int tpmLimit,
            int maxConcurrentStreams,
            BigDecimal monthlyBudgetUsd,
            BigDecimal spentUsd,
            BigDecimal remainingBudgetUsd,
            LocalDateTime budgetResetAt,
            String status,
            String remark,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {
    }

    /**
     * 新建凭证响应：仅在创建成功时返回一次 rawApiKey 供控制台复制。
     */
    public record CreateApiKeyResponse(
            String rawApiKey,
            ApiKeyView apiKey
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CreateApiKeyRequest(
            String tenantCode,
            String tenantName,
            Integer rpmLimit,
            Integer tpmLimit,
            Integer maxConcurrentStreams,
            BigDecimal monthlyBudgetUsd,
            String remark
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UpdateApiKeyRequest(
            String tenantName,
            Integer rpmLimit,
            Integer tpmLimit,
            Integer maxConcurrentStreams,
            BigDecimal monthlyBudgetUsd,
            String status,
            String remark
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UpdateStatusRequest(
            String status
    ) {
    }
}
