package com.prismgate.gateway.dataplane;

import com.prismgate.gateway.domain.entity.Tenant;
import org.springframework.web.server.ServerWebExchange;

import java.net.InetSocketAddress;

/**
 * 网关请求上下文 Attribute 键名与响应头常量。
 */
public final class GatewayExchangeAttributes {

    public static final String HEADER_REQUEST_ID = "X-Request-Id";
    public static final String HEADER_TRACE_ID = "X-Trace-Id";
    public static final String HEADER_PROVIDER = "X-PrismGate-Provider";
    public static final String HEADER_UPSTREAM_MODEL = "X-PrismGate-Upstream-Model";
    public static final String HEADER_FALLBACK = "X-Prism-Fallback";
    public static final String HEADER_CACHE = "X-Prism-Cache";
    public static final String HEADER_PII_REDACTED = "X-Prism-PII-Redacted";
    public static final String HEADER_RETRY_AFTER = "Retry-After";
    public static final String HEADER_REMAINING_RPM = "X-RateLimit-Remaining-RPM";
    public static final String HEADER_REMAINING_TPM = "X-RateLimit-Remaining-TPM";

    public static final String ATTR_REQUEST_ID = "prismgate.requestId";
    public static final String ATTR_TRACE_ID = "prismgate.traceId";
    public static final String ATTR_TENANT = "prismgate.tenant";
    public static final String ATTR_START_NANOS = "prismgate.startNanos";

    private GatewayExchangeAttributes() {
    }

    public static String getRequestId(ServerWebExchange exchange) {
        Object val = exchange.getAttribute(ATTR_REQUEST_ID);
        return val != null ? val.toString() : "req-unknown";
    }

    public static String getTraceId(ServerWebExchange exchange) {
        Object val = exchange.getAttribute(ATTR_TRACE_ID);
        return val != null ? val.toString() : null;
    }

    public static Tenant getTenant(ServerWebExchange exchange) {
        return exchange.getAttribute(ATTR_TENANT);
    }

    public static long getStartNanos(ServerWebExchange exchange) {
        Long start = exchange.getAttribute(ATTR_START_NANOS);
        return start != null ? start : System.nanoTime();
    }

    public static String resolveClientIp(ServerWebExchange exchange) {
        String forwardedFor = exchange.getRequest().getHeaders().getFirst("X-Forwarded-For");
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            int commaIdx = forwardedFor.indexOf(',');
            return (commaIdx > 0 ? forwardedFor.substring(0, commaIdx) : forwardedFor).trim();
        }
        InetSocketAddress remoteAddress = exchange.getRequest().getRemoteAddress();
        if (remoteAddress != null && remoteAddress.getAddress() != null) {
            return remoteAddress.getAddress().getHostAddress();
        }
        return "unknown";
    }
}
