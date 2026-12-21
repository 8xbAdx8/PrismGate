package com.prismgate.gateway.domain.entity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 请求审计与性能观测日志领域实体（映射 pg_request_audit_log，含阶段 2 降级与缓存命中标记）。
 */
public record RequestAuditLog(
        Long id,
        String requestId,
        String traceId,
        Long tenantId,
        String tenantCode,
        String apiKeyPrefix,
        String requestedModel,
        String resolvedProviderCode,
        String upstreamModel,
        boolean stream,
        boolean fallback,
        boolean cacheHit,
        int httpStatus,
        String finishReason,
        Long ttftMs,
        long totalLatencyMs,
        int promptTokens,
        int completionTokens,
        int totalTokens,
        BigDecimal estimatedCostUsd,
        String errorCode,
        String errorMessage,
        String clientIp,
        LocalDateTime createdAt
) {
}
