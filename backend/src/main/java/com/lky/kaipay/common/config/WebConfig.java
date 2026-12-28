package com.lky.kaipay.common.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.config.annotation.ContentNegotiationConfigurer;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Value("${kaipay.security.allowed-origins:}")
    private String origins;

    /**
     * Every controller answers with JSON. A request that asks for another type would otherwise run first, and store a
     * payment, before its answer turns out to be impossible.
     */
    @Override
    public void configureContentNegotiation(ContentNegotiationConfigurer negotiation) {
        negotiation.ignoreAcceptHeader(true).defaultContentType(MediaType.APPLICATION_JSON);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/v1/**")
                .allowedOrigins(origins.isBlank() ? new String[0] : origins.split(","))
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("X-Merchant-Id", "Idempotency-Key", "Content-Type", "X-CSRF-TOKEN", "X-Correlation-Id")
                .exposedHeaders("X-Merchant-Id", "Idempotency-Key", "X-Correlation-Id")
                .allowCredentials(true)
                .maxAge(3600);
    }
}
