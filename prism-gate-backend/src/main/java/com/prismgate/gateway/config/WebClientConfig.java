package com.prismgate.gateway.config;

import io.netty.channel.ChannelOption;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;

/**
 * 面向大模型上游 SSE 流式透传的非阻塞 WebClient 配置。
 * 使用独立的 Reactor Netty 连接池，禁用自动缓冲与不必要的响应解压干扰，保障低 TTFT 与背压安全。
 */
@Configuration
public class WebClientConfig {

    @Bean
    public ConnectionProvider upstreamConnectionProvider(GatewayProperties properties) {
        GatewayProperties.UpstreamProperties up = properties.upstream();
        return ConnectionProvider.builder(up.poolName())
                .maxConnections(up.maxConnections())
                .pendingAcquireMaxCount(up.pendingAcquireMaxCount())
                .pendingAcquireTimeout(Duration.ofMillis(up.pendingAcquireTimeoutMs()))
                .maxIdleTime(Duration.ofSeconds(up.maxIdleTimeSeconds()))
                .maxLifeTime(Duration.ofSeconds(up.maxLifeTimeSeconds()))
                .evictInBackground(Duration.ofSeconds(30))
                .metrics(true)
                .build();
    }

    @Bean(name = "upstreamWebClient")
    public WebClient upstreamWebClient(
            ConnectionProvider upstreamConnectionProvider,
            GatewayProperties properties
    ) {
        GatewayProperties.UpstreamProperties up = properties.upstream();

        HttpClient httpClient = HttpClient.create(upstreamConnectionProvider)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, up.defaultConnectTimeoutMs())
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .responseTimeout(Duration.ofMillis(up.defaultResponseTimeoutMs()))
                .compress(false);

        ExchangeStrategies strategies = ExchangeStrategies.builder()
                .codecs(configurer -> configurer.defaultCodecs().maxInMemorySize(up.maxInMemorySizeBytes()))
                .build();

        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .exchangeStrategies(strategies)
                .build();
    }
}
