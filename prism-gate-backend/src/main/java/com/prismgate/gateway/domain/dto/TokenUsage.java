package com.prismgate.gateway.domain.dto;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Token 用量统计与费用估算值对象。
 */
public record TokenUsage(
        int promptTokens,
        int completionTokens,
        int totalTokens
) {
    public static final TokenUsage ZERO = new TokenUsage(0, 0, 0);

    public BigDecimal calculateCostUsd(BigDecimal inputPricePer1k, BigDecimal outputPricePer1k) {
        BigDecimal inPrice = inputPricePer1k != null ? inputPricePer1k : BigDecimal.ZERO;
        BigDecimal outPrice = outputPricePer1k != null ? outputPricePer1k : BigDecimal.ZERO;
        BigDecimal thousand = BigDecimal.valueOf(1000);
        BigDecimal inputCost = BigDecimal.valueOf(promptTokens).multiply(inPrice).divide(thousand, 6, RoundingMode.HALF_UP);
        BigDecimal outputCost = BigDecimal.valueOf(completionTokens).multiply(outPrice).divide(thousand, 6, RoundingMode.HALF_UP);
        return inputCost.add(outputCost);
    }
}
