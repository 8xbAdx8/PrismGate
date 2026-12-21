-- Optional one-time backfill before first upgraded startup. No audit rows are changed.
INSERT INTO pg_usage_ledger(request_id,tenant_id,is_stream,state,amount_usd,prompt_tokens,completion_tokens,created_at,settled_at)
SELECT CONCAT('legacy-', l.id), l.tenant_id, l.is_stream, 'SETTLED', l.estimated_cost_usd,
       l.prompt_tokens, l.completion_tokens, l.created_at, l.created_at
FROM pg_request_audit_log l
WHERE l.tenant_id IS NOT NULL AND l.is_cache_hit=0 AND l.estimated_cost_usd>0
AND NOT EXISTS (SELECT 1 FROM pg_usage_ledger g WHERE g.request_id=l.request_id OR g.request_id=CONCAT('legacy-',l.id));
