package com.example.orders.api;

import com.example.httpsecurity.AccessRules;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/** The scopes the API's routes need. A route that is not here is denied. Whose order it is, OrderService checks. */
@Configuration(proxyBeanMethods = false)
class AccessConfig {

    @Bean
    AccessRules accessRules() {
        return new AccessRules()
                // Not orders:operate: who can refund an order should not also be able to decide what it costs.
                .allow(HttpMethod.PUT, "/api/v1/prices/{sku}/{currency}", "prices:operate")
                .allow(HttpMethod.GET, "/api/v1/prices/{sku}", "orders:write", "orders:read", "prices:operate")
                .allow(HttpMethod.POST, "/api/v1/orders", "orders:write")
                .allow(HttpMethod.GET, "/api/v1/orders", "orders:operate")
                // The first rule that matches decides, and /{id} would match this one too.
                .allow(HttpMethod.GET, "/api/v1/orders/export", "orders:operate", "reconciliation:read")
                .allow(HttpMethod.GET, "/api/v1/orders/{id}", "orders:read", "orders:operate")
                .allow(HttpMethod.POST, "/api/v1/orders/{id}/retry", "orders:operate")
                .allow(HttpMethod.POST, "/api/v1/orders/{id}/resolve", "orders:operate")
                .allow(HttpMethod.POST, "/api/v1/orders/{id}/refund", "orders:operate")
                .allow(HttpMethod.GET, "/api/v1/orders/{id}/interventions", "orders:operate")
                .allow(HttpMethod.GET, "/api/v1/orders/{id}/history", "orders:operate");
    }
}
