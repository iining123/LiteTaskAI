package com.litetask.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/** Validate the billing route without requiring Nacos, Redis, Docker or a billing server. */
class GatewayBillingRouteTest {
    @Test
    void billingRouteRetainsTheFullPathAndProtectedGatewayFilters() throws IOException {
        var source = (EnumerablePropertySource<?>) new YamlPropertySourceLoader()
                .load("gateway", new ClassPathResource("application.yml")).getFirst();
        String idKey = Arrays.stream(source.getPropertyNames())
                .filter(key -> key.endsWith(".id") && "billing-service".equals(source.getProperty(key)))
                .findFirst().orElseThrow();
        String prefix = idKey.substring(0, idKey.length() - 3);
        assertThat(source.getProperty(prefix + ".uri"))
                .isEqualTo("${LITETASK_BILLING_URL:http://billing-service:8085}");
        assertThat(source.getProperty(prefix + ".predicates[0]"))
                .isEqualTo("Path=/api/v1/billing/**");
        assertThat(source.getProperty(prefix + ".filters[0]")).isNull();
        assertThat(Arrays.stream(source.getPropertyNames())
                .filter(key -> key.startsWith("litetask.security.whitelist"))
                .map(source::getProperty)).noneMatch(value -> String.valueOf(value).contains("billing"));
    }
}
