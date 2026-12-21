package com.prismgate.gateway.dataplane;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.util.UUID;

/**
 * 全局请求标识与链路追踪过滤器。
 * 为所有入站请求分配唯一 RequestId / TraceId，并写入响应头。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestIdWebFilter implements WebFilter {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String external = exchange.getRequest().getHeaders().getFirst(GatewayExchangeAttributes.HEADER_REQUEST_ID);
        String requestId = "req-" + UUID.randomUUID();
        String traceId = exchange.getRequest().getHeaders().getFirst(GatewayExchangeAttributes.HEADER_TRACE_ID);
        if (traceId == null) traceId = external;
        if (traceId == null || !traceId.matches("[A-Za-z0-9_-]{1,64}")) {
            traceId = UUID.randomUUID().toString().replace("-", "");
        }

        exchange.getAttributes().put(GatewayExchangeAttributes.ATTR_REQUEST_ID, requestId);
        exchange.getAttributes().put(GatewayExchangeAttributes.ATTR_TRACE_ID, traceId);
        exchange.getAttributes().put(GatewayExchangeAttributes.ATTR_START_NANOS, System.nanoTime());

        exchange.getResponse().getHeaders().set(GatewayExchangeAttributes.HEADER_REQUEST_ID, requestId);
        exchange.getResponse().getHeaders().set(GatewayExchangeAttributes.HEADER_TRACE_ID, traceId);

        return chain.filter(exchange);
    }
}
