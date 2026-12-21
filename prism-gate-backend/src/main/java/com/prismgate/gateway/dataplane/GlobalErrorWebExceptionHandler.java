package com.prismgate.gateway.dataplane;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.gateway.domain.dto.ApiErrorResponse;
import com.prismgate.gateway.domain.dto.ApiResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

/**
 * 全局响应式异常兜底处理器，统一输出 OpenAI 兼容错误 JSON。
 */
@Component
@Order(-2)
public class GlobalErrorWebExceptionHandler implements ErrorWebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalErrorWebExceptionHandler.class);

    private final ObjectMapper objectMapper;

    public GlobalErrorWebExceptionHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        if (exchange.getResponse().isCommitted()) {
            return Mono.error(ex);
        }

        HttpStatusCode status = HttpStatus.INTERNAL_SERVER_ERROR;
        String errorType = "gateway_internal_error";
        String errorCode = "internal_error";
        String message = "网关内部异常，请通过请求 ID 联系管理员";

        if (ex instanceof ResponseStatusException rse) {
            status = rse.getStatusCode();
            errorType = status.is4xxClientError() ? "invalid_request_error" : "gateway_error";
            errorCode = "http_" + status.value();
            if (rse.getReason() != null) {
                message = rse.getReason();
            }
        } else {
            log.error("网关未捕获异常 [requestId={}]: {}",
                    GatewayExchangeAttributes.getRequestId(exchange), ex.getMessage(), ex);
        }

        exchange.getResponse().setStatusCode(status);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);

        String requestId = GatewayExchangeAttributes.getRequestId(exchange);
        String path = exchange.getRequest().getPath().value();
        byte[] bytes;
        try {
            if (path.startsWith("/api/admin/")) {
                bytes = objectMapper.writeValueAsBytes(ApiResponse.fail(status.value(), message));
            } else {
                bytes = objectMapper.writeValueAsBytes(ApiErrorResponse.of(message, errorType, errorCode, requestId));
            }
        } catch (Exception ignored) {
            bytes = ("{\"error\":{\"message\":\"Internal Gateway Error\",\"type\":\"gateway_internal_error\"}}")
                    .getBytes(StandardCharsets.UTF_8);
        }
        DataBuffer buffer = exchange.getResponse().bufferFactory().wrap(bytes);
        return exchange.getResponse().writeWith(Mono.just(buffer));
    }
}
