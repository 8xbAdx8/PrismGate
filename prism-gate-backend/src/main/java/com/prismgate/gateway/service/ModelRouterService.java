package com.prismgate.gateway.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.gateway.domain.entity.ModelRoute;
import com.prismgate.gateway.domain.entity.UpstreamProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 模型路由与降级候选链构建服务。
 * 合并主渠道、fallback_channel_ids_json 显式备选渠道以及同逻辑模型低优先级渠道，生成有序且去重的候选渠道列表。
 */
@Service
public class ModelRouterService {

    private static final Logger log = LoggerFactory.getLogger(ModelRouterService.class);
    private static final TypeReference<List<Long>> LONG_LIST_TYPE = new TypeReference<>() {};

    private final ConfigCacheService configCacheService;
    @org.springframework.beans.factory.annotation.Value("${prismgate.routing.prefer-cost:false}")
    private boolean preferCost;
    private final ObjectMapper objectMapper;

    public ModelRouterService(ConfigCacheService configCacheService, ObjectMapper objectMapper) {
        this.configCacheService = configCacheService;
        this.objectMapper = objectMapper;
    }

    /**
     * 解析逻辑模型名并返回按优先级排序后的主选路由。
     */
    public Mono<ResolvedRoute> resolvePrimaryRoute(String logicalModel) {
        return resolveCandidates(logicalModel)
                .flatMap(candidates -> candidates.isEmpty() ? Mono.empty() : Mono.just(candidates.getFirst()));
    }

    /**
     * 构建有序候选渠道链：
     * 1. 同最高优先级内按权重选定主渠道置顶；
     * 2. 追加主路由 fallback_channel_ids_json 显式指定的降级备选渠道；
     * 3. 追加同逻辑模型其余已启用的低优先级路由渠道（按 providerId 去重）。
     */
    public Mono<List<ResolvedRoute>> resolveCandidates(String logicalModel) {
        var config = configCacheService.snapshot();
        return Mono.just(config.routes().getOrDefault(logicalModel, List.of()).stream()
                        .map(route -> new ResolvedRoute(route, config.providers().get(route.providerId()))).toList())
                .flatMap(routes -> {
                    if (routes.isEmpty()) {
                        return Mono.just(List.<ResolvedRoute>of());
                    }
                    List<ResolvedRoute> sorted = new ArrayList<>(routes);
                    sorted.sort(Comparator.comparingInt((ResolvedRoute r) -> r.route().priority())
                            .thenComparingInt(r -> r.provider().priority()));

                    int bestPriority = sorted.getFirst().route().priority();
                    List<ResolvedRoute> topTier = sorted.stream()
                            .filter(r -> r.route().priority() == bestPriority)
                            .toList();
                    ResolvedRoute primary = preferCost
                            ? topTier.stream().min(Comparator.comparing(r -> r.route().inputPricePer1k().add(r.route().outputPricePer1k()))).orElseThrow()
                            : weightedPick(topTier);

                    Map<Long, ResolvedRoute> existingByProviderId = new LinkedHashMap<>();
                    for (ResolvedRoute rr : sorted) {
                        existingByProviderId.putIfAbsent(rr.provider().id(), rr);
                    }

                    // 有序去重：主渠道置顶
                    Map<Long, ResolvedRoute> orderedChain = new LinkedHashMap<>();
                    orderedChain.put(primary.provider().id(), primary);

                    // 解析主路由的 fallback_channel_ids_json
                    List<Long> fallbackIds = parseFallbackChannelIds(primary.route().fallbackChannelIdsJson());

                    return Flux.fromIterable(fallbackIds)
                            .filter(pid -> pid != null && !orderedChain.containsKey(pid))
                            .concatMap(pid -> {
                                ResolvedRoute existing = existingByProviderId.get(pid);
                                if (existing != null) {
                                    return Mono.just(existing);
                                }
                                // A backup requires its own model mapping and price.
                        return Mono.<ResolvedRoute>empty();
                            })
                            .collectList()
                            .map(explicitFallbacks -> {
                                for (ResolvedRoute fb : explicitFallbacks) {
                                    orderedChain.putIfAbsent(fb.provider().id(), fb);
                                }
                                for (ResolvedRoute remaining : sorted) {
                                    orderedChain.putIfAbsent(remaining.provider().id(), remaining);
                                }
                                return List.copyOf(orderedChain.values());
                            });
                });
    }

    private List<Long> parseFallbackChannelIds(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<Long> ids = objectMapper.readValue(json, LONG_LIST_TYPE);
            return ids != null ? ids : List.of();
        } catch (Exception ex) {
            log.warn("解析 fallback_channel_ids_json 失败 [json={}]: {}", json, ex.getMessage());
            return List.of();
        }
    }

    private ResolvedRoute weightedPick(List<ResolvedRoute> tier) {
        if (tier.size() == 1) {
            return tier.getFirst();
        }
        int totalWeight = 0;
        for (ResolvedRoute candidate : tier) {
            totalWeight += Math.max(1, candidate.route().weight());
        }
        int target = ThreadLocalRandom.current().nextInt(totalWeight);
        int cumulative = 0;
        for (ResolvedRoute candidate : tier) {
            cumulative += Math.max(1, candidate.route().weight());
            if (target < cumulative) {
                return candidate;
            }
        }
        return tier.getFirst();
    }

    public record ResolvedRoute(ModelRoute route, UpstreamProvider provider) {
    }
}
