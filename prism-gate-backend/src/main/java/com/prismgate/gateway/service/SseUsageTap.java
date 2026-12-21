package com.prismgate.gateway.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.gateway.domain.dto.TokenUsage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBuffer;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * 零侵入、零缓冲积压的 SSE 流式旁路嗅探器。
 * 仅以只读方式扫描流经的 DataBuffer 字节切片，绝不修改 readPosition 或释放底层 ByteBuf；
 * 支持从末尾含 "usage" 的 chunk 提取精准 Token 用量，并可按需在缓存未命中时捕获完整回答文本。
 */
public class SseUsageTap {

    private static final Logger log = LoggerFactory.getLogger(SseUsageTap.class);
    private static final int MAX_LINE_BUFFER_CHARS = 128 * 1024;
    private static final int MAX_CAPTURED_CONTENT_CHARS = 256 * 1024;

    private final ObjectMapper objectMapper;
    private final int estimatedPromptTokens;
    private final boolean captureContent;
    private final java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
    private final java.io.ByteArrayOutputStream wire;
    private TokenUsage usage;
    private int chars;
    private boolean output, finished, done, invalid, overflow;

    public SseUsageTap(ObjectMapper mapper, int prompt) { this(mapper, prompt, false); }

    public SseUsageTap(ObjectMapper mapper, int prompt, boolean capture) {
        objectMapper = mapper;
        estimatedPromptTokens = Math.max(0, prompt);
        captureContent = capture;
        wire = capture ? new java.io.ByteArrayOutputStream() : null;
    }

    public synchronized boolean complete() { return done && !invalid; }
    public synchronized boolean ready() { return output || finished; }
    public synchronized boolean cacheable() {
        return captureContent && finished && complete() && !overflow && line.size() == 0;
    }
    public synchronized String replay() {
        if (!cacheable()) throw new IllegalStateException("Incomplete SSE");
        return wire.toString(StandardCharsets.UTF_8);
    }

    // Decode complete lines only. A UTF-8 code point may straddle multiple buffers.
    public synchronized void inspect(DataBuffer buffer) {
        try (var iterator = buffer.readableByteBuffers()) {
            while (iterator.hasNext()) {
                ByteBuffer slice = iterator.next();
                byte[] bytes = new byte[slice.remaining()];
                slice.get(bytes);
                if (wire != null && !overflow) {
                    if (wire.size() + bytes.length > MAX_CAPTURED_CONTENT_CHARS) overflow = true;
                    else wire.writeBytes(bytes);
                }
                for (byte value : bytes) {
                    if (value == 10) {
                        inspectLine(line.toString(StandardCharsets.UTF_8).trim());
                        line.reset();
                    } else if (line.size() < MAX_LINE_BUFFER_CHARS) line.write(value);
                    else invalid = true;
                }
            }
        }
    }

    private void inspectLine(String raw) {
        if (!raw.startsWith("data:")) return;
        String data = raw.substring(5).trim();
        if (data.isEmpty()) return;
        if (done) { invalid = true; return; }
        if ("[DONE]".equals(data)) { done = true; return; }
        try {
            JsonNode root = objectMapper.readTree(data);
            if (root.hasNonNull("error")) invalid = true;
            if (root.path("usage").isObject()) {
                var tokens = extractFromJsonResponse(objectMapper, data.getBytes(StandardCharsets.UTF_8));
                if (tokens.totalTokens() > 0) usage = tokens;
            }
            for (var choice : root.path("choices")) {
                JsonNode delta = choice.path("delta");
                String text = delta.path("content").asText("") + delta.path("reasoning_content").asText("");
                if (delta.hasNonNull("tool_calls") || delta.hasNonNull("function_call")
                        || delta.hasNonNull("refusal") || delta.hasNonNull("audio")) text += delta.toString();
                chars += text.length();
                output |= !text.isEmpty();
                finished |= choice.hasNonNull("finish_reason");
            }
        } catch (Exception ignored) {
            invalid = true;
        }
    }

    public synchronized TokenUsage resolveFinalUsage() {
        if (usage != null) return usage;
        if (!output && !finished) return TokenUsage.ZERO;
        int completion = (chars + 1) / 2;
        return new TokenUsage(estimatedPromptTokens, completion, estimatedPromptTokens + completion);
    }

    public static TokenUsage usageOrEstimate(ObjectMapper mapper, byte[] body, int prompt) {
        var actual = extractFromJsonResponse(mapper, body);
        if (actual.totalTokens() > 0) return actual;
        try {
            JsonNode choices = mapper.readTree(body).path("choices");
            if (choices.isEmpty()) return TokenUsage.ZERO;
            int chars = 0;
            for (var choice : choices) chars += choice.path("message").toString().length();
            int completion = (chars + 1) / 2;
            return new TokenUsage(prompt, completion, prompt + completion);
        } catch (Exception ignored) { return TokenUsage.ZERO; }
    }

    public static TokenUsage extractFromJsonResponse(ObjectMapper objectMapper, byte[] responseBytes) {
        if (responseBytes == null || responseBytes.length == 0) {
            return TokenUsage.ZERO;
        }
        try {
            JsonNode root = objectMapper.readTree(responseBytes);
            JsonNode usageNode = root.get("usage");
            if (usageNode != null && usageNode.isObject()) {
                int prompt = usageNode.path("prompt_tokens").asInt(0);
                int completion = usageNode.path("completion_tokens").asInt(0);
                int total = usageNode.path("total_tokens").asInt(prompt + completion);
                return new TokenUsage(prompt, completion, total);
            }
        } catch (Exception ignored) {
            // 容错返回 ZERO
        }
        return TokenUsage.ZERO;
    }
}
