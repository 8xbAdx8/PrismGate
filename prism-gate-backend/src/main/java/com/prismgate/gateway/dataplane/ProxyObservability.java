package com.prismgate.gateway.dataplane;

import com.prismgate.gateway.domain.dto.TokenUsage;
import com.prismgate.gateway.domain.entity.*;
import com.prismgate.gateway.domain.enums.FinishReason;
import com.prismgate.gateway.service.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

@Component
final class ProxyObservability {
    private final AuditLogAsyncService auditLogAsyncService;
    private final RealtimeMetricsService realtimeMetricsService;
    private final MeterRegistry meterRegistry;
    private final ConfigCacheService config;

    ProxyObservability(AuditLogAsyncService audit, RealtimeMetricsService realtime, MeterRegistry registry, ConfigCacheService config) {
        this.auditLogAsyncService = audit;
        this.realtimeMetricsService = realtime;
        this.meterRegistry = registry;
        this.config = config;
    }

    void enqueueCacheHitAudit(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            String upstreamModel,
            boolean isStream,
            long ttftMs,
            long totalLatencyMs,
            TokenUsage usage
    ) {
        realtimeMetricsService.recordRequest("exact-cache", 200, true, false, ttftMs, totalLatencyMs, usage.completionTokens());
        auditLogAsyncService.enqueue(new RequestAuditLog(
                null,
                GatewayExchangeAttributes.getRequestId(exchange),
                GatewayExchangeAttributes.getTraceId(exchange),
                tenant != null ? tenant.id() : null,
                tenant != null ? tenant.tenantCode() : null,
                tenant != null ? tenant.apiKeyPrefix() : null,
                logicalModel,
                "exact-cache",
                upstreamModel,
                isStream,
                false,
                true,
                200,
                FinishReason.COMPLETE.name(),
                ttftMs,
                totalLatencyMs,
                usage.promptTokens(),
                usage.completionTokens(),
                usage.totalTokens(),
                BigDecimal.ZERO,
                null,
                null,
                GatewayExchangeAttributes.resolveClientIp(exchange),
                LocalDateTime.now()
        ));
    }

    void enqueueAudit(
            ServerWebExchange exchange,
            Tenant tenant,
            String logicalModel,
            ModelRouterService.ResolvedRoute resolved,
            boolean isStream,
            boolean isFallback,
            boolean isCacheHit,
            int httpStatus,
            FinishReason finishReason,
            Long ttftMs,
            long totalLatencyMs,
            TokenUsage usage,
            String errorCode,
            String errorMessage
    ) {
        BigDecimal cost = (resolved != null && !isCacheHit)
                ? usage.calculateCostUsd(resolved.route().inputPricePer1k(), resolved.route().outputPricePer1k())
                : BigDecimal.ZERO;

        realtimeMetricsService.recordRequest(
                resolved != null ? resolved.provider().providerCode() : "none",
                finishReason == FinishReason.COMPLETE ? httpStatus : Math.max(400, httpStatus),
                isCacheHit,
                isFallback,
                ttftMs,
                totalLatencyMs,
                usage.completionTokens()
        );

        auditLogAsyncService.enqueue(new RequestAuditLog(
                null,
                GatewayExchangeAttributes.getRequestId(exchange),
                GatewayExchangeAttributes.getTraceId(exchange),
                tenant != null ? tenant.id() : null,
                tenant != null ? tenant.tenantCode() : null,
                tenant != null ? tenant.apiKeyPrefix() : null,
                logicalModel,
                resolved != null ? resolved.provider().providerCode() : null,
                resolved != null ? resolved.route().upstreamModel() : null,
                isStream,
                isFallback,
                isCacheHit,
                httpStatus,
                finishReason.name(),
                ttftMs,
                totalLatencyMs,
                usage.promptTokens(),
                usage.completionTokens(),
                usage.totalTokens(),
                cost,
                errorCode,
                errorMessage,
                GatewayExchangeAttributes.resolveClientIp(exchange),
                LocalDateTime.now()
        ));
    }

    void recordTtftMetric(String model, String providerCode, long ttftMs) {
        Timer.builder("prismgate.proxy.ttft")
                .description("流式响应首字延迟 (TTFT)")
                .tag("model", model)
                .tag("provider", providerCode)
                .register(meterRegistry)
                .record(ttftMs, TimeUnit.MILLISECONDS);
    }

    void recordProxyMetrics(
            String model,
            String providerCode,
            boolean stream,
            int status,
            FinishReason finishReason,
            long totalLatencyMs
    ) {
        if (model == null || !config.snapshot().routes().containsKey(model)) model = "unknown";
        Counter.builder("prismgate.proxy.requests.total")
                .description("网关代理请求总数")
                .tag("model", model)
                .tag("provider", providerCode)
                .tag("stream", String.valueOf(stream))
                .tag("status", String.valueOf(status))
                .tag("finish_reason", finishReason.name())
                .register(meterRegistry)
                .increment();

        Timer.builder("prismgate.proxy.latency")
                .description("网关代理端到端耗时")
                .tag("model", model)
                .tag("provider", providerCode)
                .tag("stream", String.valueOf(stream))
                .register(meterRegistry)
                .record(totalLatencyMs, TimeUnit.MILLISECONDS);
    }

}
