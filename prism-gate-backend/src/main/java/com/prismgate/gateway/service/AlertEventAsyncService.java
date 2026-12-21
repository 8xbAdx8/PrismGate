package com.prismgate.gateway.service;

import com.prismgate.gateway.domain.entity.GatewayAlertEvent;
import com.prismgate.gateway.repository.GatewayAlertEventRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.LocalDateTime;

/**
 * 异步网关治理告警落库服务。
 * 严格在 jdbcScheduler (boundedElastic) 上异步写入 gateway_alert_event，绝不阻塞 Netty EventLoop。
 */
@Service
public class AlertEventAsyncService {

    private static final Logger log = LoggerFactory.getLogger(AlertEventAsyncService.class);

    private final GatewayAlertEventRepository repository;
    private final Scheduler jdbcScheduler;
    private final MeterRegistry meterRegistry;

    public AlertEventAsyncService(
            GatewayAlertEventRepository repository,
            @Qualifier("jdbcScheduler") Scheduler jdbcScheduler,
            MeterRegistry meterRegistry
    ) {
        this.repository = repository;
        this.jdbcScheduler = jdbcScheduler;
        this.meterRegistry = meterRegistry;
    }

    /**
     * 非阻塞投递一条治理告警事件（适用于熔断状态流转与安全护栏拦截）。
     */
    public void emitAsync(
            String eventType,
            String severity,
            String providerCode,
            Long tenantId,
            String requestId,
            String message,
            String detailsJson
    ) {
        GatewayAlertEvent event = new GatewayAlertEvent(
                null,
                eventType,
                severity != null ? severity : "WARN",
                providerCode,
                tenantId,
                requestId,
                message,
                detailsJson,
                false,
                null,
                LocalDateTime.now()
        );
        Counter.builder("prismgate.alert.events.total")
                .tag("type", eventType)
                .tag("severity", event.severity())
                .register(meterRegistry)
                .increment();

        Mono.fromCallable(() -> repository.insert(event))
                .subscribeOn(jdbcScheduler)
                .doOnError(ex -> log.error("异步写入 gateway_alert_event 失败 [type={}]: {}", eventType, ex.getMessage()))
                .onErrorComplete()
                .subscribe();
    }
}
