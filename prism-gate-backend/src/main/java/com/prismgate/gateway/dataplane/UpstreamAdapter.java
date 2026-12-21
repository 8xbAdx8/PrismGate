package com.prismgate.gateway.dataplane;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.benmanes.caffeine.cache.*;
import com.prismgate.gateway.domain.entity.*;
import com.prismgate.gateway.config.GatewayProperties;
import io.netty.channel.ChannelOption;
import jakarta.annotation.PreDestroy;
import org.springframework.core.env.Environment;
import org.springframework.http.*;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import java.time.Duration;
import java.util.List;

@Component
final class UpstreamAdapter {
    private static final MediaType TEXT_EVENT_STREAM_UTF8 = MediaType.TEXT_EVENT_STREAM;
    private final ObjectMapper objectMapper;
    private final boolean demo;
    private final GatewayProperties.UpstreamProperties defaults;
    private record PoolKey(long id, int max, int connect, int read) {}
    private record Client(ConnectionProvider pool, WebClient http) {}
    private final Cache<PoolKey, Client> clients = Caffeine.newBuilder()
            .maximumSize(500).expireAfterAccess(Duration.ofMinutes(20))
            .removalListener((PoolKey k, Client c, RemovalCause cause) -> {
                if (c != null) c.pool().dispose();
            }).build();

    UpstreamAdapter(ObjectMapper objectMapper, Environment env, GatewayProperties properties) {
        this.objectMapper = objectMapper;
        this.demo = env.matchesProfiles("demo") && !env.matchesProfiles("prod");
        this.defaults = properties.upstream();
    }

    @PreDestroy void close() {
        clients.asMap().values().forEach(c -> c.pool().dispose());
    }

    private WebClient client(UpstreamProvider provider) {
        var key = new PoolKey(provider.id(), Math.clamp(provider.maxConnections(), 1, defaults.maxConnections()),
                Math.max(1, provider.connectTimeoutMs()), Math.max(1000, provider.readTimeoutMs()));
        return clients.get(key, k -> {
            var pool = ConnectionProvider.builder("up-" + k.id()).maxConnections(k.max())
                    .pendingAcquireMaxCount(defaults.pendingAcquireMaxCount())
                    .pendingAcquireTimeout(Duration.ofMillis(defaults.pendingAcquireTimeoutMs()))
                    .maxIdleTime(Duration.ofSeconds(defaults.maxIdleTimeSeconds()))
                    .maxLifeTime(Duration.ofSeconds(defaults.maxLifeTimeSeconds()))
                    .metrics(true).build();
            var http = HttpClient.create(pool).option(ChannelOption.CONNECT_TIMEOUT_MILLIS, k.connect())
                    .responseTimeout(Duration.ofMillis(k.read()));
            return new Client(pool, WebClient.builder().clientConnector(new ReactorClientHttpConnector(http))
                    .codecs(c -> c.defaultCodecs().maxInMemorySize(defaults.maxInMemorySizeBytes())).build());
        }).http();
    }

    private static final List<String> FORWARDED_MOCK_HEADERS = List.of(
            "X-Mock-TTFT-Ms",
            "X-Mock-Chunk-Delay-Ms",
            "X-Mock-Error-Status",
            "X-Mock-Fail-After-Chunks",
            "X-Mock-Hang-Ms"
    );

    WebClient.RequestHeadersSpec<?> buildUpstreamRequest(
            ServerWebExchange exchange,
            UpstreamProvider provider,
            byte[] upstreamBodyBytes,
            boolean isStream
    ) {
        String targetUrl = provider.apiRoot() + "/chat/completions";
        HttpHeaders inboundHeaders = exchange.getRequest().getHeaders();

        return client(provider).post()
                .uri(targetUrl)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(isStream ? TEXT_EVENT_STREAM_UTF8 : MediaType.APPLICATION_JSON)
                .headers(headers -> {
                    if (provider.apiKey() != null && !provider.apiKey().isBlank()) {
                        headers.setBearerAuth(provider.apiKey());
                    }
                    headers.set(GatewayExchangeAttributes.HEADER_REQUEST_ID, GatewayExchangeAttributes.getRequestId(exchange));
                    String traceId = GatewayExchangeAttributes.getTraceId(exchange);
                    if (traceId != null) {
                        headers.set(GatewayExchangeAttributes.HEADER_TRACE_ID, traceId);
                    }
                    if (!demo) return;
                    for (String mockHeader : FORWARDED_MOCK_HEADERS) {
                        String val = inboundHeaders.getFirst(mockHeader);
                        if (val != null && !val.isBlank()) {
                            headers.set(mockHeader, val);
                        }
                    }
                })
                .bodyValue(upstreamBodyBytes);
    }

    byte[] buildUpstreamRequestBody(ObjectNode originalJson, ModelRoute route, boolean isStream) {
        ObjectNode upstreamJson = originalJson.deepCopy();
        upstreamJson.put("model", route.upstreamModel());
        if (isStream) {
            JsonNode streamOptions = upstreamJson.get("stream_options");
            if (streamOptions == null || !streamOptions.isObject()) {
                ObjectNode opts = objectMapper.createObjectNode();
                opts.put("include_usage", true);
                upstreamJson.set("stream_options", opts);
            } else if (!streamOptions.has("include_usage")) {
                ((ObjectNode) streamOptions).put("include_usage", true);
            }
        }
        try {
            return objectMapper.writeValueAsBytes(upstreamJson);
        } catch (Exception ex) {
            return null;
        }
    }

}
