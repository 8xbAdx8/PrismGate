package com.prismgate.mockllm.domain;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * 动态故障与延迟注入规则（兼容 /mock/fault 与 /mock/config）。
 *
 * @param enabled         是否启用全局故障注入（若 errorRate > 0 或 hangRate > 0 将自动视为启用）
 * @param errorRate       随机错误触发概率（0.0 ~ 1.0）
 * @param errorStatus     返回的 HTTP 状态码（如 429 / 500 / 503）
 * @param errorMessage    返回的错误描述
 * @param ttftMs          首字延迟覆写（毫秒，null 表示沿用默认配置）
 * @param chunkDelayMs    分片吐字间隔覆写（毫秒，null 表示沿用默认配置）
 * @param failAfterChunks 流式输出指定分片数后模拟异常中断（null 或 <=0 表示不中断）
 * @param hangMs          请求前人为挂起时间（毫秒，用于测试 Pre-TTFT 超时）
 * @param hangRate        随机挂起超时概率（0.0 ~ 1.0，命中时默认挂起 hangMs 或 12000ms）
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record FaultInjectionRule(
        Boolean enabled,
        double errorRate,
        int errorStatus,
        String errorMessage,
        Long ttftMs,
        Long chunkDelayMs,
        Integer failAfterChunks,
        Long hangMs,
        double hangRate
) {
    public boolean isEnabled() {
        return Boolean.TRUE.equals(enabled);
    }

    public static FaultInjectionRule disabled() {
        return new FaultInjectionRule(false, 0.0, 503, "Injected upstream fault", null, null, null, 0L, 0.0);
    }
}
