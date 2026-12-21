package com.prismgate.gateway.service;

import com.prismgate.gateway.config.GatewayProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.ReactiveRedisMessageListenerContainer;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Caffeine + Redis Pub/Sub 配置零停机热更新服务。
 * 订阅通道 prism:config:reload，收到变更消息（CHANNEL / API_KEY / ROUTE / POLICY / ALL）后
 * 1 秒内异步从 MySQL 重载对应配置并原子更新本地 Caffeine 缓存。
 */
@Service
public class GatewayConfigCacheService {

    private static final Logger log = LoggerFactory.getLogger(GatewayConfigCacheService.class);

    private final ConfigCacheService configCacheService;
    private final ReactiveRedisConnectionFactory connectionFactory;
    private final ReactiveStringRedisTemplate redisTemplate;
    private final GatewayProperties.PubSubProperties pubSubProperties;
    private final Counter pubSubReloadCounter;

    private volatile ReactiveRedisMessageListenerContainer listenerContainer;
    private volatile Disposable subscription;

    public GatewayConfigCacheService(
            ConfigCacheService configCacheService,
            ReactiveRedisConnectionFactory connectionFactory,
            ReactiveStringRedisTemplate redisTemplate,
            GatewayProperties properties,
            MeterRegistry meterRegistry
    ) {
        this.configCacheService = configCacheService;
        this.connectionFactory = connectionFactory;
        this.redisTemplate = redisTemplate;
        this.pubSubProperties = properties.pubsub();
        this.pubSubReloadCounter = Counter.builder("prismgate.config.pubsub.reloads.total")
                .description("通过 Redis Pub/Sub 触发的本地配置热重载次数")
                .register(meterRegistry);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startPubSubListener() {
        if (!pubSubProperties.enabled()) {
            log.info("Redis Pub/Sub 配置热更新监听已关闭");
            return;
        }
        String channel = pubSubProperties.configReloadChannel();
        try {
            this.listenerContainer = new ReactiveRedisMessageListenerContainer(connectionFactory);
            this.subscription = listenerContainer.receive(ChannelTopic.of(channel))
                    .flatMap(message -> {
                        String payload = message.getMessage();
                        return handleReloadSignal(payload);
                    }, 1)
                    .doOnError(ex -> log.warn("Redis Pub/Sub 通道 [{}] 监听异常: {}", channel, ex.getMessage()))
                    .retryWhen(reactor.util.retry.Retry.fixedDelay(Long.MAX_VALUE, Duration.ofSeconds(3))
                            .doBeforeRetry(sig -> log.debug("尝试重连 Redis Pub/Sub 通道 [{}]", channel)))
                    .subscribe();
            log.info("PrismGate 配置热更新已订阅 Redis Pub/Sub 通道: {}", channel);
        } catch (Exception ex) {
            log.warn("启动 Redis Pub/Sub 配置热更新监听器失败（不影响本地缓存）: {}", ex.getMessage());
        }
    }

    public Mono<ConfigCacheService.CacheRefreshSnapshot> handleReloadSignal(String scopeMessage) {
        String scope = (scopeMessage == null || scopeMessage.isBlank()) ? "ALL" : scopeMessage.trim();
        return configCacheService.reloadScope(scope)
                .doOnSuccess(snapshot -> {
                    pubSubReloadCounter.increment();
                    log.info("[ConfigHotReload] 收到 Redis Pub/Sub 变更信号 scope={}，本地 Caffeine 缓存重载完成，耗时={}ms (tenants={}, providers={}, models={}, policies={})",
                            snapshot.scope(), snapshot.durationMs(), snapshot.tenantCount(),
                            snapshot.providerCount(), snapshot.logicalModelCount(), snapshot.policyCount());
                })
                .doOnError(err -> log.error("[ConfigHotReload] 重载配置失败 [scope={}]: {}", scope, err.getMessage()))
                .onErrorResume(err -> Mono.empty());
    }

    /**
     * 广播配置变更消息至全集群，并确保当前节点立即完成一次本地刷新。
     */
    public Mono<ConfigCacheService.CacheRefreshSnapshot> publishAndReload(String scope) {
        String effectiveScope = (scope == null || scope.isBlank()) ? "ALL" : scope.trim().toUpperCase();
        String channel = pubSubProperties.configReloadChannel();
        Mono<Long> publishMono = pubSubProperties.enabled()
                ? redisTemplate.convertAndSend(channel, effectiveScope)
                        .timeout(Duration.ofSeconds(2))
                        .onErrorResume(ex -> {
                            log.warn("向 Redis 通道 [{}] 发布变更广播失败，仅执行本地刷新: {}", channel, ex.getMessage());
                            return Mono.just(0L);
                        })
                : Mono.just(0L);

        return publishMono.then(configCacheService.reloadScope(effectiveScope));
    }

    @PreDestroy
    public void shutdown() {
        if (subscription != null && !subscription.isDisposed()) {
            subscription.dispose();
        }
        if (listenerContainer != null) {
            listenerContainer.destroyLater().subscribe();
        }
    }
}
