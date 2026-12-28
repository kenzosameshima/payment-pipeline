package com.example.httpsecurity.test;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * Configures every application started in a test to trust {@link TestTokens}, through the same properties a
 * deployment sets, so the tests go through the real token verification. It has the lowest precedence: a test that
 * is about the configuration sets its own values.
 */
class TestKeyEnvironment implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Base64.Encoder base64 = Base64.getEncoder();
        String key = base64.encodeToString(TestTokens.KEYS.getPublic().getEncoded());
        environment.getPropertySources().addLast(new MapPropertySource("test-token-key", Map.of(
                "spring.security.oauth2.resourceserver.jwt.public-key-location",
                "base64:" + base64.encodeToString(key.getBytes(StandardCharsets.UTF_8)),
                "http-security.issuer", TestTokens.ISSUER)));
    }
}
