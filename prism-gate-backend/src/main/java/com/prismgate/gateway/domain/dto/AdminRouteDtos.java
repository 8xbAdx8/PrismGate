package com.prismgate.gateway.domain.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 阶段 3A 控制面：模型路由与回退规则管理 DTO 集合。
 */
public final class AdminRouteDtos {

    private AdminRouteDtos() {
    }

    /**
     * 渠道简要信息（用于主渠道列表与有序备用回退渠道列表展示）。
     */
    public record ChannelRef(
            Long id,
            String providerCode,
            String providerName,
            int priority,
            int weight,
            String status
    ) {
    }

    /**
     * 路由规则完整视图。
     */
    public record RouteView(
            Long id,
            String logicalModel,
            Long providerId,
            String providerCode,
            String providerName,
            String upstreamModel,
            int priority,
            int weight,
            String strategy,
            List<ChannelRef> primaryChannels,
            List<Long> fallbackChannelIds,
            List<ChannelRef> fallbackChannels,
            BigDecimal inputPricePer1k,
            BigDecimal outputPricePer1k,
            int cacheTtlSec,
            int ttftTimeoutMs,
            String status,
            LocalDateTime createdAt,
            LocalDateTime updatedAt
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CreateRouteRequest(
            String logicalModel,
            Long providerId,
            String upstreamModel,
            Integer priority,
            Integer weight,
            String strategy,
            List<Long> fallbackChannelIds,
            String fallbackChannelIdsJson,
            BigDecimal inputPricePer1k,
            BigDecimal outputPricePer1k,
            Integer cacheTtlSec,
            Integer ttftTimeoutMs,
            String status
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UpdateRouteRequest(
            String logicalModel,
            Long providerId,
            String upstreamModel,
            Integer priority,
            Integer weight,
            String strategy,
            List<Long> fallbackChannelIds,
            String fallbackChannelIdsJson,
            BigDecimal inputPricePer1k,
            BigDecimal outputPricePer1k,
            Integer cacheTtlSec,
            Integer ttftTimeoutMs,
            String status
    ) {
    }
}
