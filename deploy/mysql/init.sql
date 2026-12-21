-- ============================================================================
-- PrismGate (轻量级 AI / LLM API 网关与流量治理平台)
-- MySQL 8.4 核心 Schema 与初始化演示数据（含阶段 2 流量治理与告警扩展）
-- ============================================================================

SET NAMES utf8mb4;

CREATE DATABASE IF NOT EXISTS `prism_gate`
    DEFAULT CHARACTER SET utf8mb4
    DEFAULT COLLATE utf8mb4_unicode_ci;

USE `prism_gate`;

-- ----------------------------------------------------------------------------
-- 1. 租户与 API Key 表 (pg_tenant)
-- 演示 API Key（仅存 SHA-256 哈希，不存明文）：
--   demo-tenant => pg-sk-demo-0001
--   vip-tenant  => pg-sk-vip-0002
--   std-tenant  => sk-prism-demo-std-002 (小配额限流演示 Key)
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `pg_tenant` (
    `id`                 BIGINT         NOT NULL AUTO_INCREMENT COMMENT '主键 ID',
    `tenant_code`        VARCHAR(64)    NOT NULL COMMENT '租户唯一编码',
    `tenant_name`        VARCHAR(128)   NOT NULL COMMENT '租户展示名称',
    `api_key_hash`       CHAR(64)       NOT NULL COMMENT 'API Key 的 SHA-256 Hex 哈希值',
    `api_key_prefix`     VARCHAR(32)    NOT NULL COMMENT '脱敏展示前缀',
    `status`             VARCHAR(16)    NOT NULL DEFAULT 'ENABLED' COMMENT '状态: ENABLED / DISABLED',
    `monthly_budget_usd` DECIMAL(12, 4) NOT NULL DEFAULT 100.0000 COMMENT '月度预算上限 (USD)',
    `budget_reset_at`    DATETIME(3)             DEFAULT NULL COMMENT '预算已用统计重置起点时间',
    `remark`             VARCHAR(255)            DEFAULT NULL COMMENT '备注',
    `created_at`         DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`         DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_tenant_code` (`tenant_code`),
    UNIQUE KEY `uk_api_key_hash` (`api_key_hash`),
    KEY `idx_tenant_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户与 API Key 凭证表';

-- ----------------------------------------------------------------------------
-- 2. 上游大模型供应商节点表 (pg_upstream_provider)
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `pg_upstream_provider` (
    `id`                 BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键 ID',
    `provider_code`      VARCHAR(64)  NOT NULL COMMENT '上游节点唯一编码',
    `provider_name`      VARCHAR(128) NOT NULL COMMENT '上游展示名称',
    `protocol`           VARCHAR(32)  NOT NULL DEFAULT 'OPENAI_COMPATIBLE' COMMENT '协议类型',
    `base_url`           VARCHAR(255) NOT NULL COMMENT '上游服务基础 URL',
    `api_key`            VARCHAR(255) NOT NULL DEFAULT '' COMMENT '上游鉴权密钥',
    `weight`             INT          NOT NULL DEFAULT 100 COMMENT '负载均衡权重',
    `priority`           INT          NOT NULL DEFAULT 1 COMMENT '节点优先级（越小越优先，1=主节点，2=备节点）',
    `connect_timeout_ms` INT          NOT NULL DEFAULT 3000 COMMENT '连接超时(ms)',
    `read_timeout_ms`    INT          NOT NULL DEFAULT 60000 COMMENT '流式读超时(ms)',
    `max_connections`    INT          NOT NULL DEFAULT 200 COMMENT '建议最大并发连接数',
    `status`             VARCHAR(16)  NOT NULL DEFAULT 'ENABLED' COMMENT '状态: ENABLED / DISABLED',
    `created_at`         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`         DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_provider_code` (`provider_code`),
    KEY `idx_provider_status_priority` (`status`, `priority`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='上游大模型供应商节点表';

-- ----------------------------------------------------------------------------
-- 3. 模型路由映射表 (pg_model_route)
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `pg_model_route` (
    `id`                        BIGINT         NOT NULL AUTO_INCREMENT COMMENT '主键 ID',
    `logical_model`             VARCHAR(128)   NOT NULL COMMENT '网关对外暴露的逻辑模型名',
    `provider_id`               BIGINT         NOT NULL COMMENT '关联 pg_upstream_provider.id',
    `upstream_model`            VARCHAR(128)   NOT NULL COMMENT '实际转发给上游的模型名',
    `priority`                  INT            NOT NULL DEFAULT 1 COMMENT '路由优先级（越小越优先：1=主路由，2=备路由）',
    `weight`                    INT            NOT NULL DEFAULT 100 COMMENT '同优先级加权权重',
    `input_price_per_1k`        DECIMAL(10, 6) NOT NULL DEFAULT 0.000150 COMMENT '每千 Prompt Token 单价 (USD)',
    `output_price_per_1k`       DECIMAL(10, 6) NOT NULL DEFAULT 0.000600 COMMENT '每千 Completion Token 单价 (USD)',
    `cache_ttl_sec`             INT            NOT NULL DEFAULT 0 COMMENT '精确响应缓存 TTL (秒)，0 表示关闭',
    `ttft_timeout_ms`           INT            NOT NULL DEFAULT 3000 COMMENT 'Pre-TTFT 首字超时阈值 (ms)',
    `fallback_channel_ids_json` VARCHAR(255)            DEFAULT NULL COMMENT '降级备选渠道 ID 列表 JSON，如 [2]',
    `status`                    VARCHAR(16)    NOT NULL DEFAULT 'ENABLED' COMMENT '状态: ENABLED / DISABLED',
    `created_at`                DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`                DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_logical_provider` (`logical_model`, `provider_id`),
    KEY `idx_route_lookup` (`logical_model`, `status`, `priority`),
    CONSTRAINT `fk_route_provider` FOREIGN KEY (`provider_id`) REFERENCES `pg_upstream_provider` (`id`) ON DELETE RESTRICT
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='模型逻辑路由与计费映射表';

-- ----------------------------------------------------------------------------
-- 4. 限流与流量治理策略表 (pg_rate_limit_policy)
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `pg_rate_limit_policy` (
    `id`                     BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键 ID',
    `policy_name`            VARCHAR(128) NOT NULL COMMENT '策略名称',
    `tenant_id`              BIGINT       NOT NULL COMMENT '租户 ID（0 表示全局默认策略）',
    `logical_model`          VARCHAR(128) NOT NULL DEFAULT '*' COMMENT '逻辑模型名（* 表示匹配全部模型）',
    `rpm_limit`              INT          NOT NULL DEFAULT 60 COMMENT '每分钟请求数限制 (RPM)',
    `tpm_limit`              INT          NOT NULL DEFAULT 100000 COMMENT '每分钟 Token 数限制 (TPM)',
    `max_concurrent_streams` INT          NOT NULL DEFAULT 20 COMMENT '最大并发 SSE 流数',
    `burst_capacity`         INT          NOT NULL DEFAULT 20 COMMENT '令牌桶突发容量',
    `status`                 VARCHAR(16)  NOT NULL DEFAULT 'ENABLED' COMMENT '状态: ENABLED / DISABLED',
    `created_at`             DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    `updated_at`             DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_policy_name` (`policy_name`),
    UNIQUE KEY `uk_tenant_model_policy` (`tenant_id`, `logical_model`),
    KEY `idx_policy_status` (`status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='租户与模型维度限流治理策略表';

-- ----------------------------------------------------------------------------
-- 5. 请求审计与可观测日志表 (pg_request_audit_log)
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `pg_request_audit_log` (
    `id`                     BIGINT         NOT NULL AUTO_INCREMENT COMMENT '主键 ID',
    `request_id`             VARCHAR(64)    NOT NULL COMMENT '网关请求唯一 ID',
    `trace_id`               VARCHAR(64)             DEFAULT NULL COMMENT '链路追踪 ID',
    `tenant_id`              BIGINT                  DEFAULT NULL COMMENT '租户 ID',
    `tenant_code`            VARCHAR(64)             DEFAULT NULL COMMENT '租户编码',
    `api_key_prefix`         VARCHAR(32)             DEFAULT NULL COMMENT '脱敏 API Key 前缀',
    `requested_model`        VARCHAR(128)            DEFAULT NULL COMMENT '请求逻辑模型名',
    `resolved_provider_code` VARCHAR(64)             DEFAULT NULL COMMENT '命中上游节点编码',
    `upstream_model`         VARCHAR(128)            DEFAULT NULL COMMENT '实际转发上游模型名',
    `is_stream`              TINYINT(1)     NOT NULL DEFAULT 0 COMMENT '是否流式 SSE 请求',
    `is_fallback`            TINYINT(1)     NOT NULL DEFAULT 0 COMMENT '是否触发了 Pre-TTFT 降级回退',
    `is_cache_hit`           TINYINT(1)     NOT NULL DEFAULT 0 COMMENT '是否命中精确响应缓存',
    `http_status`            INT            NOT NULL DEFAULT 200 COMMENT 'HTTP 响应状态码',
    `finish_reason`          VARCHAR(32)             DEFAULT NULL COMMENT 'COMPLETE / CLIENT_CANCELLED / UPSTREAM_ERROR / GATEWAY_ERROR',
    `ttft_ms`                BIGINT                  DEFAULT NULL COMMENT '首字延迟 TTFT (ms)',
    `total_latency_ms`       BIGINT         NOT NULL DEFAULT 0 COMMENT '端到端总耗时 (ms)',
    `prompt_tokens`          INT            NOT NULL DEFAULT 0 COMMENT '输入 Token 数',
    `completion_tokens`      INT            NOT NULL DEFAULT 0 COMMENT '输出 Token 数',
    `total_tokens`           INT            NOT NULL DEFAULT 0 COMMENT '总 Token 数',
    `estimated_cost_usd`     DECIMAL(12, 6) NOT NULL DEFAULT 0.000000 COMMENT '估算费用 (USD)',
    `error_code`             VARCHAR(64)             DEFAULT NULL COMMENT '错误码',
    `error_message`          VARCHAR(512)            DEFAULT NULL COMMENT '错误详情',
    `client_ip`              VARCHAR(64)             DEFAULT NULL COMMENT '客户端 IP',
    `created_at`             DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '请求发生时间',
    PRIMARY KEY (`id`),
    KEY `idx_audit_request_id` (`request_id`),
    KEY `idx_audit_tenant_time` (`tenant_id`, `created_at`),
    KEY `idx_audit_model_time` (`requested_model`, `created_at`),
    KEY `idx_audit_created_at` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='请求审计与流式性能观测日志表';

-- ----------------------------------------------------------------------------
-- 6. 网关治理告警事件表 (gateway_alert_event)
-- 记录熔断状态流转（尤其是进入 OPEN）与安全护栏拦截 (GUARDRAIL_BLOCK)
-- ----------------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `gateway_alert_event` (
    `id`            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键 ID',
    `event_type`    VARCHAR(64)  NOT NULL COMMENT '事件类型: CIRCUIT_BREAKER_OPEN / CIRCUIT_BREAKER_HALF_OPEN / CIRCUIT_BREAKER_CLOSED / GUARDRAIL_BLOCK',
    `severity`      VARCHAR(16)  NOT NULL DEFAULT 'WARN' COMMENT '告警级别: INFO / WARN / CRITICAL',
    `provider_code` VARCHAR(64)           DEFAULT NULL COMMENT '关联上游渠道编码',
    `tenant_id`     BIGINT                DEFAULT NULL COMMENT '关联租户 ID',
    `request_id`    VARCHAR(64)           DEFAULT NULL COMMENT '关联请求 ID',
    `message`         VARCHAR(512) NOT NULL COMMENT '告警摘要',
    `details_json`    TEXT                  DEFAULT NULL COMMENT '结构化扩展详情 JSON',
    `acknowledged`    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否已确认(ACK)',
    `acknowledged_at` DATETIME(3)           DEFAULT NULL COMMENT '确认时间',
    `created_at`      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '告警发生时间',
    PRIMARY KEY (`id`),
    KEY `idx_alert_type_time` (`event_type`, `created_at`),
    KEY `idx_alert_provider_time` (`provider_code`, `created_at`),
    KEY `idx_alert_created_at` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='网关熔断与安全护栏告警事件表';

-- ============================================================================
-- 初始化演示数据（幂等写入）
-- ============================================================================

INSERT INTO `pg_tenant` (`id`, `tenant_code`, `tenant_name`, `api_key_hash`, `api_key_prefix`, `status`, `monthly_budget_usd`, `remark`)
VALUES
    (1, 'demo-tenant', 'PrismGate 默认演示租户', 'c9a7598ea2c79ad50969c6d5d38c424e6e3664e786390a0619bf306fc9190772', 'pg-sk-demo...', 'ENABLED', 100.0000, '演示 Key: pg-sk-demo-0001'),
    (2, 'vip-tenant',  'PrismGate VIP 高配额租户', '80af80a520f01e710f47e87fcbc4ab45b0a261b7d3c2fe19efb46dab33ef442c', 'pg-sk-vip...',  'ENABLED', 2000.0000, '演示 Key: pg-sk-vip-0002'),
    (3, 'std-tenant',  'PrismGate 限流演示标准租户', 'ad66496b278b72f3094156b9f8d02d91607e82406247186a250eea138b9565cf', 'sk-prism-d...', 'ENABLED', 50.0000,  '阶段 2 限流演示 Key: sk-prism-demo-std-002')
ON DUPLICATE KEY UPDATE `tenant_name` = VALUES(`tenant_name`);

INSERT INTO `pg_upstream_provider` (`id`, `provider_code`, `provider_name`, `protocol`, `base_url`, `api_key`, `weight`, `priority`, `connect_timeout_ms`, `read_timeout_ms`, `max_connections`, `status`)
VALUES
    (1, 'mock-llm-primary', 'Mock LLM 主节点', 'OPENAI_COMPATIBLE', 'http://mock-llm-primary:9001', 'mock-primary-key', 100, 1, 3000, 60000, 300, 'ENABLED'),
    (2, 'mock-llm-backup',  'Mock LLM 备节点', 'OPENAI_COMPATIBLE', 'http://mock-llm-backup:9002',  'mock-backup-key',  100, 2, 3000, 60000, 300, 'ENABLED')
ON DUPLICATE KEY UPDATE `base_url` = VALUES(`base_url`), `provider_name` = VALUES(`provider_name`);

INSERT INTO `pg_model_route` (`logical_model`, `provider_id`, `upstream_model`, `priority`, `weight`, `input_price_per_1k`, `output_price_per_1k`, `cache_ttl_sec`, `ttft_timeout_ms`, `fallback_channel_ids_json`, `status`)
VALUES
    ('gpt-4o-mini',   1, 'mock-gpt-4o-mini-primary', 1, 100, 0.000150, 0.000600, 60, 2000, '[2]', 'ENABLED'),
    ('gpt-4o-mini',   2, 'mock-gpt-4o-mini-backup',  2, 100, 0.000150, 0.000600, 60, 2000, NULL,  'ENABLED'),
    ('gpt-4o',        1, 'mock-gpt-4o-primary',      1, 100, 0.002500, 0.010000, 60, 2500, '[2]', 'ENABLED'),
    ('gpt-4o',        2, 'mock-gpt-4o-backup',       2, 100, 0.002500, 0.010000, 60, 2500, NULL,  'ENABLED'),
    ('deepseek-chat', 1, 'mock-deepseek-v3-primary', 1, 100, 0.000270, 0.001100, 60, 2500, '[2]', 'ENABLED'),
    ('deepseek-chat', 2, 'mock-deepseek-v3-backup',  2, 100, 0.000270, 0.001100, 60, 2500, NULL,  'ENABLED')
ON DUPLICATE KEY UPDATE
    `upstream_model` = VALUES(`upstream_model`),
    `cache_ttl_sec` = VALUES(`cache_ttl_sec`),
    `ttft_timeout_ms` = VALUES(`ttft_timeout_ms`),
    `fallback_channel_ids_json` = VALUES(`fallback_channel_ids_json`);

INSERT INTO `pg_rate_limit_policy` (`policy_name`, `tenant_id`, `logical_model`, `rpm_limit`, `tpm_limit`, `max_concurrent_streams`, `burst_capacity`, `status`)
VALUES
    ('global-default-policy', 0, '*',   120,   200000,  30,   30, 'ENABLED'),
    ('demo-tenant-default',   1, '*',   120,   200000,  20,   20, 'ENABLED'),
    ('vip-tenant-default',    2, '*', 60000, 50000000, 500, 5000, 'ENABLED'),
    ('std-tenant-default',    3, '*',     5,     5000,   5,    5, 'ENABLED')
ON DUPLICATE KEY UPDATE
    `rpm_limit` = VALUES(`rpm_limit`),
    `tpm_limit` = VALUES(`tpm_limit`),
    `max_concurrent_streams` = VALUES(`max_concurrent_streams`),
    `burst_capacity` = VALUES(`burst_capacity`);
