package com.prismgate.mockllm.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.mockllm.config.MockLlmProperties;
import com.prismgate.mockllm.domain.ChatCompletionRequest;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 零阻塞 Mock LLM 推理生成服务。
 * 模拟 OpenAI 标准非流式响应与 SSE 逐分片吐字响应。
 */
@Service
public class MockCompletionService {

    private final MockLlmProperties properties;
    private final ObjectMapper objectMapper;

    public MockCompletionService(MockLlmProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /**
     * 构造非流式 OpenAI chat.completion 响应。
     */
    public Mono<Map<String, Object>> generateCompletion(
            ChatCompletionRequest request,
            FaultInjectionService.EffectivePlan plan
    ) {
        String model = resolveModel(request);
        String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        long created = Instant.now().getEpochSecond();
        List<String> chunks = buildMockChunks(request, model);
        String fullContent = String.join("", chunks);

        int promptTokens = estimatePromptTokens(request);
        int completionTokens = Math.max(chunks.size() * 2, fullContent.length() / 2);
        int totalTokens = promptTokens + completionTokens;

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("id", completionId);
        response.put("object", "chat.completion");
        response.put("created", created);
        response.put("model", model);
        response.put("system_fingerprint", properties.nodeId());
        response.put("choices", List.of(Map.of(
                "index", 0,
                "message", Map.of(
                        "role", "assistant",
                        "content", fullContent
                ),
                "finish_reason", "stop"
        )));
        response.put("usage", Map.of(
                "prompt_tokens", promptTokens,
                "completion_tokens", completionTokens,
                "total_tokens", totalTokens
        ));

        long totalDelay = plan.hangMs() + plan.ttftMs();
        return totalDelay > 0
                ? Mono.delay(Duration.ofMillis(totalDelay)).thenReturn(response)
                : Mono.just(response);
    }

    /**
     * 构造 OpenAI 兼容 SSE 流式响应（每条事件均符合 "data: {...}\n\n" 规范）。
     */
    public Flux<String> generateStream(
            ChatCompletionRequest request,
            FaultInjectionService.EffectivePlan plan
    ) {
        String model = resolveModel(request);
        String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        long created = Instant.now().getEpochSecond();
        List<String> chunks = buildMockChunks(request, model);

        int promptTokens = estimatePromptTokens(request);
        String fullContent = String.join("", chunks);
        int completionTokens = Math.max(chunks.size() * 2, fullContent.length() / 2);
        int totalTokens = promptTokens + completionTokens;

        List<String> events = new ArrayList<>(chunks.size() + 4);
        // 首个 chunk：声明 assistant 角色
        events.add(formatSseEvent(buildChunkPayload(completionId, created, model,
                Map.of("role", "assistant", "content", ""), null, null)));

        // 正文分片 chunks
        for (String piece : chunks) {
            events.add(formatSseEvent(buildChunkPayload(completionId, created, model,
                    Map.of("content", piece), null, null)));
        }

        // 结束标记 chunk（finish_reason = stop）
        events.add(formatSseEvent(buildChunkPayload(completionId, created, model,
                Map.of(), "stop", null)));

        // usage 统计 chunk（OpenAI stream_options.include_usage 协议）
        if (request.includeUsageInStream()) {
            Map<String, Object> usage = Map.of(
                    "prompt_tokens", promptTokens,
                    "completion_tokens", completionTokens,
                    "total_tokens", totalTokens
            );
            events.add(formatSseEvent(buildUsageChunkPayload(completionId, created, model, usage)));
        }

        // 标准结束哨兵
        events.add("data: [DONE]\n\n");

        long initialDelay = plan.hangMs() + plan.ttftMs();
        long chunkDelay = plan.chunkDelayMs();
        Integer failAfter = plan.failAfterChunks();

        Flux<String> emittedFlux = Flux.range(0, events.size())
                .concatMap(index -> {
                    if (failAfter != null && failAfter > 0 && index >= failAfter) {
                        return Mono.error(new IllegalStateException(
                                "Simulated mid-stream disconnect after " + failAfter + " chunks on " + properties.nodeId()));
                    }
                    String event = events.get(index);
                    if (index == 0) {
                        return initialDelay > 0
                                ? Mono.delay(Duration.ofMillis(initialDelay)).thenReturn(event)
                                : Mono.just(event);
                    }
                    return chunkDelay > 0
                            ? Mono.delay(Duration.ofMillis(chunkDelay)).thenReturn(event)
                            : Mono.just(event);
                });

        return emittedFlux;
    }

    private Map<String, Object> buildChunkPayload(
            String id,
            long created,
            String model,
            Map<String, Object> delta,
            String finishReason,
            Map<String, Object> usage
    ) {
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finishReason);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", id);
        payload.put("object", "chat.completion.chunk");
        payload.put("created", created);
        payload.put("model", model);
        payload.put("system_fingerprint", properties.nodeId());
        payload.put("choices", List.of(choice));
        if (usage != null) {
            payload.put("usage", usage);
        }
        return payload;
    }

    private Map<String, Object> buildUsageChunkPayload(
            String id,
            long created,
            String model,
            Map<String, Object> usage
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", id);
        payload.put("object", "chat.completion.chunk");
        payload.put("created", created);
        payload.put("model", model);
        payload.put("system_fingerprint", properties.nodeId());
        payload.put("choices", List.of());
        payload.put("usage", usage);
        return payload;
    }

    private String formatSseEvent(Map<String, Object> payload) {
        try {
            return "data: " + objectMapper.writeValueAsString(payload) + "\n\n";
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("序列化 Mock SSE 分片失败", e);
        }
    }

    private List<String> buildMockChunks(ChatCompletionRequest request, String model) {
        String userPrompt = extractLastUserPrompt(request);
        String summaryPrompt = userPrompt.length() > 36 ? userPrompt.substring(0, 36) + "..." : userPrompt;
        return List.of(
                "[", properties.nodeId(), " | ", model, "] ",
                "收到请求：", summaryPrompt, "。",
                "PrismGate ", "非阻塞 ", "SSE ", "流式代理", "运行正常，",
                "当前分片由 ", "Reactor Netty ", "零阻塞逐块吐字返回。"
        );
    }

    private String extractLastUserPrompt(ChatCompletionRequest request) {
        if (request == null || request.messages() == null || request.messages().isEmpty()) {
            return "Hello PrismGate";
        }
        for (int i = request.messages().size() - 1; i >= 0; i--) {
            ChatCompletionRequest.Message msg = request.messages().get(i);
            if (msg != null && msg.content() != null) {
                String text = msg.content().toString().trim();
                if (!text.isEmpty()) {
                    return text;
                }
            }
        }
        return "Hello PrismGate";
    }

    private int estimatePromptTokens(ChatCompletionRequest request) {
        if (request == null || request.messages() == null) {
            return 8;
        }
        int chars = 0;
        for (ChatCompletionRequest.Message m : request.messages()) {
            if (m != null && m.content() != null) {
                chars += m.content().toString().length();
            }
        }
        return Math.max(8, chars / 2 + 6);
    }

    private String resolveModel(ChatCompletionRequest request) {
        if (request != null && request.model() != null && !request.model().isBlank()) {
            return request.model();
        }
        return "mock-gpt-4o-mini";
    }
}
