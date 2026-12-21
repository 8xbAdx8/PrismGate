package com.prismgate.gateway.controlplane;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.prismgate.gateway.domain.dto.AdminRouteDtos.ChannelRef;
import com.prismgate.gateway.domain.dto.AdminRouteDtos.CreateRouteRequest;
import com.prismgate.gateway.domain.dto.AdminRouteDtos.RouteView;
import com.prismgate.gateway.domain.dto.AdminRouteDtos.UpdateRouteRequest;
import com.prismgate.gateway.domain.dto.ApiResponse;
import com.prismgate.gateway.domain.entity.ModelRoute;
import com.prismgate.gateway.domain.entity.UpstreamProvider;
import com.prismgate.gateway.domain.enums.EntityStatus;
import com.prismgate.gateway.repository.ModelRouteRepository;
import com.prismgate.gateway.repository.UpstreamProviderRepository;
import com.prismgate.gateway.service.GatewayConfigCacheService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 阶段 3A 控制面：模型路由与 Pre-TTFT 回退规则管理。
 * 所有写操作在 boundedElastic 执行，成功后向 Redis Pub/Sub (prism:config:reload) 发布热更新通知。
 */
@RestController
@RequestMapping("/api/admin/routes")
public class AdminRouteController {

    private static final TypeReference<List<Long>> LONG_LIST_TYPE = new TypeReference<>() {};

    private final ModelRouteRepository modelRouteRepository;
    @org.springframework.beans.factory.annotation.Value("${prismgate.routing.prefer-cost:false}")
    private boolean preferCost;
    private final UpstreamProviderRepository providerRepository;
    private final GatewayConfigCacheService gatewayConfigCacheService;
    private final ObjectMapper objectMapper;
    private final Scheduler jdbcScheduler;

    public AdminRouteController(
            ModelRouteRepository modelRouteRepository,
            UpstreamProviderRepository providerRepository,
            GatewayConfigCacheService gatewayConfigCacheService,
            ObjectMapper objectMapper,
            @Qualifier("jdbcScheduler") Scheduler jdbcScheduler
    ) {
        this.modelRouteRepository = modelRouteRepository;
        this.providerRepository = providerRepository;
        this.gatewayConfigCacheService = gatewayConfigCacheService;
        this.objectMapper = objectMapper;
        this.jdbcScheduler = jdbcScheduler;
    }

    /**
     * 列表查询路由规则（含主渠道列表、有序备用回退渠道列表、调度策略、TTFT 超时与缓存 TTL）。
     */
    @GetMapping
    public Mono<ApiResponse<List<RouteView>>> listRoutes() {
        return Mono.fromCallable(() -> {
                    List<ModelRoute> routes = modelRouteRepository.findAll();
                    Map<Long, UpstreamProvider> providerMap = loadProviderMap();
                    Map<String, List<ModelRoute>> routesByModel = routes.stream()
                            .collect(Collectors.groupingBy(ModelRoute::logicalModel));
                    return routes.stream()
                            .map(route -> toRouteView(route, routesByModel.getOrDefault(route.logicalModel(), List.of()), providerMap))
                            .toList();
                })
                .subscribeOn(jdbcScheduler)
                .map(ApiResponse::ok);
    }

    /**
     * 新增路由规则，写库成功后自动广播热更新。
     */
    @PostMapping
    public Mono<ApiResponse<RouteView>> createRoute(@RequestBody CreateRouteRequest req) {
        if (req == null || isBlank(req.logicalModel()) || req.providerId() == null || isBlank(req.upstreamModel())) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "logicalModel、providerId 与 upstreamModel 均不能为空"));
        }

        return Mono.fromCallable(() -> {
                    providerRepository.findById(req.providerId())
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                    "关联的上游渠道不存在: providerId=" + req.providerId()));

                    String fallbackJson = normalizeFallbackJson(req.fallbackChannelIds(), req.fallbackChannelIdsJson(), req.providerId());
                    String status = isBlank(req.status()) ? "ENABLED" : EntityStatus.fromString(req.status()).name();

                    try {
                        Long id = modelRouteRepository.insert(
                                req.logicalModel().trim(),
                                req.providerId(),
                                req.upstreamModel().trim(),
                                req.priority() != null && req.priority() > 0 ? req.priority() : 1,
                                req.weight() != null && req.weight() > 0 ? req.weight() : 100,
                                req.inputPricePer1k() != null ? req.inputPricePer1k() : BigDecimal.valueOf(0.00015),
                                req.outputPricePer1k() != null ? req.outputPricePer1k() : BigDecimal.valueOf(0.00060),
                                req.cacheTtlSec() != null ? Math.max(0, req.cacheTtlSec()) : 0,
                                req.ttftTimeoutMs() != null && req.ttftTimeoutMs() > 0 ? req.ttftTimeoutMs() : 2500,
                                fallbackJson,
                                status
                        );
                        return loadRouteViewBlocking(id);
                    } catch (DuplicateKeyException ex) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT,
                                "逻辑模型 [" + req.logicalModel().trim() + "] 与渠道 [" + req.providerId() + "] 的路由规则已存在");
                    }
                })
                .subscribeOn(jdbcScheduler)
                .flatMap(view -> gatewayConfigCacheService.publishAndReload("ROUTE")
                        .thenReturn(ApiResponse.ok("路由规则创建成功", view)));
    }

    /**
     * 编辑路由规则，写库成功后自动广播热更新。
     */
    @PutMapping("/{id}")
    public Mono<ApiResponse<RouteView>> updateRoute(
            @PathVariable Long id,
            @RequestBody UpdateRouteRequest req
    ) {
        if (req == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        }

        return Mono.fromCallable(() -> {
                    ModelRoute existing = modelRouteRepository.findById(id)
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "路由规则不存在: id=" + id));

                    Long targetProviderId = req.providerId() != null ? req.providerId() : existing.providerId();
                    providerRepository.findById(targetProviderId)
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST,
                                    "关联的上游渠道不存在: providerId=" + targetProviderId));

                    String logicalModel = isBlank(req.logicalModel()) ? existing.logicalModel() : req.logicalModel().trim();
                    String upstreamModel = isBlank(req.upstreamModel()) ? existing.upstreamModel() : req.upstreamModel().trim();
                    int priority = req.priority() != null && req.priority() > 0 ? req.priority() : existing.priority();
                    int weight = req.weight() != null && req.weight() > 0 ? req.weight() : existing.weight();
                    BigDecimal inputPrice = req.inputPricePer1k() != null ? req.inputPricePer1k() : existing.inputPricePer1k();
                    BigDecimal outputPrice = req.outputPricePer1k() != null ? req.outputPricePer1k() : existing.outputPricePer1k();
                    int cacheTtlSec = req.cacheTtlSec() != null ? Math.max(0, req.cacheTtlSec()) : existing.cacheTtlSec();
                    int ttftTimeoutMs = req.ttftTimeoutMs() != null && req.ttftTimeoutMs() > 0
                            ? req.ttftTimeoutMs() : existing.ttftTimeoutMs();
                    String status = isBlank(req.status()) ? existing.status().name() : EntityStatus.fromString(req.status()).name();

                    String fallbackJson = (req.fallbackChannelIds() != null || req.fallbackChannelIdsJson() != null)
                            ? normalizeFallbackJson(req.fallbackChannelIds(), req.fallbackChannelIdsJson(), targetProviderId)
                            : existing.fallbackChannelIdsJson();

                    try {
                        modelRouteRepository.update(
                                id,
                                logicalModel,
                                targetProviderId,
                                upstreamModel,
                                priority,
                                weight,
                                inputPrice,
                                outputPrice,
                                cacheTtlSec,
                                ttftTimeoutMs,
                                fallbackJson,
                                status
                        );
                        return loadRouteViewBlocking(id);
                    } catch (DuplicateKeyException ex) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT,
                                "逻辑模型 [" + logicalModel + "] 与渠道 [" + targetProviderId + "] 的路由规则已存在");
                    }
                })
                .subscribeOn(jdbcScheduler)
                .flatMap(view -> gatewayConfigCacheService.publishAndReload("ROUTE")
                        .thenReturn(ApiResponse.ok("路由规则更新成功", view)));
    }

    /**
     * 删除路由规则，写库成功后自动广播热更新。
     */
    @DeleteMapping("/{id}")
    public Mono<ApiResponse<Map<String, Object>>> deleteRoute(@PathVariable Long id) {
        return Mono.fromCallable(() -> {
                    ModelRoute existing = modelRouteRepository.findById(id)
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "路由规则不存在: id=" + id));
                    modelRouteRepository.deleteById(id);
                    return existing;
                })
                .subscribeOn(jdbcScheduler)
                .flatMap(deleted -> gatewayConfigCacheService.publishAndReload("ROUTE")
                        .thenReturn(ApiResponse.ok("路由规则删除成功", Map.of(
                                "deletedId", deleted.id(),
                                "logicalModel", deleted.logicalModel(),
                                "providerId", deleted.providerId()
                        ))));
    }

    private RouteView loadRouteViewBlocking(Long routeId) {
        ModelRoute route = modelRouteRepository.findById(routeId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "路由规则不存在: id=" + routeId));
        Map<Long, UpstreamProvider> providerMap = loadProviderMap();
        List<ModelRoute> siblings = modelRouteRepository.findAll().stream()
                .filter(r -> Objects.equals(r.logicalModel(), route.logicalModel()))
                .toList();
        return toRouteView(route, siblings, providerMap);
    }

    private Map<Long, UpstreamProvider> loadProviderMap() {
        Map<Long, UpstreamProvider> map = new HashMap<>();
        for (UpstreamProvider p : providerRepository.findAll()) {
            map.put(p.id(), p);
        }
        return map;
    }

    private RouteView toRouteView(
            ModelRoute route,
            List<ModelRoute> sameModelRoutes,
            Map<Long, UpstreamProvider> providerMap
    ) {
        UpstreamProvider provider = providerMap.get(route.providerId());
        String providerCode = provider != null ? provider.providerCode() : "unknown";
        String providerName = provider != null ? provider.providerName() : "未知渠道";

        int minPriority = sameModelRoutes.stream()
                .filter(ModelRoute::isEnabled)
                .mapToInt(ModelRoute::priority)
                .min()
                .orElse(route.priority());

        List<ChannelRef> primaryChannels = sameModelRoutes.stream()
                .filter(r -> r.isEnabled() && r.priority() == minPriority && providerMap.containsKey(r.providerId()) && providerMap.get(r.providerId()).isEnabled())
                .sorted(Comparator.comparingInt(ModelRoute::weight).reversed().thenComparingLong(ModelRoute::id))
                .map(r -> toChannelRef(r.providerId(), r.priority(), r.weight(), providerMap))
                .toList();

        List<Long> fallbackIds = parseFallbackIds(route.fallbackChannelIdsJson());
        List<ChannelRef> fallbackChannels = fallbackIds.stream()
                .map(pid -> {
                    UpstreamProvider fb = providerMap.get(pid);
                    return toChannelRef(
                            pid,
                            fb != null ? fb.priority() : 2,
                            fb != null ? fb.weight() : 100,
                            providerMap
                    );
                })
                .toList();

        String strategy = primaryChannels.size() > 1 ? (preferCost ? "LOWEST_COST" : "WEIGHTED_RANDOM") : "PRIORITY_FAILOVER";

        return new RouteView(
                route.id(),
                route.logicalModel(),
                route.providerId(),
                providerCode,
                providerName,
                route.upstreamModel(),
                route.priority(),
                route.weight(),
                strategy,
                primaryChannels,
                fallbackIds,
                fallbackChannels,
                route.inputPricePer1k(),
                route.outputPricePer1k(),
                route.cacheTtlSec(),
                route.ttftTimeoutMs(),
                route.status().name(),
                route.createdAt(),
                route.updatedAt()
        );
    }

    private ChannelRef toChannelRef(Long providerId, int priority, int weight, Map<Long, UpstreamProvider> providerMap) {
        UpstreamProvider p = providerMap.get(providerId);
        return new ChannelRef(
                providerId,
                p != null ? p.providerCode() : "unknown-" + providerId,
                p != null ? p.providerName() : "未知渠道",
                priority,
                weight,
                p != null ? p.status().name() : "UNKNOWN"
        );
    }

    private String normalizeFallbackJson(List<Long> fallbackIds, String rawJson, Long selfProviderId) {
        List<Long> resolved = new ArrayList<>();
        if (fallbackIds != null) {
            resolved.addAll(fallbackIds);
        } else if (!isBlank(rawJson)) {
            resolved.addAll(parseFallbackIds(rawJson));
        } else {
            return null;
        }

        LinkedHashSet<Long> dedup = new LinkedHashSet<>();
        for (Long pid : resolved) {
            if (pid != null && pid > 0 && !Objects.equals(pid, selfProviderId)) {
                dedup.add(pid);
            }
        }
        if (dedup.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(dedup);
        } catch (Exception ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "fallbackChannelIds 序列化失败: " + ex.getMessage());
        }
    }

    private List<Long> parseFallbackIds(String json) {
        if (isBlank(json)) {
            return List.of();
        }
        try {
            List<Long> ids = objectMapper.readValue(json, LONG_LIST_TYPE);
            return ids != null ? ids : List.of();
        } catch (Exception ex) {
            return List.of();
        }
    }

    private boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
