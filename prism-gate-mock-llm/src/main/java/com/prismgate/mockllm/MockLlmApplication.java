package com.prismgate.mockllm;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/**
 * PrismGate 独立 Mock LLM 上游服务入口。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
public class MockLlmApplication {

    public static void main(String[] args) {
        SpringApplication.run(MockLlmApplication.class, args);
    }
}
