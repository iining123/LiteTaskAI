package com.litetask.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * Spring Cloud Gateway bootstrap entry point for gateway-service. Acts as the API edge for all
 * microservices: JWT validation, CORS, rate limiting, trace-id propagation and access logging.
 */
@SpringBootApplication
public class GatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
