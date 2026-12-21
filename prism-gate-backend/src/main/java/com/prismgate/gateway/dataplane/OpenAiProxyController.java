package com.prismgate.gateway.dataplane;

import com.prismgate.gateway.service.ConfigCacheService;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * OpenAI 兼容数据面入口控制器 (/v1/**)。
 * 全链路 100% 非阻塞，严禁任何同步阻塞调用。
 */
@RestController
@RequestMapping("/v1")
public class OpenAiProxyController {

    private final ChatProxyService chatProxyService;
    private final ConfigCacheService configCacheService;

    public OpenAiProxyController(ChatProxyService chatProxyService, ConfigCacheService configCacheService) {
        this.chatProxyService = chatProxyService;
        this.configCacheService = configCacheService;
    }

    @PostMapping(value = "/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Void> chatCompletions(ServerWebExchange exchange) {
        return DataBufferUtils.join(exchange.getRequest().getBody(), 4 * 1024 * 1024)
                .onErrorMap(org.springframework.core.io.buffer.DataBufferLimitException.class, e ->
                        new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.PAYLOAD_TOO_LARGE))
                .defaultIfEmpty(exchange.getResponse().bufferFactory().wrap(new byte[0]))
                .flatMap(buffer -> {
                    byte[] bytes = new byte[buffer.readableByteCount()];
                    buffer.read(bytes);
                    DataBufferUtils.release(buffer);
                    return chatProxyService.proxyChatCompletions(exchange, bytes);
                });
    }

    @GetMapping("/models")
    public Mono<Map<String, Object>> listModels() {
        long now = Instant.now().getEpochSecond();
        List<Map<String, Object>> data = configCacheService.getCachedLogicalModels().stream()
                .map(modelId -> Map.<String, Object>of(
                        "id", modelId,
                        "object", "model",
                        "created", now,
                        "owned_by", "prismgate"
                ))
                .toList();
        return Mono.just(Map.of(
                "object", "list",
                "data", data
        ));
    }
}
