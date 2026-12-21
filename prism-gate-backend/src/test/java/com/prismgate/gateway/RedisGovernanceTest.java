package com.prismgate.gateway;

import com.prismgate.gateway.config.GatewayProperties;
import com.prismgate.gateway.domain.entity.RateLimitPolicy;
import com.prismgate.gateway.domain.enums.EntityStatus;
import com.prismgate.gateway.service.RateLimitService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "PRISM_TEST_REDIS_PORT", matches = "[0-9]+")
class RedisGovernanceTest {
    @Test void limitsAndSettlesAgainstEphemeralRedis() {
        var connection = new LettuceConnectionFactory("127.0.0.1", Integer.parseInt(System.getenv("PRISM_TEST_REDIS_PORT")));
        connection.afterPropertiesSet();
        try {
            var config = new GatewayProperties(null, null, null,
                    new GatewayProperties.RateLimitProperties(true, false, 5000), null, null, null);
            var service = new RateLimitService(new ReactiveStringRedisTemplate(connection), config, new SimpleMeterRegistry());
            var policy = new RateLimitPolicy(1L, "test", 1L, UUID.randomUUID().toString(),
                    2, 100, 1, 1, EntityStatus.ENABLED, null, null);
            var first = service.tryReserve(1L, "first", policy, 99).block();
            assertThat(first.reserved()).isTrue();
            assertThat(service.tryReserve(1L, "second", policy, 100).block().reason()).isEqualTo("TPM_EXCEEDED");
            service.settleTpm(first, 0).block();
            assertThat(service.tryReserve(1L, "third", policy, 20).block().allowed()).isTrue();
            assertThat(service.tryReserve(1L, "fourth", policy, 1).block().reason()).isEqualTo("RPM_EXCEEDED");
        } finally {
            connection.destroy();
        }
    }
}
