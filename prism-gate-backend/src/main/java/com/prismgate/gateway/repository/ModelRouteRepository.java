package com.prismgate.gateway.repository;

import com.prismgate.gateway.config.SchedulerConfig;
import com.prismgate.gateway.domain.entity.ModelRoute;
import com.prismgate.gateway.domain.enums.EntityStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 模型路由表 (pg_model_route) JDBC 仓储（完整 CRUD + 缓存 TTL/Pre-TTFT/降级链支持）。
 */
@Repository
public class ModelRouteRepository {

    private static final String SELECT_COLUMNS = """
            SELECT id, logical_model, provider_id, upstream_model, priority, weight,
                   input_price_per_1k, output_price_per_1k,
                   cache_ttl_sec, ttft_timeout_ms, fallback_channel_ids_json,
                   status, created_at, updated_at
            FROM pg_model_route
            """;

    private final JdbcClient jdbcClient;

    public ModelRouteRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public List<ModelRoute> findAllEnabled() {
        SchedulerConfig.assertOffNonBlockingThread("ModelRouteRepository.findAllEnabled");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE status = 'ENABLED' ORDER BY logical_model ASC, priority ASC, id ASC")
                .query(this::mapRow)
                .list();
    }

    public List<ModelRoute> findAll() {
        SchedulerConfig.assertOffNonBlockingThread("ModelRouteRepository.findAll");
        return jdbcClient.sql(SELECT_COLUMNS + " ORDER BY logical_model ASC, priority ASC, id ASC")
                .query(this::mapRow)
                .list();
    }

    public Optional<ModelRoute> findById(Long id) {
        SchedulerConfig.assertOffNonBlockingThread("ModelRouteRepository.findById");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE id = :id")
                .param("id", id)
                .query(this::mapRow)
                .optional();
    }

    public List<ModelRoute> findEnabledByLogicalModel(String logicalModel) {
        SchedulerConfig.assertOffNonBlockingThread("ModelRouteRepository.findEnabledByLogicalModel");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE logical_model = :logicalModel AND status = 'ENABLED' ORDER BY priority ASC, id ASC")
                .param("logicalModel", logicalModel)
                .query(this::mapRow)
                .list();
    }

    public long countByProviderId(Long providerId) {
        SchedulerConfig.assertOffNonBlockingThread("ModelRouteRepository.countByProviderId");
        Long count = jdbcClient.sql("SELECT COUNT(*) FROM pg_model_route WHERE provider_id = :providerId OR CONCAT(',', REPLACE(REPLACE(REPLACE(fallback_channel_ids_json, '[', ''), ']', ''), ' ', ''), ',') LIKE CONCAT('%,', :providerId, ',%')")
                .param("providerId", providerId)
                .query(Long.class)
                .single();
        return count != null ? count : 0L;
    }

    public Long insert(
            String logicalModel,
            Long providerId,
            String upstreamModel,
            int priority,
            int weight,
            BigDecimal inputPricePer1k,
            BigDecimal outputPricePer1k,
            int cacheTtlSec,
            int ttftTimeoutMs,
            String fallbackChannelIdsJson,
            String status
    ) {
        SchedulerConfig.assertOffNonBlockingThread("ModelRouteRepository.insert");
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcClient.sql("""
                INSERT INTO pg_model_route (
                    logical_model, provider_id, upstream_model, priority, weight,
                    input_price_per_1k, output_price_per_1k, cache_ttl_sec, ttft_timeout_ms,
                    fallback_channel_ids_json, status
                ) VALUES (
                    :logicalModel, :providerId, :upstreamModel, :priority, :weight,
                    :inputPricePer1k, :outputPricePer1k, :cacheTtlSec, :ttftTimeoutMs,
                    :fallbackChannelIdsJson, :status
                )
                """)
                .param("logicalModel", logicalModel)
                .param("providerId", providerId)
                .param("upstreamModel", upstreamModel)
                .param("priority", priority > 0 ? priority : 1)
                .param("weight", weight > 0 ? weight : 100)
                .param("inputPricePer1k", inputPricePer1k != null ? inputPricePer1k : BigDecimal.valueOf(0.00015))
                .param("outputPricePer1k", outputPricePer1k != null ? outputPricePer1k : BigDecimal.valueOf(0.00060))
                .param("cacheTtlSec", Math.max(0, cacheTtlSec))
                .param("ttftTimeoutMs", ttftTimeoutMs > 0 ? ttftTimeoutMs : 2500)
                .param("fallbackChannelIdsJson", fallbackChannelIdsJson)
                .param("status", status != null && !status.isBlank() ? status : "ENABLED")
                .update(keyHolder, "id");
        Number key = keyHolder.getKey();
        return key != null ? key.longValue() : null;
    }

    public int update(
            Long id,
            String logicalModel,
            Long providerId,
            String upstreamModel,
            int priority,
            int weight,
            BigDecimal inputPricePer1k,
            BigDecimal outputPricePer1k,
            int cacheTtlSec,
            int ttftTimeoutMs,
            String fallbackChannelIdsJson,
            String status
    ) {
        SchedulerConfig.assertOffNonBlockingThread("ModelRouteRepository.update");
        return jdbcClient.sql("""
                UPDATE pg_model_route
                SET logical_model = :logicalModel,
                    provider_id = :providerId,
                    upstream_model = :upstreamModel,
                    priority = :priority,
                    weight = :weight,
                    input_price_per_1k = :inputPricePer1k,
                    output_price_per_1k = :outputPricePer1k,
                    cache_ttl_sec = :cacheTtlSec,
                    ttft_timeout_ms = :ttftTimeoutMs,
                    fallback_channel_ids_json = :fallbackChannelIdsJson,
                    status = :status
                WHERE id = :id
                """)
                .param("id", id)
                .param("logicalModel", logicalModel)
                .param("providerId", providerId)
                .param("upstreamModel", upstreamModel)
                .param("priority", priority)
                .param("weight", weight)
                .param("inputPricePer1k", inputPricePer1k)
                .param("outputPricePer1k", outputPricePer1k)
                .param("cacheTtlSec", Math.max(0, cacheTtlSec))
                .param("ttftTimeoutMs", ttftTimeoutMs > 0 ? ttftTimeoutMs : 2500)
                .param("fallbackChannelIdsJson", fallbackChannelIdsJson)
                .param("status", status)
                .update();
    }

    public int deleteById(Long id) {
        SchedulerConfig.assertOffNonBlockingThread("ModelRouteRepository.deleteById");
        return jdbcClient.sql("DELETE FROM pg_model_route WHERE id = :id")
                .param("id", id)
                .update();
    }

    private ModelRoute mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new ModelRoute(
                rs.getLong("id"),
                rs.getString("logical_model"),
                rs.getLong("provider_id"),
                rs.getString("upstream_model"),
                rs.getInt("priority"),
                rs.getInt("weight"),
                rs.getBigDecimal("input_price_per_1k"),
                rs.getBigDecimal("output_price_per_1k"),
                rs.getInt("cache_ttl_sec"),
                rs.getInt("ttft_timeout_ms"),
                rs.getString("fallback_channel_ids_json"),
                EntityStatus.fromString(rs.getString("status")),
                toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        );
    }

    private LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts != null ? ts.toLocalDateTime() : null;
    }
}
