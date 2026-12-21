package com.prismgate.gateway.config;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.net.URI;
import java.util.*;

@Component
public class UpstreamSecrets {
    private final Environment env;
    private final boolean demo;
    private final Set<String> allowed;

    public UpstreamSecrets(Environment env) {
        this.env = env;
        demo = env.matchesProfiles("demo") && !env.matchesProfiles("prod");
        allowed = new HashSet<>(Arrays.asList(env.getProperty("PRISM_UPSTREAM_ORIGINS","").split(",")));
    }

    public String resolve(String url, String ref) {
        if (demo) return ref;
        URI uri;
        try { uri = URI.create(url); }
        catch (IllegalArgumentException e) { throw invalid(); }
        String origin = "https://" + uri.getRawAuthority();
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getQuery() != null || uri.getFragment() != null || !allowed.contains(origin)) throw invalid();
        if (ref == null || ref.isBlank()) return "";
        if (!ref.matches("env:PRISM_KEY_[A-Z0-9_]+")) throw invalid();
        String name = ref.substring(4);
        String secret = System.getenv(name);
        if (secret == null || secret.isBlank() || !origin.equals(System.getenv(name+"_ORIGIN"))) throw invalid();
        return secret;
    }

    private ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "请检查 HTTPS 上游白名单、密钥引用和绑定地址");
    }
}
