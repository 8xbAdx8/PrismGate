package com.prismgate.mockllm.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.mockllm.config.MockLlmProperties;
import com.prismgate.mockllm.domain.ChatCompletionRequest;
import com.prismgate.mockllm.service.FaultInjectionService;
import com.prismgate.mockllm.service.MockCompletionService;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容推理接口控制器。
 * 流式响应通过 ServerHttpResponse.writeAndFlushWith 直写原始 UTF-8 SSE 帧，100% 兼容 OpenAI 原生协议。
 */
@RestController
@RequestMapping("/v1")
public class OpenAiMockController {

    private static final MediaType TEXT_EVENT_STREAM_UTF8 = new MediaType("text", "event-stream", StandardCharsets.UTF_8);

    private final MockLlmProperties properties;
    private final FaultInjectionService faultInjectionService;
    private final MockCompletionService completionService;
    private final ObjectMapper objectMapper;

    public OpenAiMockController(
            MockLlmProperties properties,
            FaultInjectionService faultInjectionService,
            MockCompletionService completionService,
            ObjectMapper objectMapper
    ) {
        this.properties = properties;
        this.faultInjectionService = faultInjectionService;
        this.completionService = completionService;
        this.objectMapper = objectMapper;
    }

    @PostMapping("/chat/completions")
    public Mono<Void> chatCompletions(
            @RequestBody ChatCompletionRequest request,
            ServerWebExchange exchange
    ) {
        faultInjectionService.recordLastRequest(request);
        HttpHeaders headers = exchange.getRequest().getHeaders();
        ServerHttpResponse response = exchange.getResponse();
        FaultInjectionService.EffectivePlan plan = faultInjectionService.resolvePlan(headers);

        if (plan.shouldFailImmediately()) {
            HttpStatus status = HttpStatus.resolve(plan.errorStatus());
            HttpStatus finalStatus = status != null ? status : HttpStatus.SERVICE_UNAVAILABLE;
            Map<String, Object> errorBody = Map.of(
                    "error", Map.of(
                            "message", plan.errorMessage(),
                            "type", "upstream_mock_error",
                            "code", "mock_status_" + finalStatus.value()
                    )
            );
            Mono<Void> writeError = Mono.defer(() -> {
                response.setStatusCode(finalStatus);
                response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                response.getHeaders().set("X-Mock-Node-Id", properties.nodeId());
                return writeJson(response, errorBody);
            });
            return plan.hangMs() > 0
                    ? Mono.delay(Duration.ofMillis(plan.hangMs())).then(writeError)
                    : writeError;
        }

        if (request.isStreamEnabled()) {
            response.setStatusCode(HttpStatus.OK);
            response.getHeaders().setContentType(TEXT_EVENT_STREAM_UTF8);
            response.getHeaders().setCacheControl("no-cache, no-transform");
            response.getHeaders().set("X-Accel-Buffering", "no");
            response.getHeaders().set("X-Mock-Node-Id", properties.nodeId());

            Flux<DataBuffer> sseBuffers = completionService.generateStream(request, plan)
                    .map(event -> response.bufferFactory().wrap(event.getBytes(StandardCharsets.UTF_8)));
            return response.writeAndFlushWith(sseBuffers.map(Mono::just));
        }

        return completionService.generateCompletion(request, plan)
                .flatMap(body -> {
                    response.setStatusCode(HttpStatus.OK);
                    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
                    response.getHeaders().set("X-Mock-Node-Id", properties.nodeId());
                    return writeJson(response, body);
                });
    }

    @GetMapping("/models")
    public Mono<Map<String, Object>> listModels() {
        long now = Instant.now().getEpochSecond();
        List<Map<String, Object>> models = List.of(
                modelItem("mock-gpt-4o-mini-" + suffix(), now),
                modelItem("mock-gpt-4o-" + suffix(), now),
                modelItem("mock-deepseek-v3-" + suffix(), now)
        );
        return Mono.just(Map.of(
                "object", "list",
                "node_id", properties.nodeId(),
                "data", models
        ));
    }

    private Mono<Void> writeJson(ServerHttpResponse response, Object payload) {
        try {
            byte[] bytes = objectMapper.writeValueAsBytes(payload);
            return response.writeWith(Mono.just(response.bufferFactory().wrap(bytes)));
        } catch (Exception e) {
            return Mono.error(e);
        }
    }

    private Map<String, Object> modelItem(String id, long created) {
        return Map.of(
                "id", id,
                "object", "model",
                "created", created,
                "owned_by", properties.nodeId()
        );
    }

    private String suffix() {
        return properties.nodeId().contains("backup") ? "backup" : "primary";
    }
}
