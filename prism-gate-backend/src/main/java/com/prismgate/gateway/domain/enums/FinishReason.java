package com.prismgate.gateway.domain.enums;

/**
 * 代理请求结束原因分类，用于审计日志与 SLO 指标分析。
 */
public enum FinishReason {
    COMPLETE,
    CLIENT_CANCELLED,
    UPSTREAM_ERROR,
    GATEWAY_ERROR
}
