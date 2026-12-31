package com.example.httpsecurity;

import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.security.oauth2.resource.OAuth2ResourceServerProperties;
import org.springframework.boot.autoconfigure.security.oauth2.resource.servlet.OAuth2ResourceServerAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.util.StringUtils;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Makes a service's HTTP API an OAuth2 resource server that denies whatever nobody allowed.
 *
 * The key comes from Spring Boot's own properties
 * ({@code spring.security.oauth2.resourceserver.jwt.jwk-set-uri} or {@code public-key-location}); the issuer and the
 * audience from {@link HttpSecurityProperties}; the scopes each route needs from the service's {@link AccessRules}.
 * A service that is missing any of the first three does not start. One that has no access rules starts, with every
 * route denied.
 */
@AutoConfiguration(before = {SecurityAutoConfiguration.class, OAuth2ResourceServerAutoConfiguration.class},
        // By name: the actuator is optional here. Its default rules must find that there is a filter chain already.
        beforeName = "org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties({HttpSecurityProperties.class, OAuth2ResourceServerProperties.class})
public class HttpSecurityAutoConfiguration {

    private static final String JWT = "spring.security.oauth2.resourceserver.jwt.";

    /** Control characters, Unicode's own line breaks, and the invisible characters that change the direction of text. */
    private static final Pattern MISLEADING =
            Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}\\u061C\\u200E\\u200F\\u202A-\\u202E\\u2066-\\u2069]");

    private final HttpSecurityProperties properties;

    HttpSecurityAutoConfiguration(HttpSecurityProperties properties, OAuth2ResourceServerProperties resourceServer) {
        requireVerification(properties, resourceServer.getJwt());
        this.properties = properties;
    }

    /** Checked before anything else is made, so the failure says what to set instead of which bean is missing. */
    private static void requireVerification(HttpSecurityProperties properties, OAuth2ResourceServerProperties.Jwt jwt) {
        boolean keySet = StringUtils.hasText(jwt.getJwkSetUri());
        boolean publicKey = jwt.getPublicKeyLocation() != null;
        if (!keySet && !publicKey) {
            throw new IllegalStateException("There is no key to verify tokens with: set " + JWT + "jwk-set-uri or "
                    + JWT + "public-key-location");
        }
        if (publicKey && (keySet || StringUtils.hasText(jwt.getIssuerUri()))) {
            throw new IllegalStateException(JWT + "public-key-location would be ignored, because jwk-set-uri or issuer-uri is set too: "
                    + "keep one. The issuer to accept is http-security.issuer");
        }
        if (!StringUtils.hasText(properties.issuer())) {
            throw new IllegalStateException("There is no issuer to accept tokens from: set http-security.issuer");
        }
        if (!StringUtils.hasText(properties.audience())) {
            throw new IllegalStateException("There is no audience to accept tokens for: http-security.audience is blank");
        }
    }

    /**
     * What is checked besides the signature and the validity period. Spring Boot adds this to the decoder it makes,
     * whichever key it was made with.
     */
    @Bean
    OAuth2TokenValidator<Jwt> requiredClaims() {
        return new DelegatingOAuth2TokenValidator<>(
                new JwtIssuerValidator(properties.issuer()),
                new JwtClaimValidator<List<String>>(JwtClaimNames.AUD, audience -> audience != null && audience.contains(properties.audience())),
                // Spring accepts a token that never expires; nobody could ever take such a token back.
                new JwtClaimValidator<Instant>(JwtClaimNames.EXP, expiry -> expiry != null),
                // Orders, payments and idempotency keys belong to the subject, so there has to be one that can be stored.
                // It is also written to logs and histories, where it must not look like something else.
                new JwtClaimValidator<String>(JwtClaimNames.SUB,
                        subject -> StringUtils.hasText(subject) && subject.length() <= Caller.MAX_SUBJECT_LENGTH
                                && !MISLEADING.matcher(subject).find()));
    }

    @Bean
    SecurityFilterChain httpApiSecurity(HttpSecurity http, ObjectProvider<AccessRules> accessRules,
                                        @Qualifier("handlerExceptionResolver") HandlerExceptionResolver errors) throws Exception {
        Refusals refusals = new Refusals(errors);
        http
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // Nothing here is authenticated by a cookie, so there is nothing for another site to ride on.
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                // Added to Spring Security's own: nosniff, no framing, no caching. These are answers to programs, so a browser
                // that is made to open one has nothing to load, run or tell another site.
                .headers(headers -> headers
                        .referrerPolicy(referrer -> referrer.policy(ReferrerPolicy.NO_REFERRER))
                        .contentSecurityPolicy(content -> content.policyDirectives("default-src 'none'; frame-ancestors 'none'")))
                .oauth2ResourceServer(server -> server
                        .jwt(Customizer.withDefaults())
                        .authenticationEntryPoint(refusals)
                        .accessDeniedHandler(refusals))
                .exceptionHandling(handling -> handling
                        .authenticationEntryPoint(refusals)
                        .accessDeniedHandler(refusals))
                .authorizeHttpRequests(requests -> {
                    // The container's own dispatch to the error page, after a request that was already let through or
                    // refused. A client cannot cause one directly: asking for /error is an ordinary request.
                    requests.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll();
                    // Load balancers and uptime checks may ask with HEAD, which a rule for GET does not cover.
                    requests.requestMatchers(HttpMethod.GET, "/actuator/health", "/actuator/health/**").permitAll();
                    requests.requestMatchers(HttpMethod.HEAD, "/actuator/health", "/actuator/health/**").permitAll();
                    requests.requestMatchers(HttpMethod.GET, "/actuator/prometheus").hasAuthority(TokenCaller.SCOPE + "metrics:read");
                    accessRules.stream().flatMap(rules -> rules.rules().stream()).forEach(rule ->
                            requests.requestMatchers(rule.method(), rule.path())
                                    .hasAnyAuthority(rule.scopes().stream().map(scope -> TokenCaller.SCOPE + scope).toArray(String[]::new)));
                    requests.anyRequest().denyAll();
                });
        return http.build();
    }

    @Bean
    WebMvcConfigurer callerArgument() {
        return new WebMvcConfigurer() {
            @Override
            public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
                resolvers.add(new TokenCaller());
            }
        };
    }
}
