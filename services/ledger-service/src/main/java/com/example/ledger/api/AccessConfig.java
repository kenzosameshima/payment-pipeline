package com.example.ledger.api;

import com.example.httpsecurity.AccessRules;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/** The scopes the API's routes need. A route that is not here is denied. */
@Configuration(proxyBeanMethods = false)
class AccessConfig {

    @Bean
    AccessRules accessRules() {
        return new AccessRules()
                .allow(HttpMethod.GET, "/api/v1/ledger/balances", "ledger:read")
                .allow(HttpMethod.GET, "/api/v1/ledger/balances/check", "ledger:read")
                .allow(HttpMethod.GET, "/api/v1/ledger/accounts", "ledger:read")
                .allow(HttpMethod.GET, "/api/v1/ledger/entries", "ledger:read");
    }
}
