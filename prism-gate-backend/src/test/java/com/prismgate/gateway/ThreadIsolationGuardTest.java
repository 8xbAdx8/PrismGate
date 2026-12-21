package com.prismgate.gateway;

import com.prismgate.gateway.config.SchedulerConfig;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

/**
 * 验证线程隔离铁律守卫：在非阻塞 Reactor 线程中误调 JDBC 必须被强制拦截，
 * 在 boundedElastic 线程中允许正常执行。
 */
class ThreadIsolationGuardTest {

    @Test
    void shouldRejectBlockingJdbcCallOnNonBlockingThread() {
        Mono<String> badCall = Mono.fromCallable(() -> {
            SchedulerConfig.assertOffNonBlockingThread("test.illegalJdbc");
            return "should-not-reach";
        }).subscribeOn(Schedulers.parallel());

        StepVerifier.create(badCall)
                .expectErrorMatches(ex -> ex instanceof IllegalStateException
                        && ex.getMessage().contains("线程隔离违规"))
                .verify();
    }

    @Test
    void shouldAllowBlockingJdbcCallOnBoundedElasticThread() {
        Mono<String> safeCall = Mono.fromCallable(() -> {
            SchedulerConfig.assertOffNonBlockingThread("test.safeJdbc");
            return "ok";
        }).subscribeOn(Schedulers.boundedElastic());

        StepVerifier.create(safeCall)
                .expectNext("ok")
                .verifyComplete();
    }
}
