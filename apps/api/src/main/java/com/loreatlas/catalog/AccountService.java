package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AccountService {
    private final JdbcTemplate jdbc;
    private final PasswordHasher passwords;
    private final SecureRandom random = new SecureRandom();
    public AccountService(JdbcTemplate jdbc, PasswordHasher passwords) { this.jdbc = jdbc; this.passwords = passwords; }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IssuedSession register(Registration input, String oldToken) {
        String username = username(input.username());
        password(input.password());
        String displayName = input.displayName() == null ? username : input.displayName().strip();
        if (displayName.isBlank() || displayName.codePointCount(0, displayName.length()) > 40 || displayName.chars().anyMatch(Character::isISOControl))
            throw ApiException.invalid("Display name must contain 1 to 40 visible characters");
        String hash = passwords.hash(input.password());
        User user = new User(UUID.randomUUID().toString(), username, displayName);
        try {
            jdbc.update("INSERT INTO accounts(id,username,display_name,password_hash,created_at) VALUES(?,?,?,?,?)",
                    user.id(), user.username(), user.displayName(), hash, OffsetDateTime.now());
        } catch (DuplicateKeyException e) {
            throw new ApiException(409, "USERNAME_TAKEN", "Username is already registered");
        }
        return issue(user, oldToken);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IssuedSession login(Login input, String oldToken) {
        String username = username(input.username());
        password(input.password());
        var rows = jdbc.query("SELECT id,username,display_name,password_hash FROM accounts WHERE username=?", (rs,n) ->
                new PasswordAccount(new User(rs.getString("id"), rs.getString("username"), rs.getString("display_name")), rs.getString("password_hash")), username);
        PasswordAccount account = rows.isEmpty() ? null : rows.getFirst();
        if (!passwords.matches(input.password(), account == null ? null : account.hash()))
            throw new ApiException(401, "INVALID_CREDENTIALS", "Username or password is incorrect");
        return issue(account.user(), oldToken);
    }

    @Transactional(readOnly = true)
    public Authenticated resolve(String token) {
        if (!validToken(token)) return null;
        var rows = jdbc.query("""
                SELECT a.id,a.username,a.display_name,s.token_hash,s.csrf_token,s.expires_at
                FROM account_sessions s JOIN accounts a ON a.id=s.account_id
                WHERE s.token_hash=? AND s.expires_at>?
                """, (rs,n) -> new Authenticated(new User(rs.getString("id"), rs.getString("username"), rs.getString("display_name")),
                rs.getString("token_hash"), rs.getString("csrf_token"), rs.getObject("expires_at", OffsetDateTime.class)), digest(token), OffsetDateTime.now());
        return rows.isEmpty() ? null : rows.getFirst();
    }

    @Transactional
    public void logout(Authenticated session) {
        if (session != null) jdbc.update("DELETE FROM account_sessions WHERE token_hash=?", session.tokenHash());
    }

    private IssuedSession issue(User user, String oldToken) {
        OffsetDateTime now = OffsetDateTime.now();
        jdbc.update("DELETE FROM account_sessions WHERE expires_at<=?", now);
        if (validToken(oldToken)) jdbc.update("DELETE FROM account_sessions WHERE token_hash=?", digest(oldToken));
        String token = randomToken();
        String csrf = randomToken();
        OffsetDateTime expiresAt = now.plusDays(7);
        jdbc.update("INSERT INTO account_sessions(token_hash,account_id,csrf_token,created_at,expires_at) VALUES(?,?,?,?,?)",
                digest(token), user.id(), csrf, now, expiresAt);
        return new IssuedSession(new Session(user, csrf, expiresAt), token);
    }

    static String username(String value) {
        if (value == null || value.length() > 128) throw ApiException.invalid("Username must contain 3 to 32 lowercase letters, digits or underscores");
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        if (!normalized.matches("[a-z0-9_]{3,32}")) throw ApiException.invalid("Username must contain 3 to 32 lowercase letters, digits or underscores");
        return normalized;
    }
    static void password(String password) {
        if (password == null) throw ApiException.invalid("Password must contain 12 to 128 characters");
        int count = password.codePointCount(0, password.length());
        if (count < 12 || count > 128) throw ApiException.invalid("Password must contain 12 to 128 characters");
    }
    static boolean validToken(String token) { return token != null && token.matches("[A-Za-z0-9_-]{43}"); }
    static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 unavailable", e); }
    }
    private String randomToken() {
        byte[] bytes = new byte[32]; random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    private record PasswordAccount(User user, String hash) {}
}
