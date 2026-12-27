package com.example.httpsecurity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * What a token must say, besides being signed with the configured key.
 *
 * @param issuer   the only {@code iss} accepted; required. It is not Spring's own {@code issuer-uri}, because Spring
 *                 Boot uses that one to look keys up over the network, ignoring a configured public key, and does not
 *                 check the issuer at all when it verifies with a public key
 * @param audience must be among the token's {@code aud}
 */
@ConfigurationProperties(prefix = "http-security")
public record HttpSecurityProperties(String issuer, @DefaultValue("payment-pipeline") String audience) {
}
