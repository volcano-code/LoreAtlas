package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class AccountSecurity {
    static final String COOKIE_NAME = "loreatlas_session";
    private final AccountService accounts;
    private final Set<String> origins;

    public AccountSecurity(AccountService accounts, @Value("${account.allowed-origins}") String configuredOrigins) {
        this.accounts = accounts;
        origins = Arrays.stream(configuredOrigins.split(",", -1)).map(String::strip).collect(Collectors.toUnmodifiableSet());
        if (origins.isEmpty()) throw new IllegalArgumentException("Configure at least one account origin");
        for (String value : origins) {
            URI origin = URI.create(value);
            if (!("http".equals(origin.getScheme()) || "https".equals(origin.getScheme())) || origin.getHost() == null
                    || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null
                    || (origin.getRawPath() != null && !origin.getRawPath().isEmpty()))
                throw new IllegalArgumentException("Account origins must be exact HTTP(S) origins without a path");
        }
    }

    Authenticated session(HttpServletRequest request) { return accounts.resolve(token(request)); }

    Authenticated requireSession(HttpServletRequest request) {
        Authenticated session = session(request);
        if (session == null) throw new ApiException(401, "AUTH_REQUIRED", "Sign in to use this account feature");
        return session;
    }

    Authenticated mutation(HttpServletRequest request, boolean requireAuthentication) {
        var suppliedOrigins = Collections.list(request.getHeaders("Origin"));
        if (suppliedOrigins.size() != 1 || !origins.contains(suppliedOrigins.getFirst()))
            throw new ApiException(403, "ORIGIN_FORBIDDEN", "Request origin is not allowed");
        Authenticated session = requireAuthentication ? requireSession(request) : session(request);
        if (session != null) checkSessionToken(request, session);
        return session;
    }

    // Private read clients can bind their view to a particular session even
    // when a second tab silently replaces the browser's cookie.
    Authenticated documentRead(HttpServletRequest request, boolean required) {
        boolean pinned = request.getHeader("X-CSRF-Token") != null;
        Authenticated current = required || pinned ? requireSession(request) : session(request);
        if (pinned) checkSessionToken(request, current);
        return current;
    }

    private void checkSessionToken(HttpServletRequest request, Authenticated session) {
        var csrf = Collections.list(request.getHeaders("X-CSRF-Token"));
        if (csrf.size() != 1 || !AccountService.validToken(csrf.getFirst())
                || !MessageDigest.isEqual(session.csrfToken().getBytes(StandardCharsets.US_ASCII), csrf.getFirst().getBytes(StandardCharsets.US_ASCII)))
            throw new ApiException(403, "CSRF_INVALID", "Refresh your session and retry this action");
    }

    static String token(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        String token = null;
        int count = 0;
        for (Cookie cookie : cookies) if (COOKIE_NAME.equals(cookie.getName())) { count++; token = cookie.getValue(); }
        return count == 1 ? token : null;
    }
}
