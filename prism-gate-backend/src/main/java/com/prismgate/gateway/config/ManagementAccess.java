package com.prismgate.gateway.config;

import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.server.*;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;

@Component
@Order(-100)
public class ManagementAccess implements WebFilter {
    private final Map<String,String> tokens = new LinkedHashMap<>();
    private final boolean demo;

    public ManagementAccess(Environment env) {
        demo = env.matchesProfiles("demo") && !env.matchesProfiles("prod");
        for (String role : List.of("ADMIN","OPS","FINANCE","VIEWER")) {
            String secret = env.getProperty("PRISM_" + role + "_TOKEN", "");
            if (secret.isBlank()) continue;
            if (tokens.containsValue(secret) || (!demo && secret.length() < 32)) {
                throw new IllegalStateException("Use distinct management tokens of at least 32 characters");
            }
            tokens.put(role, secret);
        }
        if (!tokens.containsKey("ADMIN")) throw new IllegalStateException("Set PRISM_ADMIN_TOKEN before starting");
    }

    private String role(String key) {
        if (key == null) return null;
        for (var entry : tokens.entrySet()) {
            if (MessageDigest.isEqual(entry.getValue().getBytes(StandardCharsets.UTF_8), key.getBytes(StandardCharsets.UTF_8)))
                return entry.getKey();
        }
        return null;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        var req = exchange.getRequest();
        String path = req.getPath().value();
        if (path.contains("%") || path.contains(";") || path.contains("//") || path.contains("/.")) {
            return reject(exchange, HttpStatus.BAD_REQUEST);
        }
        if (path.startsWith("/v1/") || path.equals("/actuator/health")) return chain.filter(exchange);
        if (!demo && path.startsWith("/api/admin/mock")) return reject(exchange, HttpStatus.NOT_FOUND);
        var headers = req.getHeaders();
        String key = headers.getFirst("X-Prism-Admin");
        String supplied = role(key);
        boolean read = req.getMethod() == HttpMethod.GET;
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        return exchange.getSession().flatMap(session -> {
            String current = key == null ? session.getAttribute("role") : supplied;
            if (current == null) return reject(exchange, HttpStatus.UNAUTHORIZED);
            if (!read && supplied == null && !"1".equals(headers.getFirst("X-Prism-UI")))
                return reject(exchange, HttpStatus.FORBIDDEN);
            if (path.equals("/api/session")) {
                if (req.getMethod() == HttpMethod.DELETE) return session.invalidate().then(Mono.defer(exchange.getResponse()::setComplete));
                if (!read) {
                    if (supplied == null) return reject(exchange, HttpStatus.UNAUTHORIZED);
                    session.setMaxIdleTime(Duration.ofMinutes(30));
                    session.getAttributes().put("role", current);
                }
                exchange.getResponse().getHeaders().set("X-Prism-Role", current);
                exchange.getResponse().getHeaders().set("X-Prism-Demo", Boolean.toString(demo));
                return (read ? Mono.<Void>empty() : session.changeSessionId()).then(Mono.defer(exchange.getResponse()::setComplete));
            }
            boolean ops = path.startsWith("/api/admin/channels/") && (path.endsWith("/probe") || path.endsWith("/circuit/reset"))
                    || path.startsWith("/api/admin/alerts/");
            boolean finance = path.matches("/api/admin/api-keys/[0-9]+/reset-(budget|usage)");
            if (!read && !("ADMIN".equals(current) || "OPS".equals(current) && ops || "FINANCE".equals(current) && finance))
                return reject(exchange, HttpStatus.FORBIDDEN);
            if (!read) LoggerFactory.getLogger(getClass()).info("admin role={} method={} path={}", current, req.getMethod(), path);
            return chain.filter(exchange);
        });
    }

    private Mono<Void> reject(ServerWebExchange exchange, HttpStatus status) {
        exchange.getResponse().setStatusCode(status);
        return exchange.getResponse().setComplete();
    }
}
