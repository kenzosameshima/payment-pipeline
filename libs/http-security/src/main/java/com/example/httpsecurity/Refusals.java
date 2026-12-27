package com.example.httpsecurity;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerExceptionResolver;

import java.io.IOException;

/**
 * Answers 401 and 403 the way the service answers its other errors: the refusal is handed to Spring MVC as if a
 * controller had thrown it, so the service's own exception handler, or Spring Boot's error page, writes the body.
 *
 * Why a token was refused stays out of the response. "Expired" or "wrong issuer" helps whoever is trying tokens out
 * more than a client, which can read its own token.
 */
class Refusals implements AuthenticationEntryPoint, AccessDeniedHandler {

    private final HandlerExceptionResolver errors;

    Refusals(HandlerExceptionResolver errors) {
        this.errors = errors;
    }

    @Override
    public void commence(HttpServletRequest request, HttpServletResponse response, AuthenticationException reason) throws IOException {
        boolean badToken = reason instanceof OAuth2AuthenticationException;
        refuse(request, response, HttpStatus.UNAUTHORIZED, badToken ? "Bearer error=\"invalid_token\"" : "Bearer");
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response, AccessDeniedException reason) throws IOException {
        refuse(request, response, HttpStatus.FORBIDDEN, "Bearer error=\"insufficient_scope\"");
    }

    private void refuse(HttpServletRequest request, HttpServletResponse response, HttpStatus status, String challenge) throws IOException {
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, challenge);
        if (errors.resolveException(request, response, null, new ResponseStatusException(status)) == null) {
            // The service's error body cannot be written in a form the client accepts. The status still can.
            response.sendError(status.value());
        }
    }
}
