package com.prismgate.gateway.service;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 60 秒内存滑动窗口实时观测指标聚合引擎。
 * 全内存无锁/极轻量操作，供 SSE (/api/admin/metrics/stream) 每 2 秒向控制台实时推送 QPS、TTFT 分位、TPOT、缓存命中率与渠道健康度。
 */
@Service
public class RealtimeMetricsService {

    private static final int WINDOW_SECONDS = 60;
    private static final int MAX_SAMPLES_PER_BUCKET = 256;
    private static final DateTimeFormatter TIME_LABEL_FMT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault());

    private final SecondBucket[] globalBuckets = new SecondBucket[WINDOW_SECONDS];
    private final Map<String, ChannelStatsWindow> channelStats = new ConcurrentHashMap<>();
    private final AtomicInteger activeSseStreams = new AtomicInteger(0);

    public RealtimeMetricsService() {
        for (int i = 0; i < WINDOW_SECONDS; i++) {
            globalBuckets[i] = new SecondBucket();
        }
    }

    public void incrementActiveStreams() {
        activeSseStreams.incrementAndGet();
    }

    public void decrementActiveStreams() {
        activeSseStreams.updateAndGet(v -> Math.max(0, v - 1));
    }

    public int getActiveSseStreams() {
        return activeSseStreams.get();
    }

    /**
     * 记录单次请求遥测数据（由数据面在请求完成时调用，纳秒级内存开销）。
     */
    public void recordRequest(
            String providerCode,
            int httpStatus,
            boolean cacheHit,
            boolean fallback,
            Long ttftMs,
            long totalLatencyMs,
            int completionTokens
    ) {
        long nowSec = System.currentTimeMillis() / 1000L;
        int slot = (int) (nowSec % WINDOW_SECONDS);
        boolean isError = httpStatus >= 400;
        long genMs = (ttftMs != null && totalLatencyMs > ttftMs) ? (totalLatencyMs - ttftMs) : 0L;

        globalBuckets[slot].record(nowSec, isError, cacheHit, fallback, ttftMs, genMs, genMs > 0 ? Math.max(0, completionTokens - 1) : 0);

        if (providerCode != null && !providerCode.isBlank()
                && !"exact-cache".equals(providerCode)
                && !"rate-limiter".equals(providerCode)
                && !"none".equals(providerCode)) {
            channelStats.computeIfAbsent(providerCode, k -> new ChannelStatsWindow())
                    .record(nowSec, !isError, ttftMs);
        }
    }

    /**
     * 采集当前 60 秒窗口的完整实时快照，用于 SSE 推送。
     */
    public RealtimeSnapshot captureSnapshot(List<ChannelCircuitBreaker.BreakerSnapshot> breakerSnapshots) {
        long nowSec = System.currentTimeMillis() / 1000L;
        long windowStart = nowSec - WINDOW_SECONDS + 1;

        long totalReqs60s = 0;
        long totalErrors60s = 0;
        long totalCacheHits60s = 0;
        long totalFallbacks60s = 0;
        long totalGenMs60s = 0;
        long totalCompletionTokens60s = 0;

        // 最近 5 秒平均 QPS 更贴合实时跳动体验
        long recent5sReqs = 0;
        List<Long> allTtftSamples = new ArrayList<>(256);
        List<SeriesPoint> series = new ArrayList<>(WINDOW_SECONDS);

        for (long sec = windowStart; sec <= nowSec; sec++) {
            int slot = (int) (sec % WINDOW_SECONDS);
            BucketSnapshot snap = globalBuckets[slot].snapshotIfMatches(sec);

            totalReqs60s += snap.requests();
            totalErrors60s += snap.errors();
            totalCacheHits60s += snap.cacheHits();
            totalFallbacks60s += snap.fallbacks();
            totalGenMs60s += snap.genLatencyMs();
            totalCompletionTokens60s += snap.completionTokens();

            if (sec > nowSec - 5) {
                recent5sReqs += snap.requests();
            }
            for (long v : snap.ttftSamples()) {
                allTtftSamples.add(v);
            }

            long[] sortedSec = snap.ttftSamples();
            Arrays.sort(sortedSec);
            series.add(new SeriesPoint(
                    TIME_LABEL_FMT.format(Instant.ofEpochSecond(sec)),
                    snap.requests(),
                    snap.errors(),
                    percentile(sortedSec, 0.50),
                    percentile(sortedSec, 0.95),
                    percentile(sortedSec, 0.99)
            ));
        }

        long[] sortedAll = allTtftSamples.stream().mapToLong(Long::longValue).sorted().toArray();
        double ttftP50 = percentile(sortedAll, 0.50);
        double ttftP95 = percentile(sortedAll, 0.95);
        double ttftP99 = percentile(sortedAll, 0.99);

        double qps = Math.round((recent5sReqs / 5.0) * 100.0) / 100.0;
        double errorRate = totalReqs60s > 0 ? (double) totalErrors60s / totalReqs60s : 0.0;
        double cacheHitRate = totalReqs60s > 0 ? (double) totalCacheHits60s / totalReqs60s : 0.0;
        double fallbackRate = totalReqs60s > 0 ? (double) totalFallbacks60s / totalReqs60s : 0.0;
        double tpotMs = totalCompletionTokens60s > 0
                ? Math.round(((double) totalGenMs60s / totalCompletionTokens60s) * 100.0) / 100.0
                : 0.0;

        Map<String, ChannelCircuitBreaker.BreakerSnapshot> breakerMap = new ConcurrentHashMap<>();
        if (breakerSnapshots != null) {
            for (ChannelCircuitBreaker.BreakerSnapshot bs : breakerSnapshots) {
                breakerMap.put(bs.providerCode(), bs);
            }
        }

        List<ChannelHealthPoint> channelPoints = new ArrayList<>();
        Map<String, Boolean> seen = new ConcurrentHashMap<>();
        for (ChannelCircuitBreaker.BreakerSnapshot bs : breakerMap.values()) {
            seen.put(bs.providerCode(), true);
            ChannelWindowSummary summary = getChannelSummary(bs.providerCode(), nowSec);
            channelPoints.add(new ChannelHealthPoint(
                    bs.providerCode(),
                    bs.state(),
                    bs.failureRate(),
                    bs.consecutiveFailures(),
                    bs.remainingOpenMs(),
                    summary.successRate(),
                    summary.avgTtftMs(),
                    summary.requests60s()
            ));
        }
        for (String code : channelStats.keySet()) {
            if (!seen.containsKey(code)) {
                ChannelWindowSummary summary = getChannelSummary(code, nowSec);
                channelPoints.add(new ChannelHealthPoint(
                        code,
                        ChannelCircuitBreaker.State.CLOSED.name(),
                        1.0 - summary.successRate(),
                        0,
                        0L,
                        summary.successRate(),
                        summary.avgTtftMs(),
                        summary.requests60s()
                ));
            }
        }
        channelPoints.sort(Comparator.comparing(ChannelHealthPoint::providerCode));

        return new RealtimeSnapshot(
                Instant.now(),
                qps,
                activeSseStreams.get(),
                ttftP50,
                ttftP95,
                ttftP99,
                tpotMs,
                errorRate,
                cacheHitRate,
                fallbackRate,
                totalReqs60s,
                channelPoints,
                series
        );
    }

    public ChannelWindowSummary getChannelSummary(String providerCode) {
        return getChannelSummary(providerCode, System.currentTimeMillis() / 1000L);
    }

    private ChannelWindowSummary getChannelSummary(String providerCode, long nowSec) {
        ChannelStatsWindow win = channelStats.get(providerCode);
        return win != null ? win.summarize(nowSec) : new ChannelWindowSummary(0, 1.0, 0.0);
    }

    private double percentile(long[] sorted, double p) {
        if (sorted == null || sorted.length == 0) {
            return 0.0;
        }
        int idx = (int) Math.ceil(p * sorted.length) - 1;
        idx = Math.max(0, Math.min(idx, sorted.length - 1));
        return sorted[idx];
    }

    public record RealtimeSnapshot(
            Instant timestamp,
            double qps,
            int activeSseStreams,
            double ttftP50,
            double ttftP95,
            double ttftP99,
            double tpotMs,
            double errorRate,
            double cacheHitRate,
            double fallbackRate,
            long windowRequests60s,
            List<ChannelHealthPoint> channels,
            List<SeriesPoint> series
    ) {
    }

    public record ChannelHealthPoint(
            String providerCode,
            String circuitState,
            double breakerFailureRate,
            int consecutiveFailures,
            long remainingOpenMs,
            double successRate60s,
            double avgTtftMs,
            long requests60s
    ) {
    }

    public record SeriesPoint(
            String time,
            long qps,
            long errors,
            double ttftP50,
            double ttftP95,
            double ttftP99
    ) {
    }

    public record ChannelWindowSummary(long requests60s, double successRate, double avgTtftMs) {
    }

    private record BucketSnapshot(
            long requests,
            long errors,
            long cacheHits,
            long fallbacks,
            long genLatencyMs,
            long completionTokens,
            long[] ttftSamples
    ) {
        static final BucketSnapshot EMPTY = new BucketSnapshot(0, 0, 0, 0, 0, 0, new long[0]);
    }

    private static final class SecondBucket {
        private long epochSec = -1;
        private long requests;
        private long errors;
        private long cacheHits;
        private long fallbacks;
        private long genLatencyMs;
        private long completionTokens;
        private final long[] ttftRing = new long[MAX_SAMPLES_PER_BUCKET];
        private int ttftCount = 0;

        synchronized void record(
                long sec,
                boolean isError,
                boolean cacheHit,
                boolean fallback,
                Long ttftMs,
                long genMs,
                int compTokens
        ) {
            if (epochSec != sec) {
                epochSec = sec;
                requests = 0;
                errors = 0;
                cacheHits = 0;
                fallbacks = 0;
                genLatencyMs = 0;
                completionTokens = 0;
                ttftCount = 0;
            }
            requests++;
            if (isError) errors++;
            if (cacheHit) cacheHits++;
            if (fallback) fallbacks++;
            genLatencyMs += Math.max(0L, genMs);
            completionTokens += Math.max(0, compTokens);
            if (ttftMs != null && ttftMs >= 0) {
                ttftRing[ttftCount % MAX_SAMPLES_PER_BUCKET] = ttftMs;
                ttftCount++;
            }
        }

        synchronized BucketSnapshot snapshotIfMatches(long sec) {
            if (epochSec != sec) {
                return BucketSnapshot.EMPTY;
            }
            int sampleLen = Math.min(ttftCount, MAX_SAMPLES_PER_BUCKET);
            long[] copy = Arrays.copyOf(ttftRing, sampleLen);
            return new BucketSnapshot(requests, errors, cacheHits, fallbacks, genLatencyMs, completionTokens, copy);
        }
    }

    private static final class ChannelStatsWindow {
        private final long[] secs = new long[WINDOW_SECONDS];
        private final long[] totals = new long[WINDOW_SECONDS];
        private final long[] successes = new long[WINDOW_SECONDS];
        private final long[] ttftSums = new long[WINDOW_SECONDS];
        private final long[] ttftCounts = new long[WINDOW_SECONDS];

        synchronized void record(long sec, boolean success, Long ttftMs) {
            int slot = (int) (sec % WINDOW_SECONDS);
            if (secs[slot] != sec) {
                secs[slot] = sec;
                totals[slot] = 0;
                successes[slot] = 0;
                ttftSums[slot] = 0;
                ttftCounts[slot] = 0;
            }
            totals[slot]++;
            if (success) successes[slot]++;
            if (ttftMs != null && ttftMs >= 0) {
                ttftSums[slot] += ttftMs;
                ttftCounts[slot]++;
            }
        }

        synchronized ChannelWindowSummary summarize(long nowSec) {
            long cutoff = nowSec - WINDOW_SECONDS + 1;
            long total = 0;
            long ok = 0;
            long ttftSum = 0;
            long ttftCnt = 0;
            for (int i = 0; i < WINDOW_SECONDS; i++) {
                if (secs[i] >= cutoff) {
                    total += totals[i];
                    ok += successes[i];
                    ttftSum += ttftSums[i];
                    ttftCnt += ttftCounts[i];
                }
            }
            double rate = total > 0 ? (double) ok / total : 1.0;
            double avgTtft = ttftCnt > 0 ? Math.round(((double) ttftSum / ttftCnt) * 10.0) / 10.0 : 0.0;
            return new ChannelWindowSummary(total, rate, avgTtft);
        }
    }
}
