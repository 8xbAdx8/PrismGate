package com.prismgate.mockllm.domain;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * 兼容 OpenAI /v1/chat/completions 的请求模型。
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ChatCompletionRequest(
        String model,
        List<Message> messages,
        Boolean stream,
        @JsonProperty("stream_options") StreamOptions streamOptions,
        @JsonProperty("max_tokens") Integer maxTokens
) {
    public boolean isStreamEnabled() {
        return Boolean.TRUE.equals(stream);
    }

    public boolean includeUsageInStream() {
        return streamOptions == null || streamOptions.includeUsage() == null || Boolean.TRUE.equals(streamOptions.includeUsage());
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Message(String role, Object content) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record StreamOptions(@JsonProperty("include_usage") Boolean includeUsage) {
    }
}
