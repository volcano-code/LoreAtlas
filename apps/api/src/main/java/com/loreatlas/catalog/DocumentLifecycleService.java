package com.loreatlas.catalog;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation=Isolation.READ_COMMITTED)
public class DocumentLifecycleService {
    public record Receipt(String purgeId) {}
    private final JdbcTemplate db;

    public DocumentLifecycleService(JdbcTemplate db) { this.db = db; }

    public Receipt remove(String actor, String revision) {
        if (actor == null) throw unavailable();
        return queue(db,actor,revision);
    }

    static ApiException unavailable() {
        return new ApiException(404,"DOCUMENT_UNAVAILABLE","Document unavailable");
    }

    // The caller has already authenticated the owner or the publisher (null).
    static Receipt queue(JdbcTemplate db, String owner, String revision) {
        var locked = db.queryForList("""
                SELECT id FROM document_revisions
                WHERE id=? AND owner_account_id IS NOT DISTINCT FROM ? FOR UPDATE
                """,String.class,revision,owner);
        var existing = db.queryForList("""
                SELECT purge_id FROM document_purges
                WHERE revision_id=? AND owner_account_id IS NOT DISTINCT FROM ?
                """,String.class,revision,owner);
        if (!existing.isEmpty()) return new Receipt(existing.getFirst());
        if (locked.isEmpty()) throw unavailable();
        String purgeId = UUID.randomUUID().toString();
        db.update("UPDATE document_grants SET revoked_at=CURRENT_TIMESTAMP WHERE revision_id=? AND revoked_at IS NULL",revision);
        db.update("""
                INSERT INTO document_purges(purge_id,revision_id,owner_account_id,requested_at)
                VALUES(?,?,?,CURRENT_TIMESTAMP)
                """,purgeId,revision,owner);
        return new Receipt(purgeId);
    }

    // A new import/opt-in can arrive before the next cleanup tick. Only finish
    // the earlier request for this owner and digest, never another user's copy.
    static void finishPending(JdbcTemplate db, String owner, String digest) {
        var pending=db.queryForList("""
                SELECT p.purge_id FROM document_purges p JOIN document_revisions d ON p.revision_id=d.id
                WHERE p.owner_account_id=? AND d.owner_account_id=? AND d.content_sha256=?
                    AND p.completed_at IS NULL ORDER BY p.requested_at,p.purge_id
                """,String.class,owner,owner,digest);
        for (var id:pending) purge(db,id);
    }

    static void purge(JdbcTemplate db, String purgeId) {
        var ids = db.queryForList("""
                SELECT revision_id FROM document_purges WHERE purge_id=? AND completed_at IS NULL FOR UPDATE
                """,String.class,purgeId);
        if (ids.isEmpty()) return;
        // The upload, its parts, grants, reader state and mutation receipts cascade.
        db.update("DELETE FROM document_revisions WHERE id=?",ids.getFirst());
        db.update("UPDATE document_purges SET completed_at=CURRENT_TIMESTAMP WHERE purge_id=?",purgeId);
    }

    @Scheduled(initialDelayString="${loreatlas.purge.delay:5000}",fixedDelayString="${loreatlas.purge.delay:5000}")
    public void drain() {
        var pending = db.queryForList("""
                SELECT purge_id FROM document_purges WHERE completed_at IS NULL
                ORDER BY requested_at,purge_id LIMIT 20
                """,String.class);
        for (String id : pending) purge(db,id);
    }
}
