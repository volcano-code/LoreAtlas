package com.loreatlas.catalog;

import java.time.OffsetDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Committed independently: a later authentication failure must not roll its counter back. */
@Service
public class AuthRateLimiter {
    private final JdbcTemplate jdbc;
    public AuthRateLimiter(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void consume(String username, String remoteAddress) {
        jdbc.queryForObject("SELECT id FROM auth_rate_lock WHERE id=1 FOR UPDATE", Integer.class);
        OffsetDateTime now = OffsetDateTime.now();
        jdbc.update("DELETE FROM auth_rate_buckets WHERE expires_at<=?", now);
        // IP is taken from the actual trusted transport, never from browser-supplied forwarded headers.
        String userKey = "user:" + AccountService.digest(username);
        String ipKey = "ip:" + AccountService.digest(remoteAddress);
        check(userKey, 10);
        check(ipKey, 60);
        increment(userKey, now.plusMinutes(15));
        increment(ipKey, now.plusMinutes(1));
    }

    private void check(String key, int limit) {
        var counts = jdbc.queryForList("SELECT attempts FROM auth_rate_buckets WHERE bucket_key=?", Integer.class, key);
        if (!counts.isEmpty() && counts.getFirst() >= limit)
            throw new ApiException(429, "AUTH_RATE_LIMITED", "Too many authentication attempts; try again later");
    }
    private void increment(String key, OffsetDateTime expiresAt) {
        if (jdbc.update("UPDATE auth_rate_buckets SET attempts=attempts+1 WHERE bucket_key=?", key) == 0)
            jdbc.update("INSERT INTO auth_rate_buckets(bucket_key,attempts,expires_at) VALUES(?,1,?)", key, expiresAt);
    }
}
