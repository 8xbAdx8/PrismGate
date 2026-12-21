-- ============================================================================
-- PrismGate 阶段 2 -> 阶段 3 增量幂等迁移脚本（MySQL 8.4）
-- ============================================================================
USE `prism_gate`;

DROP PROCEDURE IF EXISTS `pg_migrate_stage3`;
DELIMITER //
CREATE PROCEDURE `pg_migrate_stage3`()
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'pg_tenant' AND COLUMN_NAME = 'budget_reset_at'
    ) THEN
        ALTER TABLE `pg_tenant` ADD COLUMN `budget_reset_at` DATETIME(3) DEFAULT NULL COMMENT '预算已用统计重置起点时间' AFTER `monthly_budget_usd`;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gateway_alert_event' AND COLUMN_NAME = 'acknowledged'
    ) THEN
        ALTER TABLE `gateway_alert_event` ADD COLUMN `acknowledged` TINYINT(1) NOT NULL DEFAULT 0 COMMENT '是否已确认(ACK)' AFTER `details_json`;
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.COLUMNS
        WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gateway_alert_event' AND COLUMN_NAME = 'acknowledged_at'
    ) THEN
        ALTER TABLE `gateway_alert_event` ADD COLUMN `acknowledged_at` DATETIME(3) DEFAULT NULL COMMENT '确认时间' AFTER `acknowledged`;
    END IF;
END //
DELIMITER ;

CALL `pg_migrate_stage3`();
DROP PROCEDURE IF EXISTS `pg_migrate_stage3`;
