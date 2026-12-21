package com.prismgate.mockllm.service;

import com.prismgate.mockllm.config.MockLlmProperties;
import com.prismgate.mockllm.domain.ChatCompletionRequest;
import com.prismgate.mockllm.domain.FaultInjectionRule;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 故障注入规则管理与单次请求决策服务。
 * 支持 /mock/fault 与 /mock/config 全局动态配置、单次请求 Header 覆写，并记录最近一次收到的请求便于脱敏验收。
 */
@Service
public class FaultInjectionService {

    public static final String HEADER_TTFT_MS = "X-Mock-TTFT-Ms";
    public static final String HEADER_CHUNK_DELAY_MS = "X-Mock-Chunk-Delay-Ms";
    public static final String HEADER_ERROR_STATUS = "X-Mock-Error-Status";
    public static final String HEADER_FAIL_AFTER_CHUNKS = "X-Mock-Fail-After-Chunks";
    public static final String HEADER_HANG_MS = "X-Mock-Hang-Ms";

    private static final long DEFAULT_HANG_RATE_DURATION_MS = 12000L;

    private final MockLlmProperties properties;
    private final AtomicReference<FaultInjectionRule> activeRule = new AtomicReference<>(FaultInjectionRule.disabled());
    private final AtomicReference<ChatCompletionRequest> lastReceivedRequest = new AtomicReference<>();

    public FaultInjectionService(MockLlmProperties properties) {
        this.properties = properties;
    }

    public FaultInjectionRule getCurrentRule() {
        return activeRule.get();
    }

    public void recordLastRequest(ChatCompletionRequest request) {
        lastReceivedRequest.set(request);
    }

    public ChatCompletionRequest getLastReceivedRequest() {
        return lastReceivedRequest.get();
    }

    public FaultInjectionRule updateRule(FaultInjectionRule rule) {
        if (rule == null) {
            return reset();
        }
        double safeErrorRate = Math.max(0.0, Math.min(1.0, rule.errorRate()));
        double safeHangRate = Math.max(0.0, Math.min(1.0, rule.hangRate()));
        long safeHangMs = rule.hangMs() != null && rule.hangMs() > 0 ? rule.hangMs() : 0L;

        // 兼容直接 POST {"errorRate": 1.0} 或 {"hangRate": 1.0} 而不显式传 enabled 字段的调用方式
        boolean effectiveEnabled = rule.enabled() != null
                ? rule.enabled()
                : (safeErrorRate > 0.0 || safeHangRate > 0.0 || safeHangMs > 0L
                || rule.ttftMs() != null || rule.chunkDelayMs() != null
                || (rule.failAfterChunks() != null && rule.failAfterChunks() > 0));

        FaultInjectionRule sanitized = new FaultInjectionRule(
                effectiveEnabled,
                safeErrorRate,
                rule.errorStatus() > 0 ? rule.errorStatus() : 503,
                rule.errorMessage() != null && !rule.errorMessage().isBlank()
                        ? rule.errorMessage()
                        : "Injected upstream fault from " + properties.nodeId(),
                rule.ttftMs(),
                rule.chunkDelayMs(),
                rule.failAfterChunks(),
                safeHangMs,
                safeHangRate
        );
        activeRule.set(sanitized);
        return sanitized;
    }

    public FaultInjectionRule reset() {
        FaultInjectionRule disabled = FaultInjectionRule.disabled();
        activeRule.set(disabled);
        return disabled;
    }

    /**
     * 综合全局规则与单次请求 Header，计算本次请求的执行计划。
     */
    public EffectivePlan resolvePlan(HttpHeaders headers) {
        FaultInjectionRule global = activeRule.get();

        long ttftMs = global.isEnabled() && global.ttftMs() != null
                ? Math.max(0, global.ttftMs())
                : properties.defaultTtftMs();
        long chunkDelayMs = global.isEnabled() && global.chunkDelayMs() != null
                ? Math.max(0, global.chunkDelayMs())
                : properties.defaultChunkDelayMs();
        long hangMs = global.isEnabled() && global.hangMs() != null
                ? Math.max(0, global.hangMs())
                : 0L;
        if (global.isEnabled() && global.hangRate() > 0.0) {
            if (global.hangRate() >= 1.0 || ThreadLocalRandom.current().nextDouble() < global.hangRate()) {
                hangMs = Math.max(hangMs, DEFAULT_HANG_RATE_DURATION_MS);
            }
        }

        Integer failAfterChunks = global.isEnabled() ? global.failAfterChunks() : null;

        Integer errorStatus = null;
        String errorMessage = null;
        if (global.isEnabled() && global.errorRate() > 0.0) {
            if (global.errorRate() >= 1.0 || ThreadLocalRandom.current().nextDouble() < global.errorRate()) {
                errorStatus = global.errorStatus();
                errorMessage = global.errorMessage();
            }
        }

        Long headerTtft = parseLongHeader(headers, HEADER_TTFT_MS);
        if (headerTtft != null) {
            ttftMs = Math.max(0, headerTtft);
        }
        Long headerChunkDelay = parseLongHeader(headers, HEADER_CHUNK_DELAY_MS);
        if (headerChunkDelay != null) {
            chunkDelayMs = Math.max(0, headerChunkDelay);
        }
        Long headerHang = parseLongHeader(headers, HEADER_HANG_MS);
        if (headerHang != null) {
            hangMs = Math.max(0, headerHang);
        }
        Integer headerFailAfter = parseIntHeader(headers, HEADER_FAIL_AFTER_CHUNKS);
        if (headerFailAfter != null) {
            failAfterChunks = headerFailAfter;
        }
        Integer headerErrorStatus = parseIntHeader(headers, HEADER_ERROR_STATUS);
        if (headerErrorStatus != null && headerErrorStatus >= 400) {
            errorStatus = headerErrorStatus;
            errorMessage = "Header-injected upstream error (" + headerErrorStatus + ") from " + properties.nodeId();
        }

        return new EffectivePlan(ttftMs, chunkDelayMs, hangMs, failAfterChunks, errorStatus, errorMessage);
    }

    private Long parseLongHeader(HttpHeaders headers, String name) {
        String raw = headers.getFirst(name);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private Integer parseIntHeader(HttpHeaders headers, String name) {
        String raw = headers.getFirst(name);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public record EffectivePlan(
            long ttftMs,
            long chunkDelayMs,
            long hangMs,
            Integer failAfterChunks,
            Integer errorStatus,
            String errorMessage
    ) {
        public boolean shouldFailImmediately() {
            return errorStatus != null && errorStatus >= 400;
        }
    }
}
