package com.example.httpsecurity;

import org.springframework.http.HttpMethod;

import java.util.ArrayList;
import java.util.List;

/**
 * Which scopes a service's routes need. A service declares one bean of this type; every route it does not list is
 * denied, so forgetting a rule closes a route instead of opening it. There is deliberately no way to make a route
 * public here.
 */
public final class AccessRules {

    record Rule(HttpMethod method, String path, List<String> scopes) {
    }

    private final List<Rule> rules = new ArrayList<>();

    /**
     * Lets a token through that has at least one of the scopes.
     *
     * @param path a Spring path pattern, for example {@code /api/v1/orders/{id}}
     */
    public AccessRules allow(HttpMethod method, String path, String scope, String... orScopes) {
        List<String> scopes = new ArrayList<>(List.of(scope));
        scopes.addAll(List.of(orScopes));
        rules.add(new Rule(method, path, List.copyOf(scopes)));
        return this;
    }

    List<Rule> rules() {
        return List.copyOf(rules);
    }
}
