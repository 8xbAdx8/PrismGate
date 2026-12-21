package com.prismgate.gateway.dataplane;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.gateway.domain.dto.ApiErrorResponse;
import com.prismgate.gateway.domain.entity.RequestAuditLog;
import com.prismgate.gateway.domain.enums.FinishReason;
import com.prismgate.gateway.service.ApiKeyHashUtils;
import com.prismgate.gateway.service.AuditLogAsyncService;
import com.prismgate.gateway.service.ConfigCacheService;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 数据面 (/v1/**) API Key 非阻塞鉴权过滤器。
 * 基于 Caffeine 热缓存完成租户识别；未命中时经由 boundedElastic 异步回源 MySQL，严禁阻塞 Netty EventLoop。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiKeyAuthWebFilter implements WebFilter {

    private final ConfigCacheService configCacheService;
    private final AuditLogAsyncService auditLogAsyncService;
    private final ObjectMapper objectMapper;

    public ApiKeyAuthWebFilter(
            ConfigCacheService configCacheService,
            AuditLogAsyncService auditLogAsyncService,
            ObjectMapper objectMapper
    ) {
        this.configCacheService = configCacheService;
        this.auditLogAsyncService = auditLogAsyncService;
        this.objectMapper = objectMapper;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (!path.startsWith("/v1/") || exchange.getRequest().getMethod() == HttpMethod.OPTIONS) {
            return chain.filter(exchange);
        }

        String rawApiKey = extractRawApiKey(exchange.getRequest().getHeaders());
        if (rawApiKey == null || rawApiKey.isBlank()) {
            return rejectUnauthorized(exchange, null, "missing_api_key",
                    "缺少有效的 API Key，请在 Authorization 头中使用 Bearer <api_key>");
        }

        return configCacheService.findTenantByRawApiKey(rawApiKey)
                .map(Optional::of)
                .defaultIfEmpty(Optional.empty())
                .flatMap(optTenant -> {
                    if (optTenant.isEmpty()) {
                        return rejectUnauthorized(
                                exchange,
                                ApiKeyHashUtils.maskPrefix(rawApiKey),
                                "invalid_api_key",
                                "API Key 无效或对应租户已被禁用");
                    }
                    exchange.getAttributes().put(GatewayExchangeAttributes.ATTR_TENANT, optTenant.get());
                    return chain.filter(exchange);
                });
    }

    private String extractRawApiKey(HttpHeaders headers) {
        String auth = headers.getFirst(HttpHeaders.AUTHORIZATION);
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return auth.substring(7).trim();
        }
        String customHeader = headers.getFirst("x-api-key");
        return customHeader != null ? customHeader.trim() : null;
    }

    private Mono<Void> rejectUnauthorized(
            ServerWebExchange exchange,
            String keyPrefix,
            String code,
            String message
    ) {
        String requestId = GatewayExchangeAttributes.getRequestId(exchange);
        long latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - GatewayExchangeAttributes.getStartNanos(exchange));

        auditLogAsyncService.enqueue(new RequestAuditLog(
                null,
                requestId,
                GatewayExchangeAttributes.getTraceId(exchange),
                null,
                null,
                keyPrefix,
                null,
                null,
                null,
                false,
                false,
                false,
                HttpStatus.UNAUTHORIZED.value(),
                FinishReason.GATEWAY_ERROR.name(),
                null,
                latencyMs,
                0,
                0,
                0,
                BigDecimal.ZERO,
                code,
                message,
                GatewayExchangeAttributes.resolveClientIp(exchange),
                LocalDateTime.now()
        ));

        exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);

        byte[] payload;
        try {
            payload = objectMapper.writeValueAsBytes(
                    ApiErrorResponse.of(message, "authentication_error", code, requestId));
        } catch (Exception ex) {
            payload = ("{\"error\":{\"message\":\"Unauthorized\",\"type\":\"authentication_error\",\"code\":\""
                    + code + "\"}}").getBytes(StandardCharsets.UTF_8);
        }
        DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(payload);
        return exchange.getResponse().writeWith(Mono.just(buffer));
    }
}
