package com.prismgate.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * PrismGate 轻量级 AI / LLM API 网关主入口。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class PrismGateApplication {

    public static void main(String[] args) {
        SpringApplication.run(PrismGateApplication.class, args);
    }
}
