package com.prismgate.gateway.dataplane;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@RestController
public class UsageController {
    private final Scheduler scheduler;
    private final JdbcTemplate jdbc;

    public UsageController(@Qualifier("jdbcScheduler") Scheduler scheduler, JdbcTemplate jdbc) {
        this.scheduler = scheduler;
        this.jdbc = jdbc;
    }

    public record Usage(String tenant, LocalDateTime since, BigDecimal budget, BigDecimal spent,
                        BigDecimal pending, BigDecimal remaining, long requests, long tokens) {}

    @GetMapping("/v1/usage")
    public Mono<Usage> usage(ServerWebExchange exchange) {
        var tenant = GatewayExchangeAttributes.getTenant(exchange);
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        var month = LocalDateTime.now().toLocalDate().withDayOfMonth(1).atStartOfDay();
        var since = tenant.budgetResetAt() != null && tenant.budgetResetAt().isAfter(month) ? tenant.budgetResetAt() : month;
        return Mono.fromCallable(() -> jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE WHEN state='SETTLED' THEN amount_usd ELSE 0 END),0),
                       COALESCE(SUM(CASE WHEN state='PENDING' THEN amount_usd ELSE 0 END),0),
                       COUNT(*),COALESCE(SUM(prompt_tokens+completion_tokens),0)
                FROM pg_usage_ledger WHERE tenant_id=? AND created_at>=?
                """, (rs, i) -> {
            var spent = rs.getBigDecimal(1);
            var pending = rs.getBigDecimal(2);
            var budget = tenant.monthlyBudgetUsd();
            return new Usage(tenant.tenantName(), since, budget, spent, pending,
                    budget.subtract(spent).subtract(pending).max(BigDecimal.ZERO), rs.getLong(3), rs.getLong(4));
        }, tenant.id(), since)).subscribeOn(scheduler);
    }
}
