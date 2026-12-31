# http-security

What every service's HTTP API shares about security: **who the caller is** (a signed token, verified) and **what it may
do** (scopes, with everything denied that nobody allowed). A service adds the dependency and lists the scopes its routes
need; Spring Boot auto-configuration does the wiring. The design and trade-offs are in
[ADR 0004](../../docs/adr/0004-http-authentication.md).

```xml
<dependency>
    <groupId>com.example</groupId>
    <artifactId>http-security</artifactId>
    <version>${project.version}</version>
</dependency>
```

## Allowing routes

```java
@Bean
AccessRules accessRules() {
    return new AccessRules()
            .allow(HttpMethod.POST, "/api/v1/orders", "orders:write")
            .allow(HttpMethod.GET, "/api/v1/orders/{id}", "orders:read", "orders:operate");   // either one
}
```

- **A route that is not listed is denied**, method by method: `401` without a token, `403` with one, whatever its
  scopes. So an unknown path, or a method a path does not have, answers `403` and not `404` or `405`.
- `AccessRules` cannot make a route public. Only `/actuator/health` and what is below it are, for `GET` and `HEAD`; any
  other method there is denied. `GET /actuator/prometheus` needs the scope `metrics:read`. These rules are in the library.
- There is no session, no cookie, no CSRF token and no login page.

## Response headers

Every response, refusals included, tells a browser that is made to open it to do nothing with it:

| Header | Value |
|--------|-------|
| `Content-Security-Policy` | `default-src 'none'; frame-ancestors 'none'` |
| `Referrer-Policy` | `no-referrer` |

Spring Security's own are kept: `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY` and a `Cache-Control` with
`no-store`.

## Knowing the caller

```java
@GetMapping("/{id}")
public OrderResponse get(Caller caller, @PathVariable UUID id) {
    return orders.get(caller, id);      // caller.subject(), caller.has("orders:operate")
}
```

`Caller` is filled from the verified token only, never from the request's parameters. A scope says what kind of thing a
caller may do; whether *this* order is its own is for the service to check.

## Configuration

A service that is missing one of these does not start.

| Property | Default | Meaning |
|----------|---------|---------|
| `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` | none | Where the identity provider publishes its keys. Set this one or the next, not both |
| `spring.security.oauth2.resourceserver.jwt.public-key-location` | none | A PEM file with the RSA public key, for example `file:/run/keys/public.pem` |
| `http-security.issuer` | none | The only `iss` accepted |
| `http-security.audience` | `payment-pipeline` | Must be among the token's `aud` |

As environment variables: `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_JWKSETURI`,
`SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_PUBLICKEYLOCATION`, `HTTPSECURITY_ISSUER`.

Do not set Spring's `issuer-uri` next to a public key: Spring Boot would ignore the key and look the issuer's keys up over
the network. The library refuses to start with that combination.

## What a token needs

Signed with RS256 by the configured key, `iss` and `aud` as above, an `exp` in the future (60 seconds of clock skew are
allowed), a `sub` of 1 to 255 characters, and the scopes in `scope` (a space-separated string) or `scp`.

The `sub` must not be blank or contain a control character, a line break (also Unicode's own, U+2028 and U+2029) or an invisible
character that changes the direction of text, such as U+202E: it is written to logs and histories, where it could pass for a line
of its own or for somebody else. Names in any script are fine. A token with such a `sub` is refused with `401`.

## Refusals

`401` and `403` go through the service's own error handling, so they look like its other errors. They never say why a
token was refused. `WWW-Authenticate` says only `Bearer`, `invalid_token` or `insufficient_scope`.

If the key set cannot be read, requests that need it answer `500`: the caller has done nothing wrong.

## Testing a service

Add the library's `test-jar` with scope `test`. Every application a test starts then trusts `TestTokens`, whose key pair
exists only in the memory of that JVM; the tokens go through the real verification.

```java
TestRestTemplate alice = TestTokens.as(http, "alice", "orders:write", "orders:read");
```

## Tests

| Suite | What it proves |
|-------|----------------|
| `HttpSecurityTest` | Over HTTP: every kind of token that must be refused, missing scopes, routes without a rule, health (`GET` and `HEAD` only) and metrics, no session, a caller that cannot name itself, the response headers, refusals that give nothing away |
| `HttpSecurityStartupTest` | No start without a key, an issuer or an audience, or with a key that would be ignored; a server error while the key set cannot be read |

```bash
./mvnw -pl libs/http-security test    # does not need Docker
```
