package com.prismgate.gateway.domain.entity;

import java.time.LocalDateTime;

/**
 * 网关治理告警事件实体（映射 gateway_alert_event）。
 */
public record GatewayAlertEvent(
        Long id,
        String eventType,
        String severity,
        String providerCode,
        Long tenantId,
        String requestId,
        String message,
        String detailsJson,
        boolean acknowledged,
        LocalDateTime acknowledgedAt,
        LocalDateTime createdAt
) {
}
