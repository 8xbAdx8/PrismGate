package com.prismgate.mockllm.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Mock LLM 节点基础配置。
 */
@ConfigurationProperties(prefix = "mock-llm")
public record MockLlmProperties(
        String nodeId,
        String providerName,
        long defaultTtftMs,
        long defaultChunkDelayMs
) {
    public MockLlmProperties {
        if (nodeId == null || nodeId.isBlank()) {
            nodeId = "mock-llm-primary";
        }
        if (providerName == null || providerName.isBlank()) {
            providerName = "Mock OpenAI Primary";
        }
        if (defaultTtftMs < 0) {
            defaultTtftMs = 80;
        }
        if (defaultChunkDelayMs < 0) {
            defaultChunkDelayMs = 25;
        }
    }
}
