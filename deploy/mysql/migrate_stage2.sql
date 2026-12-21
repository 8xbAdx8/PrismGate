-- ============================================================================
-- PrismGate 阶段 1 -> 阶段 2 增量幂等迁移脚本（MySQL 8.4）
-- ============================================================================
USE `prism_gate`;

-- 1. 扩展 pg_model_route 表字段（忽略已存在列错误时可按需执行，或使用存储过程幂等检查）
DROP PROCEDURE IF EXISTS `pg_migrate_stage2`;
DELIMITER //
CREATE PROCEDURE `pg_migrate_stage2`()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pg_model_route' AND COLUMN_NAME = 'cache_ttl_sec'
    ) THEN
        ALTER TABLE `pg_model_route` ADD COLUMN `cache_ttl_sec` INT NOT NULL DEFAULT 0 COMMENT '精确响应缓存 TTL (秒)，0 表示关闭' AFTER `output_price_per_1k`;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pg_model_route' AND COLUMN_NAME = 'ttft_timeout_ms'
    ) THEN
        ALTER TABLE `pg_model_route` ADD COLUMN `ttft_timeout_ms` INT NOT NULL DEFAULT 3000 COMMENT 'Pre-TTFT 首字超时阈值 (ms)' AFTER `cache_ttl_sec`;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pg_model_route' AND COLUMN_NAME = 'fallback_channel_ids_json'
    ) THEN
        ALTER TABLE `pg_model_route` ADD COLUMN `fallback_channel_ids_json` VARCHAR(255) DEFAULT NULL COMMENT '降级备选渠道 ID 列表 JSON' AFTER `ttft_timeout_ms`;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pg_request_audit_log' AND COLUMN_NAME = 'is_fallback'
    ) THEN
        ALTER TABLE `pg_request_audit_log` ADD COLUMN `is_fallback` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否触发了 Pre-TTFT 降级回退' AFTER `is_stream`;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pg_request_audit_log' AND COLUMN_NAME = 'is_cache_hit'
    ) THEN
        ALTER TABLE `pg_request_audit_log` ADD COLUMN `is_cache_hit` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否命中精确响应缓存' AFTER `is_fallback`;
    END IF;
END //
DELIMITER ;

CALL `pg_migrate_stage2`();
DROP PROCEDURE IF EXISTS `pg_migrate_stage2`;

-- 2. 新增告警事件表 gateway_alert_event
CREATE TABLE IF NOT EXISTS `gateway_alert_event` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键 ID',
    `event_type`    VARCHAR(64)  NOT NULL COMMENT '事件类型',
    `severity`      VARCHAR(16)  NOT NULL DEFAULT 'WARN' COMMENT '告警级别',
    `provider_code` VARCHAR(64)           DEFAULT NULL COMMENT '关联上游渠道编码',
    `tenant_id`     BIGINT                DEFAULT NULL COMMENT '关联租户 ID',
    `request_id`    VARCHAR(64)           DEFAULT NULL COMMENT '关联请求 ID',
    `message`       VARCHAR(512) NOT NULL COMMENT '告警摘要',
    `details_json`  TEXT                  DEFAULT NULL COMMENT '结构化扩展详情 JSON',
    `created_at`    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '告警发生时间',
    PRIMARY KEY (`id`),
    KEY `idx_alert_type_time` (`event_type`, `created_at`),
    KEY `idx_alert_provider_time` (`provider_code`, `created_at`),
    KEY `idx_alert_created_at` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='网关熔断与安全护栏告警事件表';

-- 3. 写入/更新阶段 2 演示数据
INSERT INTO `pg_tenant` (`id`, `tenant_code`, `tenant_name`, `api_key_hash`, `api_key_prefix`, `status`, `monthly_budget_usd`, `remark`)
VALUES
    (3, 'std-tenant', 'PrismGate 限流演示标准租户', 'ad66496b278b72f3094156b9f8d02d91607e82406247186a250eea138b9565cf', 'sk-prism-d...', 'ENABLED', 50.0000, '阶段 2 限流演示 Key: sk-prism-demo-std-002')
ON DUPLICATE KEY UPDATE `tenant_name` = VALUES(`tenant_name`);

UPDATE `pg_model_route` SET `cache_ttl_sec` = 60, `ttft_timeout_ms` = 2000, `fallback_channel_ids_json` = '[2]' WHERE `provider_id` = 1;
UPDATE `pg_model_route` SET `cache_ttl_sec` = 60, `ttft_timeout_ms` = 2000, `fallback_channel_ids_json` = NULL  WHERE `provider_id` = 2;

INSERT INTO `pg_rate_limit_policy` (`policy_name`, `tenant_id`, `logical_model`, `rpm_limit`, `tpm_limit`, `max_concurrent_streams`, `burst_capacity`, `status`)
VALUES
    ('std-tenant-default', 3, '*', 5, 5000, 5, 5, 'ENABLED')
ON DUPLICATE KEY UPDATE `rpm_limit` = VALUES(`rpm_limit`), `tpm_limit` = VALUES(`tpm_limit`);

UPDATE `pg_rate_limit_policy` SET `rpm_limit` = 120, `tpm_limit` = 200000 WHERE `tenant_id` = 1 AND `logical_model` = '*';
