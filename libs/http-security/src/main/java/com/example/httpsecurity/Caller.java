package com.example.httpsecurity;

import java.util.Set;

/**
 * Who sent the request, from its verified token. A controller asks for it as a method parameter.
 *
 * @param subject the token's {@code sub}: never blank, at most {@value #MAX_SUBJECT_LENGTH} characters. What a
 *                caller creates belongs to it
 * @param scopes  what the token allows
 */
public record Caller(String subject, Set<String> scopes) {

    /** The longest subject accepted, which is also what OpenID Connect allows and the services' columns hold. */
    public static final int MAX_SUBJECT_LENGTH = 255;

    public Caller {
        scopes = Set.copyOf(scopes);
    }

    public boolean has(String scope) {
        return scopes.contains(scope);
    }
}
