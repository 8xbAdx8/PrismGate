package com.prismgate.gateway.domain.dto;

import com.prismgate.gateway.domain.entity.GatewayAlertEvent;
import com.prismgate.gateway.repository.RequestAuditLogRepository;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 阶段 3A 控制面：请求日志、告警事件与实时概览指标 DTO 集合。
 */
public final class AdminObservabilityDtos {

    private AdminObservabilityDtos() {
    }

    public record PageResult<T>(
            int page,
            int size,
            long total,
            long totalPages,
            List<T> items
    ) {
        public static <T> PageResult<T> of(int page, int size, long total, List<T> items) {
            long pages = size > 0 ? (total + size - 1) / size : 0L;
            return new PageResult<>(page, size, total, pages, items);
        }
    }

    /**
     * 审计日志分页列表项。
     */
    public record AuditLogItem(
            Long id,
            String requestId,
            String traceId,
            Long tenantId,
            String tenantCode,
            String tenantName,
            String apiKeyPrefix,
            String requestedModel,
            Long channelId,
            String resolvedProviderCode,
            String upstreamModel,
            boolean isStream,
            boolean isFallback,
            boolean isCacheHit,
            int statusCode,
            String finishReason,
            Long ttftMs,
            long totalLatencyMs,
            double tpotMs,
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

    /**
     * 单次请求的耗时拆解。
     */
    public record LatencyBreakdown(
            Long ttftMs,
            long generationLatencyMs,
            long totalLatencyMs,
            double tpotMs
    ) {
    }

    /**
     * 单次请求的计费账单明细。
     */
    public record BillingDetail(
            int promptTokens,
            int completionTokens,
            int totalTokens,
            BigDecimal inputPricePer1k,
            BigDecimal outputPricePer1k,
            BigDecimal estimatedCostUsd,
            BigDecimal cacheSavedUsd
    ) {
    }

    /**
     * 单次请求 Trace 完整详情。
     */
    public record AuditLogDetail(
            Long id,
            String requestId,
            String traceId,
            Long tenantId,
            String tenantCode,
            String tenantName,
            String apiKeyPrefix,
            String requestedModel,
            Long channelId,
            String resolvedProviderCode,
            String upstreamModel,
            boolean isStream,
            boolean isFallback,
            boolean isCacheHit,
            int statusCode,
            String finishReason,
            String errorCode,
            String errorMessage,
            String clientIp,
            LocalDateTime createdAt,
            LatencyBreakdown latencyBreakdown,
            com.fasterxml.jackson.databind.JsonNode attempts,
            BillingDetail billing
    ) {
    }

    /**
     * 告警事件分页响应。
     */
    public record AlertPageResult(
            int page,
            int size,
            long total,
            long totalPages,
            long unacknowledgedCount,
            List<GatewayAlertEvent> items
    ) {
    }

    /**
     * 告警确认结果。
     */
    public record AlertAckResult(
            Long id,
            boolean acknowledged,
            Instant acknowledgedAt
    ) {
    }

    /**
     * 控制台大盘今日总览统计。
     */
    public record MetricsOverviewResponse(
            Instant generatedAt,
            long todayTotalRequests,
            long todaySuccessRequests,
            double successRate,
            double cacheHitRate,
            double fallbackRate,
            long todayTotalTokens,
            BigDecimal todayTotalCostUsd,
            BigDecimal estimatedCacheSavedUsd,
            double currentQps,
            int activeSseStreams,
            long unacknowledgedAlerts,
            int enabledChannels,
            int enabledApiKeys,
            int enabledModels,
            List<RequestAuditLogRepository.TenantCostRank> topTenants,
            List<RequestAuditLogRepository.MinuteTrendPoint> trend15m
    ) {
    }
}
