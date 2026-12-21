package com.prismgate.gateway;

import com.prismgate.gateway.service.UsageLedger;
import com.prismgate.gateway.domain.dto.TokenUsage;
import com.prismgate.gateway.domain.entity.ModelRoute;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.FileSystemResource;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.scheduler.Schedulers;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UsageLedgerTest {
    @Test void enforcesConcurrentAndMonthlyHoldsAndSettlesExactlyOnce() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:ledger;MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new FileSystemResource("../deploy/mysql/usage_ledger.sql")).execute(ds);
        var db = new JdbcTemplate(ds);
        db.execute("CREATE TABLE pg_tenant(id BIGINT PRIMARY KEY, status VARCHAR(20), monthly_budget_usd DECIMAL(12,4), budget_reset_at TIMESTAMP)");
        db.update("INSERT INTO pg_tenant VALUES(1,'ENABLED',1,NULL)");
        var ledger = new UsageLedger(db, new TransactionTemplate(new DataSourceTransactionManager(ds)), Schedulers.boundedElastic());
        var a = ledger.reserve("a", 1L, true, 1, BigDecimal.ONE).block();
        assertThatThrownBy(() -> ledger.reserve("b",1L,true,1,BigDecimal.ZERO).block())
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("429");
        assertThatThrownBy(() -> ledger.reserve("c",1L,false,1,BigDecimal.ONE).block())
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("402");
        var route = mock(ModelRoute.class);
        when(route.inputPricePer1k()).thenReturn(BigDecimal.ONE);
        a.track(route, () -> new TokenUsage(100, 0, 100));
        ledger.settle(a).block();
        a.track(route, () -> TokenUsage.ZERO);
        ledger.settle(a).block();
        assertThat(db.queryForObject("SELECT amount_usd FROM pg_usage_ledger", BigDecimal.class)).isEqualByComparingTo("0.1");
        assertThat(ledger.reserve("d",1L,true,1,new BigDecimal("0.9")).block()).isNotNull();
    }
}
