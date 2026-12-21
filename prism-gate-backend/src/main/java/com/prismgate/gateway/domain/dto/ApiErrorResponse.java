package com.prismgate.gateway.domain.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 兼容 OpenAI 规范的统一网关错误响应体。
 */
public record ApiErrorResponse(ErrorDetail error) {

    public static ApiErrorResponse of(String message, String type, String code, String requestId) {
        return new ApiErrorResponse(new ErrorDetail(message, type, code, requestId));
    }

    public record ErrorDetail(
            String message,
            String type,
            String code,
            @JsonProperty("request_id") String requestId
    ) {
    }
}
