package com.prismgate.gateway.domain.entity;

import com.prismgate.gateway.domain.enums.EntityStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 模型逻辑路由映射领域实体（映射 pg_model_route，含阶段 2 缓存与 Pre-TTFT 降级配置）。
 */
public record ModelRoute(
        Long id,
        String logicalModel,
        Long providerId,
        String upstreamModel,
        int priority,
        int weight,
        BigDecimal inputPricePer1k,
        BigDecimal outputPricePer1k,
        int cacheTtlSec,
        int ttftTimeoutMs,
        String fallbackChannelIdsJson,
        EntityStatus status,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public boolean isEnabled() {
        return status != null && status.isEnabled();
    }

    public int effectiveTtftTimeoutMs() {
        return ttftTimeoutMs > 0 ? ttftTimeoutMs : 3000;
    }
}
