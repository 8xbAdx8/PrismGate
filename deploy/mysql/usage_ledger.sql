CREATE TABLE IF NOT EXISTS pg_usage_ledger (
    request_id VARCHAR(64) PRIMARY KEY,
    tenant_id BIGINT NOT NULL,
    is_stream SMALLINT NOT NULL,
    state VARCHAR(16) NOT NULL,
    amount_usd DECIMAL(18,6) NOT NULL,
    input_price DECIMAL(14,6),
    output_price DECIMAL(14,6),
    prompt_tokens INT NOT NULL DEFAULT 0,
    completion_tokens INT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    settled_at DATETIME(3),
    attempts TEXT,
    INDEX idx_ledger_period(tenant_id, created_at),
    INDEX idx_ledger_state(tenant_id, state, created_at)
);
