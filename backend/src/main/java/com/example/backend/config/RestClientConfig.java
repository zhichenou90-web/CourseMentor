package com.example.backend.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;

/**
 * Spring Boot 调用 FastAPI 内部接口的 HTTP 客户端配置。
 */
@Configuration
@EnableConfigurationProperties(AppProperties.class)
public class RestClientConfig {

    /** 创建用于访问 FastAPI 内部接口的默认客户端，并应用连接和读取超时。 */
    @Bean
    @Primary
    public RestClient aiServiceRestClient(AppProperties properties) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(properties.getAi().getConnectTimeoutMs()));
        factory.setReadTimeout(Duration.ofMillis(properties.getAi().getReadTimeoutMs()));
        return RestClient.builder()
                .baseUrl(properties.getAi().getBaseUrl())
                .requestFactory(factory)
                .build();
    }

    /** 创建用于在线 RAG 检索与 Agent 同步执行的客户端，预留更充裕的读取超时。 */
    @Bean("aiExecutionRestClient")
    public RestClient aiExecutionRestClient(AppProperties properties) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(properties.getAi().getConnectTimeoutMs()));
        factory.setReadTimeout(Duration.ofMillis(properties.getAi().getExecutionReadTimeoutMs()));
        return RestClient.builder()
                .baseUrl(properties.getAi().getBaseUrl())
                .requestFactory(factory)
                .build();
    }
}
