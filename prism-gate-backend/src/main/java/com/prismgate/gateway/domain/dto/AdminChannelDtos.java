package com.prismgate.gateway.domain.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;

/**
 * 阶段 3A 控制面：上游渠道管理与 Mock 节点模式切换 DTO 集合。
 */
public final class AdminChannelDtos {

    private AdminChannelDtos() {
    }

    /**
     * 渠道视图（融合 MySQL 配置、30 秒熔断器状态与 60 秒内存实时指标）。
     */
    public record ChannelView(
            Long id,
            String providerCode,
            String providerName,
            String protocol,
            String baseUrl,
            boolean apiKeyConfigured,
            int weight,
            int priority,
            int connectTimeoutMs,
            int readTimeoutMs,
            int maxConnections,
            String status,
            String circuitState,
            double failureRate30s,
            int windowTotal30s,
            int windowFailures30s,
            int consecutiveFailures,
            long remainingOpenMs,
            Instant lastStateChangeAt,
            long requests60s,
            double successRate60s,
            double avgTtftMs,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CreateChannelRequest(
            String providerCode,
            String providerName,
            String protocol,
            String baseUrl,
            String apiKey,
            Integer weight,
            Integer priority,
            Integer connectTimeoutMs,
            Integer readTimeoutMs,
            Integer maxConnections,
            String status
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UpdateChannelRequest(
            String providerName,
            String protocol,
            String baseUrl,
            String apiKey,
            Integer weight,
            Integer priority,
            Integer connectTimeoutMs,
            Integer readTimeoutMs,
            Integer maxConnections,
            String status
    ) {
    }

    /**
     * 上游健康探测结果。
     */
    public record ChannelProbeResult(
            Long channelId,
            String providerCode,
            String baseUrl,
            String probeUrl,
            boolean reachable,
            Integer httpStatus,
            long latencyMs,
            String message,
            Instant checkedAt
    ) {
    }

    /**
     * Mock 上游节点模拟响应模式切换请求。
     * profile 支持: NORMAL / HIGH_LATENCY / ERROR / ERROR_429 / ERROR_500 / ERROR_503 / CUSTOM。
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MockProfileRequest(
            Long channelId,
            String providerCode,
            String baseUrl,
            String profile,
            Boolean enabled,
            Double errorRate,
            Integer errorStatus,
            String errorMessage,
            Long ttftMs,
            Long chunkDelayMs,
            Integer failAfterChunks,
            Long hangMs,
            Double hangRate
    ) {
    }

    /**
     * Mock 上游节点模拟模式切换响应。
     */
    public record MockProfileResult(
            Long channelId,
            String providerCode,
            String targetUrl,
            String appliedProfile,
            Map<String, Object> mockResponse,
            Instant updatedAt
    ) {
    }
}
