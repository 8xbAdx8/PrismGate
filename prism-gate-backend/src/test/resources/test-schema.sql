CREATE TABLE IF NOT EXISTS pg_tenant (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    tenant_code VARCHAR(64) NOT NULL UNIQUE,
    tenant_name VARCHAR(128) NOT NULL,
    api_key_hash CHAR(64) NOT NULL UNIQUE,
    api_key_prefix VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'ENABLED',
    monthly_budget_usd DECIMAL(12, 4) NOT NULL DEFAULT 100.0000,
    budget_reset_at TIMESTAMP,
    remark VARCHAR(255),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS pg_upstream_provider (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    provider_code VARCHAR(64) NOT NULL UNIQUE,
    provider_name VARCHAR(128) NOT NULL,
    protocol VARCHAR(32) NOT NULL DEFAULT 'OPENAI_COMPATIBLE',
    base_url VARCHAR(255) NOT NULL,
    api_key VARCHAR(255) NOT NULL DEFAULT '',
    weight INT NOT NULL DEFAULT 100,
    priority INT NOT NULL DEFAULT 1,
    connect_timeout_ms INT NOT NULL DEFAULT 3000,
    read_timeout_ms INT NOT NULL DEFAULT 60000,
    max_connections INT NOT NULL DEFAULT 200,
    status VARCHAR(16) NOT NULL DEFAULT 'ENABLED',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS pg_model_route (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    logical_model VARCHAR(128) NOT NULL,
    provider_id BIGINT NOT NULL,
    upstream_model VARCHAR(128) NOT NULL,
    priority INT NOT NULL DEFAULT 1,
    weight INT NOT NULL DEFAULT 100,
    input_price_per_1k DECIMAL(10, 6) NOT NULL DEFAULT 0.000150,
    output_price_per_1k DECIMAL(10, 6) NOT NULL DEFAULT 0.000600,
    cache_ttl_sec INT NOT NULL DEFAULT 0,
    ttft_timeout_ms INT NOT NULL DEFAULT 3000,
    fallback_channel_ids_json VARCHAR(255),
    status VARCHAR(16) NOT NULL DEFAULT 'ENABLED',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS pg_rate_limit_policy (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    policy_name VARCHAR(128) NOT NULL UNIQUE,
    tenant_id BIGINT NOT NULL,
    logical_model VARCHAR(128) NOT NULL DEFAULT '*',
    rpm_limit INT NOT NULL DEFAULT 60,
    tpm_limit INT NOT NULL DEFAULT 100000,
    max_concurrent_streams INT NOT NULL DEFAULT 20,
    burst_capacity INT NOT NULL DEFAULT 20,
    status VARCHAR(16) NOT NULL DEFAULT 'ENABLED',
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS pg_request_audit_log (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    request_id VARCHAR(64) NOT NULL,
    trace_id VARCHAR(64),
    tenant_id BIGINT,
    tenant_code VARCHAR(64),
    api_key_prefix VARCHAR(32),
    requested_model VARCHAR(128),
    resolved_provider_code VARCHAR(64),
    upstream_model VARCHAR(128),
    is_stream TINYINT NOT NULL DEFAULT 0,
    is_fallback TINYINT NOT NULL DEFAULT 0,
    is_cache_hit TINYINT NOT NULL DEFAULT 0,
    http_status INT NOT NULL DEFAULT 200,
    finish_reason VARCHAR(32),
    ttft_ms BIGINT,
    total_latency_ms BIGINT NOT NULL DEFAULT 0,
    prompt_tokens INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    total_tokens INT NOT NULL DEFAULT 0,
    estimated_cost_usd DECIMAL(12, 6) NOT NULL DEFAULT 0.000000,
    error_code VARCHAR(64),
    error_message VARCHAR(512),
    client_ip VARCHAR(64),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS gateway_alert_event (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    event_type VARCHAR(64) NOT NULL,
    severity VARCHAR(16) NOT NULL DEFAULT 'WARN',
    provider_code VARCHAR(64),
    tenant_id BIGINT,
    request_id VARCHAR(64),
    message VARCHAR(512) NOT NULL,
    details_json TEXT,
    acknowledged TINYINT NOT NULL DEFAULT 0,
    acknowledged_at TIMESTAMP,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

DELETE FROM gateway_alert_event;
DELETE FROM pg_request_audit_log;
DELETE FROM pg_rate_limit_policy;
DELETE FROM pg_model_route;
DELETE FROM pg_upstream_provider;
DELETE FROM pg_tenant;

INSERT INTO pg_tenant (id, tenant_code, tenant_name, api_key_hash, api_key_prefix, status, monthly_budget_usd, remark)
VALUES
    (1, 'demo-tenant', 'PrismGate 默认演示租户', 'c9a7598ea2c79ad50969c6d5d38c424e6e3664e786390a0619bf306fc9190772', 'pg-sk-demo...', 'ENABLED', 100.0000, 'pg-sk-demo-0001'),
    (2, 'vip-tenant',  'PrismGate VIP 租户',    '80af80a520f01e710f47e87fcbc4ab45b0a261b7d3c2fe19efb46dab33ef442c', 'pg-sk-vip...',  'ENABLED', 2000.0000, 'pg-sk-vip-0002');

INSERT INTO pg_upstream_provider (id, provider_code, provider_name, protocol, base_url, api_key, weight, priority, connect_timeout_ms, read_timeout_ms, max_connections, status)
VALUES
    (1, 'mock-llm-primary', 'Mock LLM 主节点', 'OPENAI_COMPATIBLE', 'http://localhost:18081', 'mock-primary-secret', 100, 1, 3000, 15000, 200, 'ENABLED'),
    (2, 'mock-llm-backup',  'Mock LLM 备节点', 'OPENAI_COMPATIBLE', 'http://localhost:18082', 'mock-backup-secret',  100, 2, 3000, 15000, 200, 'ENABLED');

INSERT INTO pg_model_route (logical_model, provider_id, upstream_model, priority, weight, input_price_per_1k, output_price_per_1k, cache_ttl_sec, ttft_timeout_ms, fallback_channel_ids_json, status)
VALUES
    ('gpt-4o-mini', 1, 'mock-gpt-4o-mini-primary', 1, 100, 0.000150, 0.000600, 60, 2000, '[2]', 'ENABLED'),
    ('gpt-4o-mini', 2, 'mock-gpt-4o-mini-backup',  2, 100, 0.000150, 0.000600, 60, 2000, NULL,  'ENABLED'),
    ('gpt-4o',      1, 'mock-gpt-4o-primary',      1, 100, 0.002500, 0.010000,  0, 2500, NULL,  'ENABLED');

INSERT INTO pg_rate_limit_policy (policy_name, tenant_id, logical_model, rpm_limit, tpm_limit, max_concurrent_streams, burst_capacity, status)
VALUES
    ('global-default-policy', 0, '*', 120, 200000, 30, 30, 'ENABLED'),
    ('demo-tenant-default',   1, '*',  60, 100000, 15, 20, 'ENABLED');
