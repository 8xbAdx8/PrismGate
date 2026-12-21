package com.prismgate.gateway.repository;

import com.prismgate.gateway.config.SchedulerConfig;
import com.prismgate.gateway.domain.entity.Tenant;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 租户表 (pg_tenant) JDBC 仓储（仅允许在 boundedElastic 线程调用）。
 */
@Repository
public class TenantRepository {

    private static final String SELECT_COLUMNS = """
            SELECT id, tenant_code, tenant_name, api_key_hash, api_key_prefix,
                   status, monthly_budget_usd, budget_reset_at, remark, created_at, updated_at
            FROM pg_tenant
            """;

    private final JdbcClient jdbcClient;

    public TenantRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public List<Tenant> findAllEnabled() {
        SchedulerConfig.assertOffNonBlockingThread("TenantRepository.findAllEnabled");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE status = 'ENABLED' ORDER BY id ASC")
                .query(this::mapRow)
                .list();
    }

    public List<Tenant> findAll() {
        SchedulerConfig.assertOffNonBlockingThread("TenantRepository.findAll");
        return jdbcClient.sql(SELECT_COLUMNS + " ORDER BY id ASC")
                .query(this::mapRow)
                .list();
    }

    public Optional<Tenant> findById(Long id) {
        SchedulerConfig.assertOffNonBlockingThread("TenantRepository.findById");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE id = :id")
                .param("id", id)
                .query(this::mapRow)
                .optional();
    }

    public Optional<Tenant> findEnabledByApiKeyHash(String apiKeyHash) {
        SchedulerConfig.assertOffNonBlockingThread("TenantRepository.findEnabledByApiKeyHash");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE api_key_hash = :apiKeyHash AND status = 'ENABLED'")
                .param("apiKeyHash", apiKeyHash)
                .query(this::mapRow)
                .optional();
    }

    public Long insert(
            String tenantCode,
            String tenantName,
            String apiKeyHash,
            String apiKeyPrefix,
            BigDecimal monthlyBudgetUsd,
            String remark
    ) {
        SchedulerConfig.assertOffNonBlockingThread("TenantRepository.insert");
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcClient.sql("""
                INSERT INTO pg_tenant (
                    tenant_code, tenant_name, api_key_hash, api_key_prefix, status, monthly_budget_usd, remark
                ) VALUES (
                    :tenantCode, :tenantName, :apiKeyHash, :apiKeyPrefix, 'ENABLED', :monthlyBudgetUsd, :remark
                )
                """)
                .param("tenantCode", tenantCode)
                .param("tenantName", tenantName)
                .param("apiKeyHash", apiKeyHash)
                .param("apiKeyPrefix", apiKeyPrefix)
                .param("monthlyBudgetUsd", monthlyBudgetUsd != null ? monthlyBudgetUsd : BigDecimal.valueOf(100))
                .param("remark", remark)
                .update(keyHolder, "id");
        Number key = keyHolder.getKey();
        return key != null ? key.longValue() : null;
    }

    public int update(Long id, String tenantName, BigDecimal monthlyBudgetUsd, String status, String remark) {
        SchedulerConfig.assertOffNonBlockingThread("TenantRepository.update");
        return jdbcClient.sql("""
                UPDATE pg_tenant
                SET tenant_name = :tenantName,
                    monthly_budget_usd = :monthlyBudgetUsd,
                    status = :status,
                    remark = :remark
                WHERE id = :id
                """)
                .param("id", id)
                .param("tenantName", tenantName)
                .param("monthlyBudgetUsd", monthlyBudgetUsd)
                .param("status", status)
                .param("remark", remark)
                .update();
    }

    public int updateStatus(Long id, String status) {
        SchedulerConfig.assertOffNonBlockingThread("TenantRepository.updateStatus");
        return jdbcClient.sql("UPDATE pg_tenant SET status = :status WHERE id = :id")
                .param("id", id)
                .param("status", status)
                .update();
    }

    public int resetBudgetUsage(Long id) {
        SchedulerConfig.assertOffNonBlockingThread("TenantRepository.resetBudgetUsage");
        return jdbcClient.sql("UPDATE pg_tenant SET budget_reset_at = :now WHERE id = :id")
                .param("id", id)
                .param("now", Timestamp.valueOf(LocalDateTime.now()))
                .update();
    }

    public int deleteById(Long id) {
        SchedulerConfig.assertOffNonBlockingThread("TenantRepository.deleteById");
        return jdbcClient.sql("DELETE FROM pg_tenant WHERE id = :id")
                .param("id", id)
                .update();
    }

    /**
     * 汇总每个租户自最近一次 budget_reset_at 以来的真实消费金额 (USD)。
     */
    public Map<Long, BigDecimal> findSpentUsdByTenant() {
        SchedulerConfig.assertOffNonBlockingThread("TenantRepository.findSpentUsdByTenant");
        Map<Long, BigDecimal> map = new HashMap<>();
        jdbcClient.sql("""
                SELECT t.id AS tenant_id,
                       COALESCE(SUM(l.amount_usd), 0) AS spent_usd
                FROM pg_tenant t
                LEFT JOIN pg_usage_ledger l
                  ON l.tenant_id = t.id AND l.state='SETTLED' AND l.created_at >= :start
                 AND (t.budget_reset_at IS NULL OR l.created_at >= t.budget_reset_at)
                GROUP BY t.id
                """)
                .param("start", LocalDateTime.now().toLocalDate().withDayOfMonth(1).atStartOfDay())
                .query(rs -> {
                    map.put(rs.getLong("tenant_id"), rs.getBigDecimal("spent_usd"));
                });
        return map;
    }

    private Tenant mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new Tenant(
                rs.getLong("id"),
                rs.getString("tenant_code"),
                rs.getString("tenant_name"),
                rs.getString("api_key_hash"),
                rs.getString("api_key_prefix"),
                EntityStatus.fromString(rs.getString("status")),
                rs.getBigDecimal("monthly_budget_usd"),
                toLocalDateTime(rs.getTimestamp("budget_reset_at")),
                rs.getString("remark"),
                toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        );
    }

    private LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts != null ? ts.toLocalDateTime() : null;
    }
}
