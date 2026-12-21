package com.prismgate.mockllm.controller;

import com.prismgate.mockllm.config.MockLlmProperties;
import com.prismgate.mockllm.domain.ChatCompletionRequest;
import com.prismgate.mockllm.domain.FaultInjectionRule;
import com.prismgate.mockllm.service.FaultInjectionService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Mock LLM 动态故障注入与请求检查控制面接口（兼容 /mock/fault 与 /mock/config）。
 */
@RestController
@RequestMapping({"/mock/fault", "/mock/config"})
public class FaultAdminController {

    private final MockLlmProperties properties;
    private final FaultInjectionService faultInjectionService;

    public FaultAdminController(MockLlmProperties properties, FaultInjectionService faultInjectionService) {
        this.properties = properties;
        this.faultInjectionService = faultInjectionService;
    }

    @GetMapping
    public Mono<Map<String, Object>> getRule() {
        return Mono.just(Map.of(
                "nodeId", properties.nodeId(),
                "providerName", properties.providerName(),
                "rule", faultInjectionService.getCurrentRule()
        ));
    }

    @PostMapping
    public Mono<Map<String, Object>> updateRule(@RequestBody FaultInjectionRule rule) {
        FaultInjectionRule updated = faultInjectionService.updateRule(rule);
        return Mono.just(Map.of(
                "nodeId", properties.nodeId(),
                "rule", updated
        ));
    }

    @DeleteMapping
    public Mono<Map<String, Object>> resetRule() {
        FaultInjectionRule reset = faultInjectionService.reset();
        return Mono.just(Map.of(
                "nodeId", properties.nodeId(),
                "rule", reset
        ));
    }

    @GetMapping("/last-request")
    public Mono<Map<String, Object>> getLastRequest() {
        ChatCompletionRequest last = faultInjectionService.getLastReceivedRequest();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("nodeId", properties.nodeId());
        resp.put("lastRequest", last);
        return Mono.just(resp);
    }
}
