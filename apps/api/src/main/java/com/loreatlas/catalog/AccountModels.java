package com.loreatlas.catalog;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

public final class AccountModels {
    private AccountModels() {}
    public record User(String id, String username, String displayName) {}
    public record Session(User user, String csrfToken, OffsetDateTime expiresAt) {
        public static Session anonymous() { return new Session(null, null, null); }
    }
    public record Registration(String username, String password, String displayName) {
        @Override public String toString() { return "Registration[redacted]"; }
    }
    public record Login(String username, String password) {
        @Override public String toString() { return "Login[redacted]"; }
    }
    public record ShelfChange(String status, Long expectedVersion) {}
    public record ImportItem(String workId, String status) {}
    public record ShelfImport(List<ImportItem> items) {}
    public record ShelfItem(Map<String,Object> work, String status, long version,
                            OffsetDateTime addedAt, OffsetDateTime updatedAt) {}
    public record ImportResult(int created, int preserved, int total) {}
    public record RecommendationRequest(String query, String category, String entityId, Boolean chineseOnly,
                                        Integer limit, List<String> excludeWorkIds, Boolean excludeRead, String strategy) {
        public RecommendationRequest(String query, String category, String entityId, Boolean chineseOnly,
                                     Integer limit, List<String> excludeWorkIds, Boolean excludeRead) {
            this(query, category, entityId, chineseOnly, limit, excludeWorkIds, excludeRead, null);
        }
    }

    /** Internal session evidence. Never serialize this record as an HTTP response. */
    record Authenticated(User user, String tokenHash, String csrfToken, OffsetDateTime expiresAt) {
        Session view() { return new Session(user, csrfToken, expiresAt); }
        @Override public String toString() { return "Authenticated[redacted]"; }
    }
    record IssuedSession(Session session, String cookieToken) {
        @Override public String toString() { return "IssuedSession[redacted]"; }
    }
}
