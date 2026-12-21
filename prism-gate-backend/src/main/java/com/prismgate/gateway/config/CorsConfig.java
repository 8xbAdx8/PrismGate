package com.prismgate.gateway.config;

import com.prismgate.gateway.dataplane.GatewayExchangeAttributes;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;

import java.util.List;

/**
 * 控制面与数据面跨域配置，支持开发模式本地前端直连及自定义遥测响应头暴露。
 */
@Configuration
public class CorsConfig {

    @Bean
    public CorsWebFilter corsWebFilter() {
        CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOriginPatterns(List.of("*"));
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(List.of(
                GatewayExchangeAttributes.HEADER_REQUEST_ID,
                GatewayExchangeAttributes.HEADER_TRACE_ID,
                GatewayExchangeAttributes.HEADER_PROVIDER,
                GatewayExchangeAttributes.HEADER_UPSTREAM_MODEL,
                GatewayExchangeAttributes.HEADER_FALLBACK,
                GatewayExchangeAttributes.HEADER_CACHE,
                GatewayExchangeAttributes.HEADER_PII_REDACTED,
                GatewayExchangeAttributes.HEADER_RETRY_AFTER,
                GatewayExchangeAttributes.HEADER_REMAINING_RPM,
                GatewayExchangeAttributes.HEADER_REMAINING_TPM
        ));
        config.setAllowCredentials(false);
        config.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/v1/**", config);
        return new CorsWebFilter(source);
    }
}
