package com.prismgate.gateway.domain.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.prismgate.gateway.domain.enums.EntityStatus;

import java.time.LocalDateTime;

/**
 * 上游大模型供应商节点领域实体（映射 pg_upstream_provider）。
 */
public record UpstreamProvider(
        Long id,
        String providerCode,
        String providerName,
        String protocol,
        String baseUrl,
        @JsonIgnore String apiKey,
        int weight,
        int priority,
        int connectTimeoutMs,
        int readTimeoutMs,
        int maxConnections,
        EntityStatus status,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
    public String apiRoot() {
        String root = normalizedBaseUrl();
        if (root.endsWith("/v1")) return root;
        return root + ("AZURE_OPENAI".equals(protocol) ? "/openai/v1" : "/v1");
    }

    public boolean isEnabled() {
        return status != null && status.isEnabled();
    }

    /**
     * 规范化基础 URL（去掉末尾斜杠，防止拼接路径双斜杠）。
     */
    public String normalizedBaseUrl() {
        if (baseUrl == null) {
            return "";
        }
        return baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    }
}
