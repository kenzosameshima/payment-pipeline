package com.example.payments.api;

import com.example.httpsecurity.AccessRules;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/** The scopes the API's routes need. A route that is not here is denied. Whose payment it is, PaymentService checks. */
@Configuration(proxyBeanMethods = false)
class AccessConfig {

    @Bean
    AccessRules accessRules() {
        return new AccessRules()
                .allow(HttpMethod.GET, "/api/v1/payments/export", "payments:operate", "reconciliation:read")
                .allow(HttpMethod.POST, "/api/v1/payments", "payments:write")
                .allow(HttpMethod.POST, "/api/v1/payments/{paymentId}/authorize", "payments:write", "payments:operate")
                .allow(HttpMethod.POST, "/api/v1/payments/{paymentId}/settle", "payments:operate")
                .allow(HttpMethod.POST, "/api/v1/payments/{paymentId}/refund", "payments:operate")
                .allow(HttpMethod.GET, "/api/v1/payments/{paymentId}/history", "payments:operate");
    }
}
