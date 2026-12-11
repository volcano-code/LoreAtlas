package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final AccountService accounts;
    private final AccountSecurity security;
    private final AuthRateLimiter limiter;
    private final boolean secureCookie;
    public AuthController(AccountService accounts, AccountSecurity security, AuthRateLimiter limiter,
                          @Value("${account.cookie-secure:false}") boolean secureCookie) {
        this.accounts = accounts; this.security = security; this.limiter = limiter; this.secureCookie = secureCookie;
    }

    @GetMapping("/session")
    public Session session(HttpServletRequest request) {
        Authenticated current = security.session(request);
        return current == null ? Session.anonymous() : current.view();
    }

    @PostMapping(value = "/register", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Session> register(@RequestBody Registration input, HttpServletRequest request) {
        security.mutation(request, false);
        String username = AccountService.username(input.username());
        AccountService.password(input.password());
        limiter.consume(username, request.getRemoteAddr());
        IssuedSession issued = accounts.register(input, AccountSecurity.token(request));
        return ResponseEntity.status(201).header(HttpHeaders.SET_COOKIE, cookie(issued.cookieToken(), Duration.ofDays(7))).body(issued.session());
    }

    @PostMapping(value = "/login", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Session> login(@RequestBody Login input, HttpServletRequest request) {
        security.mutation(request, false);
        String username = AccountService.username(input.username());
        AccountService.password(input.password());
        limiter.consume(username, request.getRemoteAddr());
        IssuedSession issued = accounts.login(input, AccountSecurity.token(request));
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie(issued.cookieToken(), Duration.ofDays(7))).body(issued.session());
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request) {
        accounts.logout(security.mutation(request, false));
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookie("", Duration.ZERO)).build();
    }

    private String cookie(String token, Duration maxAge) {
        return ResponseCookie.from(AccountSecurity.COOKIE_NAME, token).httpOnly(true).secure(secureCookie)
                .sameSite("Lax").path("/api/v1").maxAge(maxAge).build().toString();
    }
}
