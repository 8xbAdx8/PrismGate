package com.prismgate.gateway.service;

import com.prismgate.gateway.config.GatewayProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 渠道级 Pre-TTFT 滑动窗口三态熔断器（CLOSED -> OPEN -> HALF_OPEN）。
 * <ul>
 *   <li>滑动窗口：最近 30 秒按 1 秒槽位统计请求总数与失败数；</li>
 *   <li>触发条件：窗口请求数 >= 5 且失败率 >= 50%，或连续失败 >= 3 次；</li>
 *   <li>恢复探测：OPEN 持续 15 秒后切至 HALF_OPEN 放行 1 个探测请求，成功回 CLOSED，失败重回 OPEN；</li>
 *   <li>状态流转（尤其是进入 OPEN）异步写入 gateway_alert_event 告警表。</li>
 * </ul>
 */
@Service
public class ChannelCircuitBreaker {

    private static final Logger log = LoggerFactory.getLogger(ChannelCircuitBreaker.class);

    public enum State {
        CLOSED,
        OPEN,
        HALF_OPEN
    }

    private final GatewayProperties.CircuitBreakerProperties props;
    private final AlertEventAsyncService alertEventAsyncService;
    private final MeterRegistry meterRegistry;
    private final Map<String, ChannelBreakerState> states = new ConcurrentHashMap<>();

    public ChannelCircuitBreaker(
            GatewayProperties properties,
            AlertEventAsyncService alertEventAsyncService,
            MeterRegistry meterRegistry
    ) {
        this.props = properties.circuitBreaker();
        this.alertEventAsyncService = alertEventAsyncService;
        this.meterRegistry = meterRegistry;
    }

    /**
     * 判断该渠道当前是否允许发起请求（含 OPEN 到期转 HALF_OPEN 单探测放行）。
     */
    public boolean tryAcquirePermission(String providerCode) {
        if (providerCode == null || providerCode.isBlank()) {
            return true;
        }
        ChannelBreakerState breaker = states.computeIfAbsent(providerCode, code -> new ChannelBreakerState(code, props.windowSeconds()));
        long nowMs = System.currentTimeMillis();
        State transitionedTo = null;
        boolean allowed;

        synchronized (breaker) {
            if (breaker.state == State.CLOSED) {
                allowed = true;
            } else if (breaker.state == State.OPEN) {
                if (nowMs - breaker.openedAtMs >= props.openDurationMs()) {
                    breaker.state = State.HALF_OPEN;
                    breaker.probeInFlight = true;
                    breaker.lastStateChangeMs = nowMs;
                    transitionedTo = State.HALF_OPEN;
                    allowed = true;
                } else {
                    allowed = false;
                }
            } else {
                // HALF_OPEN：仅允许 1 个探测请求在途，防止恢复惊群
                if (!breaker.probeInFlight) {
                    breaker.probeInFlight = true;
                    allowed = true;
                } else {
                    allowed = false;
                }
            }
        }

        if (transitionedTo == State.HALF_OPEN) {
            log.info("渠道熔断器进入半开探测态: provider={}", providerCode);
            recordTransitionMetric(providerCode, State.OPEN, State.HALF_OPEN);
            alertEventAsyncService.emitAsync(
                    "CIRCUIT_BREAKER_HALF_OPEN",
                    "INFO",
                    providerCode,
                    null,
                    null,
                    "上游渠道 [" + providerCode + "] 熔断冷却期结束，进入 HALF_OPEN 半开探测态",
                    "{\"from\":\"OPEN\",\"to\":\"HALF_OPEN\"}"
            );
        }
        return allowed;
    }

    /**
     * 记录渠道 Pre-TTFT 成功（拿到有效首帧或非流式 2xx）。
     */
    public void releaseProbe(String providerCode) {
        var breaker = states.get(providerCode);
        if (breaker == null) return;
        synchronized (breaker) {
            if (breaker.state == State.HALF_OPEN) breaker.probeInFlight = false;
        }
    }

    public void recordSuccess(String providerCode) {
        if (providerCode == null || providerCode.isBlank()) {
            return;
        }
        ChannelBreakerState breaker = states.computeIfAbsent(providerCode, code -> new ChannelBreakerState(code, props.windowSeconds()));
        long nowMs = System.currentTimeMillis();
        State prevState;
        State newState;

        synchronized (breaker) {
            prevState = breaker.state;
            breaker.consecutiveFailures = 0;
            if (breaker.state == State.HALF_OPEN) {
                breaker.state = State.CLOSED;
                breaker.probeInFlight = false;
                breaker.resetBuckets();
                breaker.lastStateChangeMs = nowMs;
            }
            breaker.recordOutcome(nowMs, true);
            newState = breaker.state;
        }

        if (prevState != newState && newState == State.CLOSED) {
            log.info("渠道半开探测成功，熔断器恢复 CLOSED: provider={}", providerCode);
            recordTransitionMetric(providerCode, prevState, State.CLOSED);
            alertEventAsyncService.emitAsync(
                    "CIRCUIT_BREAKER_CLOSED",
                    "INFO",
                    providerCode,
                    null,
                    null,
                    "上游渠道 [" + providerCode + "] 半开探测成功，熔断器恢复 CLOSED 正常态",
                    "{\"from\":\"" + prevState + "\",\"to\":\"CLOSED\"}"
            );
        }
    }

    /**
     * 记录渠道 Pre-TTFT 失败（建连失败、429/5xx 或首字超时），按需触发熔断。
     */
    public void recordFailure(String providerCode, String requestId, String reason) {
        if (providerCode == null || providerCode.isBlank()) {
            return;
        }
        ChannelBreakerState breaker = states.computeIfAbsent(providerCode, code -> new ChannelBreakerState(code, props.windowSeconds()));
        long nowMs = System.currentTimeMillis();
        State prevState;
        State newState;
        WindowStats statsSnapshot;
        int consecutiveSnapshot;

        synchronized (breaker) {
            prevState = breaker.state;
            breaker.recordOutcome(nowMs, false);
            breaker.consecutiveFailures++;
            consecutiveSnapshot = breaker.consecutiveFailures;
            statsSnapshot = breaker.computeWindowStats(nowMs);

            if (breaker.state == State.HALF_OPEN) {
                breaker.state = State.OPEN;
                breaker.openedAtMs = nowMs;
                breaker.probeInFlight = false;
                breaker.lastStateChangeMs = nowMs;
            } else if (breaker.state == State.CLOSED) {
                boolean hitRateRule = statsSnapshot.total() >= props.minRequests()
                        && statsSnapshot.failureRate() >= props.failureRateThreshold();
                boolean hitConsecutiveRule = breaker.consecutiveFailures >= props.consecutiveFailureThreshold();
                if (hitRateRule || hitConsecutiveRule) {
                    breaker.state = State.OPEN;
                    breaker.openedAtMs = nowMs;
                    breaker.probeInFlight = false;
                    breaker.lastStateChangeMs = nowMs;
                }
            }
            newState = breaker.state;
        }

        if (prevState != newState && newState == State.OPEN) {
            String msg = String.format(
                    "上游渠道 [%s] 触发熔断进入 OPEN（窗口请求=%d, 失败=%d, 失败率=%.1f%%, 连续失败=%d, 原因=%s）",
                    providerCode, statsSnapshot.total(), statsSnapshot.failures(),
                    statsSnapshot.failureRate() * 100.0, consecutiveSnapshot, reason);
            log.warn(msg);
            recordTransitionMetric(providerCode, prevState, State.OPEN);
            String details = String.format(
                    "{\"from\":\"%s\",\"to\":\"OPEN\",\"windowTotal\":%d,\"windowFailures\":%d,\"failureRate\":%.4f,\"consecutiveFailures\":%d,\"openDurationMs\":%d}",
                    prevState, statsSnapshot.total(), statsSnapshot.failures(),
                    statsSnapshot.failureRate(), consecutiveSnapshot, props.openDurationMs());
            alertEventAsyncService.emitAsync(
                    "CIRCUIT_BREAKER_OPEN",
                    "CRITICAL",
                    providerCode,
                    null,
                    requestId,
                    msg,
                    details
            );
        }
    }

    /**
     * 手动重置指定渠道的熔断器至 CLOSED 状态（供运维控制面调用）。
     */
    public BreakerSnapshot reset(String providerCode) {
        return forceState(providerCode, State.CLOSED);
    }

    /**
     * 强制切换指定渠道的熔断器状态（CLOSED / OPEN / HALF_OPEN），用于 SRE 演练与运维干预。
     */
    public BreakerSnapshot forceState(String providerCode, State targetState) {
        State effectiveTarget = targetState != null ? targetState : State.CLOSED;
        ChannelBreakerState breaker = states.computeIfAbsent(providerCode, code -> new ChannelBreakerState(code, props.windowSeconds()));
        long nowMs = System.currentTimeMillis();
        State prevState;
        synchronized (breaker) {
            prevState = breaker.state;
            breaker.state = effectiveTarget;
            breaker.probeInFlight = false;
            breaker.lastStateChangeMs = nowMs;
            if (effectiveTarget == State.CLOSED) {
                breaker.consecutiveFailures = 0;
                breaker.openedAtMs = 0L;
                breaker.resetBuckets();
            } else if (effectiveTarget == State.OPEN) {
                breaker.openedAtMs = nowMs;
            }
        }
        if (prevState != effectiveTarget) {
            recordTransitionMetric(providerCode, prevState, effectiveTarget);
            String eventType = "CIRCUIT_BREAKER_" + effectiveTarget.name();
            String severity = effectiveTarget == State.OPEN ? "CRITICAL" : "INFO";
            alertEventAsyncService.emitAsync(
                    eventType,
                    severity,
                    providerCode,
                    null,
                    null,
                    "管理员手动将上游渠道 [" + providerCode + "] 熔断器切换为 " + effectiveTarget.name(),
                    "{\"from\":\"" + prevState + "\",\"to\":\"" + effectiveTarget + "\",\"manual\":true}"
            );
        }
        return snapshotOf(breaker, nowMs);
    }

    public BreakerSnapshot getSnapshot(String providerCode) {
        ChannelBreakerState breaker = states.computeIfAbsent(providerCode, code -> new ChannelBreakerState(code, props.windowSeconds()));
        return snapshotOf(breaker, System.currentTimeMillis());
    }

    public State getState(String providerCode) {
        ChannelBreakerState breaker = states.get(providerCode);
        if (breaker == null) {
            return State.CLOSED;
        }
        synchronized (breaker) {
            return breaker.state;
        }
    }

    public List<BreakerSnapshot> getAllSnapshots() {
        long nowMs = System.currentTimeMillis();
        return states.values().stream()
                .map(b -> snapshotOf(b, nowMs))
                .sorted(Comparator.comparing(BreakerSnapshot::providerCode))
                .toList();
    }

    private BreakerSnapshot snapshotOf(ChannelBreakerState breaker, long nowMs) {
        synchronized (breaker) {
            WindowStats stats = breaker.computeWindowStats(nowMs);
            long remainingOpenMs = breaker.state == State.OPEN
                    ? Math.max(0L, props.openDurationMs() - (nowMs - breaker.openedAtMs))
                    : 0L;
            return new BreakerSnapshot(
                    breaker.providerCode,
                    breaker.state.name(),
                    stats.total(),
                    stats.failures(),
                    stats.failureRate(),
                    breaker.consecutiveFailures,
                    remainingOpenMs,
                    Instant.ofEpochMilli(breaker.lastStateChangeMs)
            );
        }
    }

    private void recordTransitionMetric(String providerCode, State from, State to) {
        Counter.builder("prismgate.circuitbreaker.transitions.total")
                .tag("provider", providerCode)
                .tag("from", from.name())
                .tag("to", to.name())
                .register(meterRegistry)
                .increment();
    }

    public record BreakerSnapshot(
            String providerCode,
            String state,
            int windowTotal,
            int windowFailures,
            double failureRate,
            int consecutiveFailures,
            long remainingOpenMs,
            Instant lastStateChangeAt
    ) {
    }

    private record WindowStats(int total, int failures) {
        double failureRate() {
            return total <= 0 ? 0.0 : (double) failures / total;
        }
    }

    private static final class ChannelBreakerState {
        final String providerCode;
        final int windowSeconds;
        final long[] bucketEpochSeconds;
        final int[] bucketTotals;
        final int[] bucketFailures;

        State state = State.CLOSED;
        int consecutiveFailures = 0;
        boolean probeInFlight = false;
        long openedAtMs = 0L;
        long lastStateChangeMs = System.currentTimeMillis();

        ChannelBreakerState(String providerCode, int windowSeconds) {
            this.providerCode = providerCode;
            this.windowSeconds = windowSeconds;
            this.bucketEpochSeconds = new long[windowSeconds];
            this.bucketTotals = new int[windowSeconds];
            this.bucketFailures = new int[windowSeconds];
        }

        void recordOutcome(long nowMs, boolean success) {
            long sec = nowMs / 1000L;
            int slot = (int) (sec % windowSeconds);
            if (bucketEpochSeconds[slot] != sec) {
                bucketEpochSeconds[slot] = sec;
                bucketTotals[slot] = 0;
                bucketFailures[slot] = 0;
            }
            bucketTotals[slot]++;
            if (!success) {
                bucketFailures[slot]++;
            }
        }

        WindowStats computeWindowStats(long nowMs) {
            long nowSec = nowMs / 1000L;
            long cutoff = nowSec - windowSeconds + 1;
            int total = 0;
            int failures = 0;
            for (int i = 0; i < windowSeconds; i++) {
                if (bucketEpochSeconds[i] >= cutoff) {
                    total += bucketTotals[i];
                    failures += bucketFailures[i];
                }
            }
            return new WindowStats(total, failures);
        }

        void resetBuckets() {
            for (int i = 0; i < windowSeconds; i++) {
                bucketEpochSeconds[i] = 0L;
                bucketTotals[i] = 0;
                bucketFailures[i] = 0;
            }
        }
    }
}
