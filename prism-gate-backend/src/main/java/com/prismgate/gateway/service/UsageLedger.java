package com.prismgate.gateway.service;

import com.prismgate.gateway.domain.dto.TokenUsage;
import com.prismgate.gateway.domain.entity.ModelRoute;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.util.retry.Retry;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.function.Supplier;

@Service
public class UsageLedger {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Scheduler scheduler;

    public UsageLedger(JdbcTemplate jdbc, TransactionTemplate tx, @Qualifier("jdbcScheduler") Scheduler scheduler) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.scheduler = scheduler;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    public record Attempt(String provider, String outcome, long elapsedMs) {}

    public static final class Charge {
        private final java.util.List<Attempt> attempts = new java.util.ArrayList<>();
        public synchronized void attempt(String provider, String outcome, long start) {
            attempts.add(new Attempt(provider, outcome, (System.nanoTime() - start) / 1_000_000));
        }
        synchronized String trace() {
            try { return JSON.writeValueAsString(attempts); }
            catch (com.fasterxml.jackson.core.JsonProcessingException e) { return "[]"; }
        }
        private final String id;
        private volatile Supplier<TokenUsage> usage = () -> TokenUsage.ZERO;
        private volatile ModelRoute route;
        Charge(String id) { this.id = id; }

        public void track(ModelRoute route, Supplier<TokenUsage> usage) {
            this.route = route;
            this.usage = usage;
        }
        public TokenUsage usage() { return usage.get(); }
    }

    // Serialize admission across nodes. Stale holds retain their cost for reconciliation.
    public Mono<Charge> reserve(String id, Long tenant, boolean stream, int limit, BigDecimal amount) {
        return Mono.fromCallable(() -> tx.execute(status -> {
            var account = jdbc.queryForMap("""
                    SELECT monthly_budget_usd, budget_reset_at FROM pg_tenant
                    WHERE id=? AND status='ENABLED' FOR UPDATE
                    """, tenant);
            var now = LocalDateTime.now();
            if (stream && jdbc.queryForObject("""
                    SELECT COUNT(*) FROM pg_usage_ledger WHERE tenant_id=? AND is_stream=1
                    AND state='PENDING' AND created_at>=?
                    """, Long.class, tenant, now.minusMinutes(11)) >= limit)
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "已达到并发流上限");
            var start = now.toLocalDate().withDayOfMonth(1).atStartOfDay();
            var used = jdbc.queryForObject("""
                    SELECT COALESCE(SUM(amount_usd),0) FROM pg_usage_ledger
                    WHERE tenant_id=? AND created_at>=? AND (? IS NULL OR created_at>=?)
                    """, BigDecimal.class, tenant, start, account.get("budget_reset_at"), account.get("budget_reset_at"));
            if (amount.signum() < 0 || used.add(amount).compareTo((BigDecimal) account.get("monthly_budget_usd")) > 0)
                throw new ResponseStatusException(HttpStatus.PAYMENT_REQUIRED, "本月剩余预算不足");
            jdbc.update("""
                    INSERT INTO pg_usage_ledger(request_id,tenant_id,is_stream,state,amount_usd,created_at)
                    VALUES(?,?,?,'PENDING',?,?)
                    """, id, tenant, stream ? 1 : 0, amount, now);
            return new Charge(id);
        })).subscribeOn(scheduler).doOnDiscard(Charge.class, c -> settle(c).subscribe());
    }

    public Mono<Void> settle(Charge charge) {
        var usage = charge.usage();
        var route = charge.route;
        var input = route == null ? BigDecimal.ZERO : route.inputPricePer1k();
        var output = route == null ? BigDecimal.ZERO : route.outputPricePer1k();
        return Mono.<Void>fromRunnable(() -> jdbc.update("""
                UPDATE pg_usage_ledger SET amount_usd=?,input_price=?,output_price=?,prompt_tokens=?,
                completion_tokens=?,attempts=?,state='SETTLED',settled_at=? WHERE request_id=? AND state='PENDING'
                """, usage.calculateCostUsd(input, output), input, output, usage.promptTokens(),
                usage.completionTokens(), charge.trace(), LocalDateTime.now(), charge.id))
                .subscribeOn(scheduler).retryWhen(Retry.backoff(3, Duration.ofMillis(100)))
                .doOnError(err -> org.slf4j.LoggerFactory.getLogger(UsageLedger.class)
                        .error("Pending charge requires reconciliation: {}", charge.id, err));
    }
}
