package com.prismgate.gateway.repository;

import com.prismgate.gateway.config.SchedulerConfig;
import com.prismgate.gateway.domain.entity.UpstreamProvider;
import com.prismgate.gateway.domain.enums.EntityStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 上游大模型供应商表 (pg_upstream_provider) JDBC 仓储。
 */
@Repository
public class UpstreamProviderRepository {

    private static final String SELECT_COLUMNS = """
            SELECT id, provider_code, provider_name, protocol, base_url, api_key,
                   weight, priority, connect_timeout_ms, read_timeout_ms, max_connections,
                   status, created_at, updated_at
            FROM pg_upstream_provider
            """;

    private final JdbcClient jdbcClient;

    private final com.prismgate.gateway.config.UpstreamSecrets secrets;

    public UpstreamProviderRepository(JdbcClient jdbcClient, com.prismgate.gateway.config.UpstreamSecrets secrets) {
        this.secrets = secrets;
        this.jdbcClient = jdbcClient;
    }

    public List<UpstreamProvider> findAllEnabled() {
        SchedulerConfig.assertOffNonBlockingThread("UpstreamProviderRepository.findAllEnabled");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE status = 'ENABLED' ORDER BY priority ASC, id ASC")
                .query(this::mapRow)
                .list();
    }

    public List<UpstreamProvider> findAll() {
        SchedulerConfig.assertOffNonBlockingThread("UpstreamProviderRepository.findAll");
        return jdbcClient.sql(SELECT_COLUMNS + " ORDER BY priority ASC, id ASC")
                .query(this::mapRow)
                .list();
    }

    public Optional<UpstreamProvider> findById(Long id) {
        SchedulerConfig.assertOffNonBlockingThread("UpstreamProviderRepository.findById");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE id = :id")
                .param("id", id)
                .query(this::mapRow)
                .optional();
    }

    public Optional<UpstreamProvider> findByCode(String providerCode) {
        SchedulerConfig.assertOffNonBlockingThread("UpstreamProviderRepository.findByCode");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE provider_code = :code")
                .param("code", providerCode)
                .query(this::mapRow)
                .optional();
    }

    public Optional<UpstreamProvider> findEnabledById(Long id) {
        SchedulerConfig.assertOffNonBlockingThread("UpstreamProviderRepository.findEnabledById");
        return jdbcClient.sql(SELECT_COLUMNS + " WHERE id = :id AND status = 'ENABLED'")
                .param("id", id)
                .query(this::mapRow)
                .optional();
    }

    public Long insert(
            String providerCode,
            String providerName,
            String protocol,
            String baseUrl,
            String apiKey,
            int weight,
            int priority,
            int connectTimeoutMs,
            int readTimeoutMs,
            int maxConnections,
            String status
    ) {
        SchedulerConfig.assertOffNonBlockingThread("UpstreamProviderRepository.insert");
        secrets.resolve(baseUrl, apiKey);
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcClient.sql("""
                INSERT INTO pg_upstream_provider (
                    provider_code, provider_name, protocol, base_url, api_key,
                    weight, priority, connect_timeout_ms, read_timeout_ms, max_connections, status
                ) VALUES (
                    :providerCode, :providerName, :protocol, :baseUrl, :apiKey,
                    :weight, :priority, :connectTimeoutMs, :readTimeoutMs, :maxConnections, :status
                )
                """)
                .param("providerCode", providerCode)
                .param("providerName", providerName)
                .param("protocol", protocol != null && !protocol.isBlank() ? protocol : "OPENAI_COMPATIBLE")
                .param("baseUrl", baseUrl)
                .param("apiKey", apiKey != null ? apiKey : "")
                .param("weight", weight > 0 ? weight : 100)
                .param("priority", priority > 0 ? priority : 1)
                .param("connectTimeoutMs", connectTimeoutMs > 0 ? connectTimeoutMs : 3000)
                .param("readTimeoutMs", readTimeoutMs > 0 ? readTimeoutMs : 60000)
                .param("maxConnections", maxConnections > 0 ? maxConnections : 200)
                .param("status", status != null && !status.isBlank() ? status : "ENABLED")
                .update(keyHolder, "id");
        Number key = keyHolder.getKey();
        return key != null ? key.longValue() : null;
    }

    public int update(
            Long id,
            String providerName,
            String protocol,
            String baseUrl,
            String apiKey,
            int weight,
            int priority,
            int connectTimeoutMs,
            int readTimeoutMs,
            int maxConnections,
            String status
    ) {
        SchedulerConfig.assertOffNonBlockingThread("UpstreamProviderRepository.update");
        secrets.resolve(baseUrl, apiKey);
        if (apiKey != null && !apiKey.isBlank()) {
            return jdbcClient.sql("""
                    UPDATE pg_upstream_provider
                    SET provider_name = :providerName,
                        protocol = :protocol,
                        base_url = :baseUrl,
                        api_key = :apiKey,
                        weight = :weight,
                        priority = :priority,
                        connect_timeout_ms = :connectTimeoutMs,
                        read_timeout_ms = :readTimeoutMs,
                        max_connections = :maxConnections,
                        status = :status
                    WHERE id = :id
                    """)
                    .param("id", id)
                    .param("providerName", providerName)
                    .param("protocol", protocol)
                    .param("baseUrl", baseUrl)
                    .param("apiKey", apiKey)
                    .param("weight", weight)
                    .param("priority", priority)
                    .param("connectTimeoutMs", connectTimeoutMs)
                    .param("readTimeoutMs", readTimeoutMs)
                    .param("maxConnections", maxConnections)
                    .param("status", status)
                    .update();
        }
        return jdbcClient.sql("""
                UPDATE pg_upstream_provider
                SET provider_name = :providerName,
                    protocol = :protocol,
                    base_url = :baseUrl,
                    weight = :weight,
                    priority = :priority,
                    connect_timeout_ms = :connectTimeoutMs,
                    read_timeout_ms = :readTimeoutMs,
                    max_connections = :maxConnections,
                    status = :status
                WHERE id = :id
                """)
                .param("id", id)
                .param("providerName", providerName)
                .param("protocol", protocol)
                .param("baseUrl", baseUrl)
                .param("weight", weight)
                .param("priority", priority)
                .param("connectTimeoutMs", connectTimeoutMs)
                .param("readTimeoutMs", readTimeoutMs)
                .param("maxConnections", maxConnections)
                .param("status", status)
                .update();
    }

    public int updateStatus(Long id, String status) {
        SchedulerConfig.assertOffNonBlockingThread("UpstreamProviderRepository.updateStatus");
        return jdbcClient.sql("UPDATE pg_upstream_provider SET status = :status WHERE id = :id")
                .param("id", id)
                .param("status", status)
                .update();
    }

    public int deleteById(Long id) {
        SchedulerConfig.assertOffNonBlockingThread("UpstreamProviderRepository.deleteById");
        return jdbcClient.sql("DELETE FROM pg_upstream_provider WHERE id = :id")
                .param("id", id)
                .update();
    }

    private UpstreamProvider mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new UpstreamProvider(
                rs.getLong("id"),
                rs.getString("provider_code"),
                rs.getString("provider_name"),
                rs.getString("protocol"),
                rs.getString("base_url"),
                secrets.resolve(rs.getString("base_url"), rs.getString("api_key")),
                rs.getInt("weight"),
                rs.getInt("priority"),
                rs.getInt("connect_timeout_ms"),
                rs.getInt("read_timeout_ms"),
                rs.getInt("max_connections"),
                EntityStatus.fromString(rs.getString("status")),
                toLocalDateTime(rs.getTimestamp("created_at")),
                toLocalDateTime(rs.getTimestamp("updated_at"))
        );
    }

    private LocalDateTime toLocalDateTime(Timestamp ts) {
        return ts != null ? ts.toLocalDateTime() : null;
    }
}
