package com.prismgate.gateway.repository;

import com.prismgate.gateway.config.SchedulerConfig;
import com.prismgate.gateway.domain.entity.GatewayAlertEvent;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 网关治理告警事件表 (gateway_alert_event) JDBC 仓储。
 */
@Repository
public class GatewayAlertEventRepository {

    private static final String INSERT_SQL = """
            INSERT INTO gateway_alert_event (
                event_type, severity, provider_code, tenant_id, request_id, message, details_json, acknowledged, created_at
            ) VALUES (
                :eventType, :severity, :providerCode, :tenantId, :requestId, :message, :detailsJson, 0, :createdAt
            )
            """;

    private static final String SELECT_COLUMNS = """
            SELECT id, event_type, severity, provider_code, tenant_id, request_id,
                   message, details_json, acknowledged, acknowledged_at, created_at
            FROM gateway_alert_event
            """;

    private final JdbcClient jdbcClient;

    public GatewayAlertEventRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public int insert(GatewayAlertEvent event) {
        SchedulerConfig.assertOffNonBlockingThread("GatewayAlertEventRepository.insert");
        LocalDateTime createdAt = event.createdAt() != null ? event.createdAt() : LocalDateTime.now();
        return jdbcClient.sql(INSERT_SQL)
                .param("eventType", event.eventType())
                .param("severity", event.severity())
                .param("providerCode", event.providerCode())
                .param("tenantId", event.tenantId())
                .param("requestId", event.requestId())
                .param("message", truncate(event.message(), 500))
                .param("detailsJson", event.detailsJson())
                .param("createdAt", Timestamp.valueOf(createdAt))
                .update();
    }

    public List<GatewayAlertEvent> findRecent(int limit, int offset) {
        SchedulerConfig.assertOffNonBlockingThread("GatewayAlertEventRepository.findRecent");
        int safeLimit = Math.max(1, Math.min(limit, 200));
        int safeOffset = Math.max(0, offset);
        return jdbcClient.sql(SELECT_COLUMNS + " ORDER BY id DESC LIMIT :limit OFFSET :offset")
                .param("limit", safeLimit)
                .param("offset", safeOffset)
                .query(this::mapRow)
                .list();
    }

    public List<GatewayAlertEvent> findFiltered(Boolean acknowledged, String eventType, int limit, int offset) {
        SchedulerConfig.assertOffNonBlockingThread("GatewayAlertEventRepository.findFiltered");
        StringBuilder sql = new StringBuilder(SELECT_COLUMNS).append(" WHERE 1=1");
        if (acknowledged != null) {
            sql.append(" AND acknowledged = :ack");
        }
        if (eventType != null && !eventType.isBlank()) {
            sql.append(" AND event_type = :eventType");
        }
        sql.append(" ORDER BY id DESC LIMIT :limit OFFSET :offset");

        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString())
                .param("limit", Math.max(1, Math.min(limit, 200)))
                .param("offset", Math.max(0, offset));
        if (acknowledged != null) {
            spec = spec.param("ack", acknowledged ? 1 : 0);
        }
        if (eventType != null && !eventType.isBlank()) {
            spec = spec.param("eventType", eventType.trim());
        }
        return spec.query(this::mapRow).list();
    }

    public long countFiltered(Boolean acknowledged, String eventType) {
        SchedulerConfig.assertOffNonBlockingThread("GatewayAlertEventRepository.countFiltered");
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM gateway_alert_event WHERE 1=1");
        if (acknowledged != null) {
            sql.append(" AND acknowledged = :ack");
        }
        if (eventType != null && !eventType.isBlank()) {
            sql.append(" AND event_type = :eventType");
        }
        JdbcClient.StatementSpec spec = jdbcClient.sql(sql.toString());
        if (acknowledged != null) {
            spec = spec.param("ack", acknowledged ? 1 : 0);
        }
        if (eventType != null && !eventType.isBlank()) {
            spec = spec.param("eventType", eventType.trim());
        }
        Long count = spec.query(Long.class).single();
        return count != null ? count : 0L;
    }

    public int acknowledge(Long id) {
        SchedulerConfig.assertOffNonBlockingThread("GatewayAlertEventRepository.acknowledge");
        return jdbcClient.sql("UPDATE gateway_alert_event SET acknowledged = 1, acknowledged_at = :now WHERE id = :id")
                .param("id", id)
                .param("now", Timestamp.valueOf(LocalDateTime.now()))
                .update();
    }

    public long countAll() {
        SchedulerConfig.assertOffNonBlockingThread("GatewayAlertEventRepository.countAll");
        Long count = jdbcClient.sql("SELECT COUNT(*) FROM gateway_alert_event")
                .query(Long.class)
                .single();
        return count != null ? count : 0L;
    }

    private GatewayAlertEvent mapRow(ResultSet rs, int rowNum) throws SQLException {
        long tenantId = rs.getLong("tenant_id");
        Long tenantIdObj = rs.wasNull() ? null : tenantId;
        Timestamp createdTs = rs.getTimestamp("created_at");
        Timestamp ackTs = rs.getTimestamp("acknowledged_at");
        return new GatewayAlertEvent(
                rs.getLong("id"),
                rs.getString("event_type"),
                rs.getString("severity"),
                rs.getString("provider_code"),
                tenantIdObj,
                rs.getString("request_id"),
                rs.getString("message"),
                rs.getString("details_json"),
                rs.getInt("acknowledged") == 1,
                ackTs != null ? ackTs.toLocalDateTime() : null,
                createdTs != null ? createdTs.toLocalDateTime() : null
        );
    }

    private String truncate(String s, int maxLen) {
        if (s == null || s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen);
    }
}
