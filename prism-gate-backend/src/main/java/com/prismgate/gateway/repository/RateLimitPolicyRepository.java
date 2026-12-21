package com.prismgate.gateway.repository;

import com.prismgate.gateway.config.SchedulerConfig;
import com.prismgate.gateway.domain.entity.RateLimitPolicy;
import com.prismgate.gateway.domain.enums.EntityStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 限流与流量治理策略表 (pg_rate_limit_policy) JDBC 仓储。
 */
@Repository
public class RateLimitPolicyRepository {

    private static final String SELECT_COLUMNS = """
            SELECT id, policy_name, tenant_id, logical_model, rpm_limit, tpm_limit,
                   max_concurrent_streams, burst_capacity, status, created_at, updated_at
            FROM pg_rate_limit_policy
            """;

    private final JdbcClient jdbcClient;

    public RateLimitPolicyRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public List<RateLimitPolicy> findAllEnabled() {
        SchedulerConfig.assertOffNonBlockingThread("RateLimitPolicyRepository.findAllEnabled");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE status = 'ENABLED' ORDER BY id ASC")
                .query(this::mapRow)
                .list();
    }

    public List<RateLimitPolicy> findAll() {
        SchedulerConfig.assertOffNonBlockingThread("RateLimitPolicyRepository.findAll");
        return jdbcClient.sql(SELECT_COLUMNS + " ORDER BY id ASC")
                .query(this::mapRow)
                .list();
    }

    public Optional<RateLimitPolicy> findDefaultByTenantId(Long tenantId) {
        SchedulerConfig.assertOffNonBlockingThread("RateLimitPolicyRepository.findDefaultByTenantId");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE tenant_id = :tenantId AND logical_model = '*'")
                .param("tenantId", tenantId)
                .query(this::mapRow)
                .optional();
    }

    public void upsertTenantDefaultPolicy(Long tenantId, String policyName, int rpmLimit, int tpmLimit, int maxConcurrentStreams) {
        SchedulerConfig.assertOffNonBlockingThread("RateLimitPolicyRepository.upsertTenantDefaultPolicy");
        Optional<RateLimitPolicy> existing = findDefaultByTenantId(tenantId);
        int safeRpm = Math.max(1, rpmLimit);
        int safeTpm = Math.max(100, tpmLimit);
        int safeStreams = Math.max(1, maxConcurrentStreams);
        if (existing.isPresent()) {
            jdbcClient.sql("""
                    UPDATE pg_rate_limit_policy
                    SET rpm_limit = :rpmLimit,
                        tpm_limit = :tpmLimit,
                        max_concurrent_streams = :maxStreams,
                        burst_capacity = :burst,
                        status = 'ENABLED'
                    WHERE id = :id
                    """)
                    .param("id", existing.get().id())
                    .param("rpmLimit", safeRpm)
                    .param("tpmLimit", safeTpm)
                    .param("maxStreams", safeStreams)
                    .param("burst", Math.min(safeRpm, 100))
                    .update();
        } else {
            jdbcClient.sql("""
                    INSERT INTO pg_rate_limit_policy (
                        policy_name, tenant_id, logical_model, rpm_limit, tpm_limit, max_concurrent_streams, burst_capacity, status
                    ) VALUES (
                        :policyName, :tenantId, '*', :rpmLimit, :tpmLimit, :maxStreams, :burst, 'ENABLED'
                    )
                    """)
                    .param("policyName", policyName)
                    .param("tenantId", tenantId)
                    .param("rpmLimit", safeRpm)
                    .param("tpmLimit", safeTpm)
                    .param("maxStreams", safeStreams)
                    .param("burst", Math.min(safeRpm, 100))
                    .update();
        }
    }

    public int deleteByTenantId(Long tenantId) {
        SchedulerConfig.assertOffNonBlockingThread("RateLimitPolicyRepository.deleteByTenantId");
        return jdbcClient.sql("DELETE FROM pg_rate_limit_policy WHERE tenant_id = :tenantId")
                .param("tenantId", tenantId)
                .update();
    }

    private RateLimitPolicy mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new RateLimitPolicy(
                rs.getLong("id"),
                rs.getString("policy_name"),
                rs.getLong("tenant_id"),
                rs.getString("logical_model"),
                rs.getInt("rpm_limit"),
                rs.getInt("tpm_limit"),
                rs.getInt("max_concurrent_streams"),
                rs.getInt("burst_capacity"),
                EntityStatus.fromString(rs.getString("status")),
                toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        );
    }

    private LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts != null ? ts.toLocalDateTime() : null;
    }
}
