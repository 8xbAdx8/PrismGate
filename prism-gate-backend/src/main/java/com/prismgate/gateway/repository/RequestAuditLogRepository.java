package com.prismgate.gateway.repository;

import com.prismgate.gateway.config.SchedulerConfig;
import com.prismgate.gateway.domain.entity.RequestAuditLog;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 请求审计日志表 (pg_request_audit_log) JDBC 仓储。
 * 支持高性能批量写库、多条件分页检索、单条 Trace 详情及大盘今日/趋势统计聚合。
 */
@Repository
public class RequestAuditLogRepository {

    private static final String BATCH_INSERT_SQL = """
            INSERT INTO pg_request_audit_log (
                request_id, trace_id, tenant_id, tenant_code, api_key_prefix,
                requested_model, resolved_provider_code, upstream_model,
                is_stream, is_fallback, is_cache_hit, http_status, finish_reason, ttft_ms, total_latency_ms,
                prompt_tokens, completion_tokens, total_tokens, estimated_cost_usd,
                error_code, error_message, client_ip, created_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String SELECT_COLUMNS = """
            SELECT id, request_id, trace_id, tenant_id, tenant_code, api_key_prefix,
                   requested_model, resolved_provider_code, upstream_model,
                   is_stream, is_fallback, is_cache_hit, http_status, finish_reason, ttft_ms, total_latency_ms,
                   prompt_tokens, completion_tokens, total_tokens, estimated_cost_usd,
                   error_code, error_message, client_ip, created_at
            FROM pg_request_audit_log
            """;

    private static final DateTimeFormatter MINUTE_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private final JdbcTemplate jdbcTemplate;
    private final JdbcClient jdbcClient;

    public RequestAuditLogRepository(JdbcTemplate jdbcTemplate, JdbcClient jdbcClient) {
        this.jdbcTemplate = jdbcTemplate;
        this.jdbcClient = jdbcClient;
    }

    public int batchInsert(List<RequestAuditLog> batch) {
        SchedulerConfig.assertOffNonBlockingThread("RequestAuditLogRepository.batchInsert");
        if (batch == null || batch.isEmpty()) {
            return 0;
        }
        int[] counts = jdbcTemplate.batchUpdate(BATCH_INSERT_SQL, new BatchPreparedStatementSetter() {
            @Override
            public void setValues(PreparedStatement ps, int i) throws SQLException {
                RequestAuditLog log = batch.get(i);
                ps.setString(1, log.requestId());
                setNullableString(ps, 2, log.traceId());
                setNullableLong(ps, 3, log.tenantId());
                setNullableString(ps, 4, log.tenantCode());
                setNullableString(ps, 5, log.apiKeyPrefix());
                setNullableString(ps, 6, log.requestedModel());
                setNullableString(ps, 7, log.resolvedProviderCode());
                setNullableString(ps, 8, log.upstreamModel());
                ps.setInt(9, log.stream() ? 1 : 0);
                ps.setInt(10, log.fallback() ? 1 : 0);
                ps.setInt(11, log.cacheHit() ? 1 : 0);
                ps.setInt(12, log.httpStatus());
                setNullableString(ps, 13, log.finishReason());
                setNullableLong(ps, 14, log.ttftMs());
                ps.setLong(15, log.totalLatencyMs());
                ps.setInt(16, log.promptTokens());
                ps.setInt(17, log.completionTokens());
                ps.setInt(18, log.totalTokens());
                ps.setBigDecimal(19, log.estimatedCostUsd() != null ? log.estimatedCostUsd() : BigDecimal.ZERO);
                setNullableString(ps, 20, log.errorCode());
                setNullableString(ps, 21, truncate(log.errorMessage(), 500));
                setNullableString(ps, 22, log.clientIp());
                LocalDateTime createdAt = log.createdAt() != null ? log.createdAt() : LocalDateTime.now();
                ps.setTimestamp(23, Timestamp.valueOf(createdAt));
            }

            @Override
            public int getBatchSize() {
                return batch.size();
            }
        });
        return counts.length;
    }

    public List<RequestAuditLog> findRecent(int limit, int offset) {
        SchedulerConfig.assertOffNonBlockingThread("RequestAuditLogRepository.findRecent");
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        return jdbcClient.sql(SELECT_COLUMNS + " ORDER BY id DESC LIMIT :limit OFFSET :offset")
                .param("limit", safeLimit)
                .param("offset", safeOffset)
                .query(this::mapRow)
                .list();
    }

    public Optional<RequestAuditLog> findByTraceIdOrRequestId(String idOrTrace) {
        SchedulerConfig.assertOffNonBlockingThread("RequestAuditLogRepository.findByTraceIdOrRequestId");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE trace_id = :key OR request_id = :key ORDER BY id DESC LIMIT 1")
                .param("key", idOrTrace)
                .query(this::mapRow)
                .optional();
    }

    public List<RequestAuditLog> search(
            String traceId,
            String tenantName,
            String providerCode,
            String model,
            Integer statusCode,
            Boolean isFallback,
            Boolean isCacheHit,
            LocalDateTime startTime,
            LocalDateTime endTime,
            int limit,
            int offset
    ) {
        SchedulerConfig.assertOffNonBlockingThread("RequestAuditLogRepository.search");
        StringBuilder sql = new StringBuilder("""
                SELECT l.id, l.request_id, l.trace_id, l.tenant_id, l.tenant_code, l.api_key_prefix,
                       l.requested_model, l.resolved_provider_code, l.upstream_model,
                       l.is_stream, l.is_fallback, l.is_cache_hit, l.http_status, l.finish_reason,
                       l.ttft_ms, l.total_latency_ms, l.prompt_tokens, l.completion_tokens, l.total_tokens,
                       l.estimated_cost_usd, l.error_code, l.error_message, l.client_ip, l.created_at
                FROM pg_request_audit_log l
                LEFT JOIN pg_tenant t ON l.tenant_id = t.id
                WHERE 1=1
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        appendFilters(sql, params, traceId, tenantName, providerCode, model, statusCode, isFallback, isCacheHit, startTime, endTime);
        sql.append(" ORDER BY l.id DESC LIMIT :limit OFFSET :offset");
        params.put("limit", Math.max(1, Math.min(limit, 200)));
        params.put("offset", Math.max(0, offset));

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query(this::mapRow).list();
    }

    public long countSearch(
            String traceId,
            String tenantName,
            String providerCode,
            String model,
            Integer statusCode,
            Boolean isFallback,
            Boolean isCacheHit,
            LocalDateTime startTime,
            LocalDateTime endTime
    ) {
        SchedulerConfig.assertOffNonBlockingThread("RequestAuditLogRepository.countSearch");
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(*)
                FROM pg_request_audit_log l
                LEFT JOIN pg_tenant t ON l.tenant_id = t.id
                WHERE 1=1
                """);
        Map<String, Object> params = new LinkedHashMap<>();
        appendFilters(sql, params, traceId, tenantName, providerCode, model, statusCode, isFallback, isCacheHit, startTime, endTime);

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        Long count = spec.query(Long.class).single();
        return count != null ? count : 0L;
    }

    private void appendFilters(
            StringBuilder sql,
            Map<String, Object> params,
            String traceId,
            String tenantName,
            String providerCode,
            String model,
            Integer statusCode,
            Boolean isFallback,
            Boolean isCacheHit,
            LocalDateTime startTime,
            LocalDateTime endTime
    ) {
        if (traceId != null && !traceId.isBlank()) {
            sql.append(" AND (l.trace_id LIKE :traceLike OR l.request_id LIKE :traceLike)");
            params.put("traceLike", "%" + traceId.trim() + "%");
        }
        if (tenantName != null && !tenantName.isBlank()) {
            sql.append(" AND (l.tenant_code LIKE :tenantLike OR t.tenant_name LIKE :tenantLike)");
            params.put("tenantLike", "%" + tenantName.trim() + "%");
        }
        if (providerCode != null && !providerCode.isBlank()) {
            sql.append(" AND l.resolved_provider_code = :providerCode");
            params.put("providerCode", providerCode.trim());
        }
        if (model != null && !model.isBlank()) {
            sql.append(" AND l.requested_model = :model");
            params.put("model", model.trim());
        }
        if (statusCode != null) {
            sql.append(" AND l.http_status = :statusCode");
            params.put("statusCode", statusCode);
        }
        if (isFallback != null) {
            sql.append(" AND l.is_fallback = :isFallback");
            params.put("isFallback", isFallback ? 1 : 0);
        }
        if (isCacheHit != null) {
            sql.append(" AND l.is_cache_hit = :isCacheHit");
            params.put("isCacheHit", isCacheHit ? 1 : 0);
        }
        if (startTime != null) {
            sql.append(" AND l.created_at >= :startTime");
            params.put("startTime", Timestamp.valueOf(startTime));
        }
        if (endTime != null) {
            sql.append(" AND l.created_at <= :endTime");
            params.put("endTime", Timestamp.valueOf(endTime));
        }
    }

    /**
     * 查询今日核心指标统计（总请求数、成功数、缓存命中数、降级数、总 Token、总花费、缓存节省估算费用）。
     */
    public TodayMetricsSummary queryTodaySummary() {
        SchedulerConfig.assertOffNonBlockingThread("RequestAuditLogRepository.queryTodaySummary");
        LocalDateTime startOfDay = LocalDate.now().atStartOfDay();
        return jdbcClient.sql("""
                SELECT COUNT(*) AS total_reqs,
                       COALESCE(SUM(CASE WHEN http_status >= 200 AND http_status < 300 AND finish_reason = 'COMPLETE' THEN 1 ELSE 0 END), 0) AS success_reqs,
                       COALESCE(SUM(CASE WHEN is_cache_hit = 1 THEN 1 ELSE 0 END), 0) AS cache_hits,
                       COALESCE(SUM(CASE WHEN is_fallback = 1 THEN 1 ELSE 0 END), 0) AS fallbacks,
                       COALESCE(SUM(total_tokens), 0) AS total_tokens,
                       COALESCE(SUM(estimated_cost_usd), 0) AS total_cost_usd,
                       COALESCE(SUM(CASE WHEN is_cache_hit = 1 THEN total_tokens ELSE 0 END), 0) AS cached_tokens
                FROM pg_request_audit_log
                WHERE created_at >= :startOfDay
                """)
                .param("startOfDay", Timestamp.valueOf(startOfDay))
                .query((rs, rowNum) -> {
                    long total = rs.getLong("total_reqs");
                    long success = rs.getLong("success_reqs");
                    long cacheHits = rs.getLong("cache_hits");
                    long fallbacks = rs.getLong("fallbacks");
                    long totalTokens = rs.getLong("total_tokens");
                    BigDecimal totalCost = rs.getBigDecimal("total_cost_usd");
                    long cachedTokens = rs.getLong("cached_tokens");
                    // 缓存命中跳过上游，按平均单价 $0.0005 / 1k tokens 估算节省费用
                    BigDecimal savedUsd = BigDecimal.valueOf(cachedTokens)
                            .multiply(BigDecimal.valueOf(0.0005))
                            .divide(BigDecimal.valueOf(1000), 6, java.math.RoundingMode.HALF_UP);
                    return new TodayMetricsSummary(total, success, cacheHits, fallbacks, totalTokens, totalCost, savedUsd);
                })
                .single();
    }

    /**
     * 查询今日 Top 租户成本与 Token 排行。
     */
    public List<TenantCostRank> queryTopTenantCosts(int limit) {
        SchedulerConfig.assertOffNonBlockingThread("RequestAuditLogRepository.queryTopTenantCosts");
        LocalDateTime startOfDay = LocalDate.now().atStartOfDay();
        return jdbcClient.sql("""
                SELECT COALESCE(t.tenant_name, l.tenant_code, '未知租户') AS tenant_name,
                       COALESCE(l.tenant_code, 'unknown') AS tenant_code,
                       COUNT(*) AS requests,
                       COALESCE(SUM(l.total_tokens), 0) AS total_tokens,
                       COALESCE(SUM(l.estimated_cost_usd), 0) AS cost_usd
                FROM pg_request_audit_log l
                LEFT JOIN pg_tenant t ON l.tenant_id = t.id
                WHERE l.created_at >= :startOfDay AND l.tenant_id IS NOT NULL
                GROUP BY l.tenant_id, t.tenant_name, l.tenant_code
                ORDER BY total_tokens DESC, cost_usd DESC
                LIMIT :limit
                """)
                .param("startOfDay", Timestamp.valueOf(startOfDay))
                .param("limit", Math.max(1, Math.min(limit, 20)))
                .query((rs, rowNum) -> new TenantCostRank(
                        rs.getString("tenant_name"),
                        rs.getString("tenant_code"),
                        rs.getLong("requests"),
                        rs.getLong("total_tokens"),
                        rs.getBigDecimal("cost_usd")
                ))
                .list();
    }

    /**
     * 查询最近 15 分钟按分钟聚合的请求数、错误数与平均 TTFT 趋势。
     */
    public List<MinuteTrendPoint> queryLast15MinTrend() {
        SchedulerConfig.assertOffNonBlockingThread("RequestAuditLogRepository.queryLast15MinTrend");
        LocalDateTime now = LocalDateTime.now().withSecond(0).withNano(0);
        LocalDateTime start = now.minusMinutes(14);

        List<RequestAuditLog> recent = jdbcClient.sql(SELECT_COLUMNS + " WHERE created_at >= :start ORDER BY created_at ASC")
                .param("start", Timestamp.valueOf(start))
                .query(this::mapRow)
                .list();

        Map<String, long[]> buckets = new LinkedHashMap<>();
        for (int i = 0; i < 15; i++) {
            String key = MINUTE_FMT.format(start.plusMinutes(i));
            // [0]=requests, [1]=errors, [2]=ttftSum, [3]=ttftCount
            buckets.put(key, new long[4]);
        }
        for (RequestAuditLog log : recent) {
            if (log.createdAt() == null) continue;
            String key = MINUTE_FMT.format(log.createdAt());
            long[] arr = buckets.get(key);
            if (arr != null) {
                arr[0]++;
                if (log.httpStatus() >= 400) arr[1]++;
                if (log.ttftMs() != null) {
                    arr[2] += log.ttftMs();
                    arr[3]++;
                }
            }
        }

        List<MinuteTrendPoint> points = new ArrayList<>(15);
        for (Map.Entry<String, long[]> e : buckets.entrySet()) {
            long[] v = e.getValue();
            double avgTtft = v[3] > 0 ? Math.round(((double) v[2] / v[3]) * 10.0) / 10.0 : 0.0;
            points.add(new MinuteTrendPoint(e.getKey(), v[0], v[1], avgTtft));
        }
        return points;
    }

    public long countAll() {
        SchedulerConfig.assertOffNonBlockingThread("RequestAuditLogRepository.countAll");
        Long count = jdbcClient.sql("SELECT COUNT(*) FROM pg_request_audit_log")
                .query(Long.class)
                .single();
        return count != null ? count : 0L;
    }

    private RequestAuditLog mapRow(ResultSet rs, int rowNum) throws SQLException {
        long ttft = rs.getLong("ttft_ms");
        Long ttftObj = rs.wasNull() ? null : ttft;
        long tenantId = rs.getLong("tenant_id");
        Long tenantIdObj = rs.wasNull() ? null : tenantId;
        Timestamp createdTs = rs.getTimestamp("created_at");

        return new RequestAuditLog(
                rs.getLong("id"),
                rs.getString("request_id"),
                rs.getString("trace_id"),
                tenantIdObj,
                rs.getString("tenant_code"),
                rs.getString("api_key_prefix"),
                rs.getString("requested_model"),
                rs.getString("resolved_provider_code"),
                rs.getString("upstream_model"),
                rs.getInt("is_stream") == 1,
                rs.getInt("is_fallback") == 1,
                rs.getInt("is_cache_hit") == 1,
                rs.getInt("http_status"),
                rs.getString("finish_reason"),
                ttftObj,
                rs.getLong("total_latency_ms"),
                rs.getInt("prompt_tokens"),
                rs.getInt("completion_tokens"),
                rs.getInt("total_tokens"),
                rs.getBigDecimal("estimated_cost_usd"),
                rs.getString("error_code"),
                rs.getString("error_message"),
                rs.getString("client_ip"),
                createdTs != null ? createdTs.toLocalDateTime() : null
        );
    }

    private void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.BIGINT);
        } else {
            ps.setLong(index, value);
        }
    }

    private String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen);
    }

    public record TodayMetricsSummary(
            long totalRequests,
            long successRequests,
            long cacheHits,
            long fallbacks,
            long totalTokens,
            BigDecimal totalCostUsd,
            BigDecimal estimatedSavedUsd
    ) {
    }

    public record TenantCostRank(
            String tenantName,
            String tenantCode,
            long requests,
            long totalTokens,
            BigDecimal costUsd
    ) {
    }

    public record MinuteTrendPoint(
            String minute,
            long requests,
            long errors,
            double avgTtftMs
    ) {
    }
}
