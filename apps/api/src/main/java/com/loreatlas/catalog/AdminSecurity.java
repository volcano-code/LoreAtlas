package com.loreatlas.catalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Header credentials are deliberately separate from reader account sessions. */
@Component
public class AdminSecurity {
    private final String expectedToken;
    public AdminSecurity(@Value("${catalogue.admin-token:}") String token) {
        expectedToken = token;
        if (!token.isEmpty() && token.length() < 32)
            throw new IllegalStateException("LOREATLAS_ADMIN_TOKEN must contain at least 32 characters");
    }
    void authorize(String token) {
        if (expectedToken.isEmpty()) throw new ApiException(503, "ADMIN_DISABLED", "Administration is disabled until a token is configured");
        if (token == null || token.length() > 512 || !MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), expectedToken.getBytes(StandardCharsets.UTF_8)))
            throw new ApiException(401, "UNAUTHORIZED", "Valid administrator credentials are required");
    }
}
