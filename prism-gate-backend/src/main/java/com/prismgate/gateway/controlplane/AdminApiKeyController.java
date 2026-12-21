package com.prismgate.gateway.controlplane;

import com.prismgate.gateway.domain.dto.AdminApiKeyDtos.ApiKeyView;
import com.prismgate.gateway.domain.dto.AdminApiKeyDtos.CreateApiKeyRequest;
import com.prismgate.gateway.domain.dto.AdminApiKeyDtos.CreateApiKeyResponse;
import com.prismgate.gateway.domain.dto.AdminApiKeyDtos.UpdateApiKeyRequest;
import com.prismgate.gateway.domain.dto.AdminApiKeyDtos.UpdateStatusRequest;
import com.prismgate.gateway.domain.dto.ApiResponse;
import com.prismgate.gateway.domain.entity.RateLimitPolicy;
import com.prismgate.gateway.domain.entity.Tenant;
import com.prismgate.gateway.domain.enums.EntityStatus;
import com.prismgate.gateway.repository.RateLimitPolicyRepository;
import com.prismgate.gateway.repository.TenantRepository;
import com.prismgate.gateway.service.ApiKeyHashUtils;
import com.prismgate.gateway.service.GatewayConfigCacheService;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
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
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 阶段 3A 控制面：访问凭证（API Key）与租户配额管理。
 * 所有写操作均在 boundedElastic 执行，并在提交后自动向 Redis Pub/Sub (prism:config:reload) 广播热更新。
 */
@RestController
@RequestMapping("/api/admin/api-keys")
public class AdminApiKeyController {

    private static final int DEFAULT_RPM_LIMIT = 60;
    private static final int DEFAULT_TPM_LIMIT = 100_000;
    private static final int DEFAULT_MAX_CONCURRENT_STREAMS = 20;

    private final TenantRepository tenantRepository;
    private final RateLimitPolicyRepository policyRepository;
    private final GatewayConfigCacheService gatewayConfigCacheService;
    private final Scheduler jdbcScheduler;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public AdminApiKeyController(org.springframework.transaction.support.TransactionTemplate tx,
            TenantRepository tenantRepository,
            RateLimitPolicyRepository policyRepository,
            GatewayConfigCacheService gatewayConfigCacheService,
            @Qualifier("jdbcScheduler") Scheduler jdbcScheduler
    ) {
        this.tx = tx;
        this.tenantRepository = tenantRepository;
        this.policyRepository = policyRepository;
        this.gatewayConfigCacheService = gatewayConfigCacheService;
        this.jdbcScheduler = jdbcScheduler;
    }

    /**
     * 列表查询访问凭证（展示凭证前缀、租户名、RPM/TPM 上限、预算与已用额度、状态）。
     */
    @GetMapping
    public Mono<ApiResponse<List<ApiKeyView>>> listApiKeys() {
        return Mono.fromCallable(() -> tx.execute(statusTx -> {
                    List<Tenant> tenants = tenantRepository.findAll();
                    List<RateLimitPolicy> policies = policyRepository.findAll();
                    Map<Long, BigDecimal> spentByTenant = tenantRepository.findSpentUsdByTenant();

                    Map<Long, RateLimitPolicy> defaultPolicyByTenant = new HashMap<>();
                    RateLimitPolicy globalDefault = null;
                    for (RateLimitPolicy p : policies) {
                        if ("*".equals(p.logicalModel())) {
                            if (p.tenantId() != null && p.tenantId() == 0L) {
                                globalDefault = p;
                            } else if (p.tenantId() != null) {
                                defaultPolicyByTenant.put(p.tenantId(), p);
                            }
                        }
                    }

                    RateLimitPolicy finalGlobalDefault = globalDefault;
                    return tenants.stream()
                            .map(t -> toApiKeyView(
                                    t,
                                    defaultPolicyByTenant.getOrDefault(t.id(), finalGlobalDefault),
                                    spentByTenant.getOrDefault(t.id(), BigDecimal.ZERO)
                            ))
                            .toList();
                }))
                .subscribeOn(jdbcScheduler)
                .map(ApiResponse::ok);
    }

    /**
     * 创建新访问凭证：服务端生成带平台前缀 pg-sk- 的随机 32 位字符串，仅本次返回原始值，库内仅存 SHA-256 哈希。
     */
    @PostMapping
    public Mono<ApiResponse<CreateApiKeyResponse>> createApiKey(@RequestBody CreateApiKeyRequest req) {
        if (req == null || isBlank(req.tenantName())) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "tenantName 不能为空"));
        }

        String rawApiKey = ApiKeyHashUtils.generateApiKey();
        String apiKeyHash = ApiKeyHashUtils.sha256Hex(rawApiKey);
        String apiKeyPrefix = ApiKeyHashUtils.maskPrefix(rawApiKey);
        String tenantCode = !isBlank(req.tenantCode())
                ? req.tenantCode().trim()
                : generateTenantCode(req.tenantName());
        BigDecimal monthlyBudget = req.monthlyBudgetUsd() != null && req.monthlyBudgetUsd().compareTo(BigDecimal.ZERO) >= 0
                ? req.monthlyBudgetUsd()
                : BigDecimal.valueOf(100);
        int rpmLimit = req.rpmLimit() != null && req.rpmLimit() > 0 ? req.rpmLimit() : DEFAULT_RPM_LIMIT;
        int tpmLimit = req.tpmLimit() != null && req.tpmLimit() > 0 ? req.tpmLimit() : DEFAULT_TPM_LIMIT;
        int maxStreams = req.maxConcurrentStreams() != null && req.maxConcurrentStreams() > 0
                ? req.maxConcurrentStreams() : DEFAULT_MAX_CONCURRENT_STREAMS;

        return Mono.fromCallable(() -> tx.execute(statusTx -> {
                    try {
                        Long tenantId = tenantRepository.insert(
                                tenantCode,
                                req.tenantName().trim(),
                                apiKeyHash,
                                apiKeyPrefix,
                                monthlyBudget,
                                req.remark()
                        );
                        policyRepository.upsertTenantDefaultPolicy(
                                tenantId,
                                tenantCode + "-default",
                                rpmLimit,
                                tpmLimit,
                                maxStreams
                        );
                        Tenant created = tenantRepository.findById(tenantId)
                                .orElseThrow(() -> new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "凭证创建后回查失败"));
                        RateLimitPolicy policy = policyRepository.findDefaultByTenantId(tenantId).orElse(null);
                        return new CreateApiKeyResponse(rawApiKey, toApiKeyView(created, policy, BigDecimal.ZERO));
                    } catch (DuplicateKeyException ex) {
                        throw new ResponseStatusException(HttpStatus.CONFLICT, "租户编码已存在: " + tenantCode);
                    }
                }))
                .subscribeOn(jdbcScheduler)
                .flatMap(resp -> gatewayConfigCacheService.publishAndReload("API_KEY")
                        .thenReturn(ApiResponse.ok("凭证创建成功，请立即妥善保存明文 API Key（仅展示一次）", resp)));
    }

    /**
     * 编辑凭证配额（RPM/TPM/并发流上限、月度预算、租户名、备注与状态）。
     */
    @PutMapping("/{id}")
    public Mono<ApiResponse<ApiKeyView>> updateApiKey(
            @PathVariable Long id,
            @RequestBody UpdateApiKeyRequest req
    ) {
        if (req == null) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体不能为空"));
        }
        return Mono.fromCallable(() -> tx.execute(statusTx -> {
                    Tenant existing = tenantRepository.findById(id)
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "访问凭证不存在: id=" + id));

                    String tenantName = isBlank(req.tenantName()) ? existing.tenantName() : req.tenantName().trim();
                    BigDecimal budget = req.monthlyBudgetUsd() != null && req.monthlyBudgetUsd().compareTo(BigDecimal.ZERO) >= 0
                            ? req.monthlyBudgetUsd() : existing.monthlyBudgetUsd();
                    String status = isBlank(req.status()) ? existing.status().name() : EntityStatus.fromString(req.status()).name();
                    String remark = req.remark() != null ? req.remark() : existing.remark();

                    tenantRepository.update(id, tenantName, budget, status, remark);

                    RateLimitPolicy existingPolicy = policyRepository.findDefaultByTenantId(id).orElse(null);
                    if (req.rpmLimit() != null || req.tpmLimit() != null || req.maxConcurrentStreams() != null) {
                        int rpm = req.rpmLimit() != null && req.rpmLimit() > 0
                                ? req.rpmLimit() : (existingPolicy != null ? existingPolicy.rpmLimit() : DEFAULT_RPM_LIMIT);
                        int tpm = req.tpmLimit() != null && req.tpmLimit() > 0
                                ? req.tpmLimit() : (existingPolicy != null ? existingPolicy.tpmLimit() : DEFAULT_TPM_LIMIT);
                        int streams = req.maxConcurrentStreams() != null && req.maxConcurrentStreams() > 0
                                ? req.maxConcurrentStreams() : (existingPolicy != null ? existingPolicy.maxConcurrentStreams() : DEFAULT_MAX_CONCURRENT_STREAMS);
                        policyRepository.upsertTenantDefaultPolicy(
                                id,
                                existing.tenantCode() + "-default",
                                rpm,
                                tpm,
                                streams
                        );
                    }

                    return loadApiKeyViewBlocking(id);
                }))
                .subscribeOn(jdbcScheduler)
                .flatMap(view -> gatewayConfigCacheService.publishAndReload("API_KEY")
                        .thenReturn(ApiResponse.ok("凭证配额更新成功", view)));
    }

    /**
     * 重置该凭证已用预算额度（将统计起点 budget_reset_at 置为当前时间）。
     */
    @PostMapping({"/{id}/reset-usage", "/{id}/reset-budget"})
    public Mono<ApiResponse<ApiKeyView>> resetUsage(@PathVariable Long id) {
        return Mono.fromCallable(() -> tx.execute(statusTx -> {
                    int updated = tenantRepository.resetBudgetUsage(id);
                    if (updated == 0) {
                        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "访问凭证不存在: id=" + id);
                    }
                    return loadApiKeyViewBlocking(id);
                }))
                .subscribeOn(jdbcScheduler)
                .flatMap(view -> gatewayConfigCacheService.publishAndReload("API_KEY")
                        .thenReturn(ApiResponse.ok("已用额度已重置", view)));
    }

    /**
     * 启用或停用访问凭证。
     */
    @PatchMapping("/{id}/status")
    public Mono<ApiResponse<ApiKeyView>> patchStatus(
            @PathVariable Long id,
            @RequestBody UpdateStatusRequest req
    ) {
        return updateStatusInternal(id, req != null ? req.status() : null);
    }

    @PostMapping("/{id}/status")
    public Mono<ApiResponse<ApiKeyView>> postStatus(
            @PathVariable Long id,
            @RequestBody UpdateStatusRequest req
    ) {
        return updateStatusInternal(id, req != null ? req.status() : null);
    }

    @PostMapping("/{id}/enable")
    public Mono<ApiResponse<ApiKeyView>> enableApiKey(@PathVariable Long id) {
        return updateStatusInternal(id, EntityStatus.ENABLED.name());
    }

    @PostMapping("/{id}/disable")
    public Mono<ApiResponse<ApiKeyView>> disableApiKey(@PathVariable Long id) {
        return updateStatusInternal(id, EntityStatus.DISABLED.name());
    }

    /**
     * 删除访问凭证及关联默认限流策略。
     */
    @DeleteMapping("/{id}")
    public Mono<ApiResponse<Map<String, Object>>> deleteApiKey(@PathVariable Long id) {
        return Mono.fromCallable(() -> tx.execute(statusTx -> {
                    Tenant existing = tenantRepository.findById(id)
                            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "访问凭证不存在: id=" + id));
                    policyRepository.deleteByTenantId(id);
                    tenantRepository.deleteById(id);
                    return existing;
                }))
                .subscribeOn(jdbcScheduler)
                .flatMap(deleted -> gatewayConfigCacheService.publishAndReload("API_KEY")
                        .thenReturn(ApiResponse.ok("凭证删除成功", Map.of(
                                "deletedId", deleted.id(),
                                "tenantCode", deleted.tenantCode()
                        ))));
    }

    private Mono<ApiResponse<ApiKeyView>> updateStatusInternal(Long id, String rawStatus) {
        if (isBlank(rawStatus)) {
            return Mono.error(new ResponseStatusException(HttpStatus.BAD_REQUEST, "status 不能为空，仅支持 ENABLED 或 DISABLED"));
        }
        String normalized = EntityStatus.fromString(rawStatus).name();
        return Mono.fromCallable(() -> tx.execute(statusTx -> {
                    int updated = tenantRepository.updateStatus(id, normalized);
                    if (updated == 0) {
                        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "访问凭证不存在: id=" + id);
                    }
                    return loadApiKeyViewBlocking(id);
                }))
                .subscribeOn(jdbcScheduler)
                .flatMap(view -> gatewayConfigCacheService.publishAndReload("API_KEY")
                        .thenReturn(ApiResponse.ok("凭证状态已更新为 " + normalized, view)));
    }

    private ApiKeyView loadApiKeyViewBlocking(Long tenantId) {
        Tenant tenant = tenantRepository.findById(tenantId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "访问凭证不存在: id=" + tenantId));
        RateLimitPolicy policy = policyRepository.findDefaultByTenantId(tenantId)
                .orElseGet(() -> policyRepository.findDefaultByTenantId(0L).orElse(null));
        BigDecimal spent = tenantRepository.findSpentUsdByTenant().getOrDefault(tenantId, BigDecimal.ZERO);
        return toApiKeyView(tenant, policy, spent);
    }

    private ApiKeyView toApiKeyView(Tenant tenant, RateLimitPolicy policy, BigDecimal spentUsd) {
        int rpm = policy != null ? policy.rpmLimit() : DEFAULT_RPM_LIMIT;
        int tpm = policy != null ? policy.tpmLimit() : DEFAULT_TPM_LIMIT;
        int maxStreams = policy != null ? policy.maxConcurrentStreams() : DEFAULT_MAX_CONCURRENT_STREAMS;
        BigDecimal budget = tenant.monthlyBudgetUsd() != null ? tenant.monthlyBudgetUsd() : BigDecimal.ZERO;
        BigDecimal safeSpent = spentUsd != null ? spentUsd.setScale(6, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        BigDecimal remaining = budget.subtract(safeSpent).max(BigDecimal.ZERO).setScale(6, RoundingMode.HALF_UP);

        return new ApiKeyView(
                tenant.id(),
                tenant.tenantCode(),
                tenant.tenantName(),
                tenant.apiKeyPrefix(),
                rpm,
                tpm,
                maxStreams,
                budget,
                safeSpent,
                remaining,
                tenant.budgetResetAt(),
                tenant.status().name(),
                tenant.remark(),
                tenant.createdAt(),
                tenant.updatedAt()
        );
    }

    private String generateTenantCode(String tenantName) {
        String slug = tenantName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (slug.isBlank()) {
            slug = "tenant";
        }
        if (slug.length() > 24) {
            slug = slug.substring(0, 24);
        }
        return slug + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
