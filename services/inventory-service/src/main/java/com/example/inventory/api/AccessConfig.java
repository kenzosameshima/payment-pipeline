package com.example.inventory.api;

import com.example.httpsecurity.AccessRules;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/** The scopes the API's routes need. A route that is not here is denied. Whoever may set stock may also look at it. */
@Configuration(proxyBeanMethods = false)
class AccessConfig {

    @Bean
    AccessRules accessRules() {
        return new AccessRules()
                .allow(HttpMethod.GET, "/api/v1/stock", "stock:read", "stock:operate")
                .allow(HttpMethod.GET, "/api/v1/stock/{sku}", "stock:read", "stock:operate")
                .allow(HttpMethod.GET, "/api/v1/stock/{sku}/history", "stock:operate")
                .allow(HttpMethod.PUT, "/api/v1/stock/{sku}", "stock:operate");
    }
}
