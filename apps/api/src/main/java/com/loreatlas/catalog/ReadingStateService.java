package com.loreatlas.catalog;

import static com.loreatlas.catalog.DocumentGrantService.*;
import static com.loreatlas.catalog.DocumentGrantService.Use.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class ReadingStateService {
    public record OptIn(Boolean consent, String matchKey, String revisionId) {}
    public record Link(String revisionId) {}
    public record Anchor(Integer spineIndex, Integer blockId, Integer graphemeOffset) {}
    public record Change(String id, String kind, Anchor anchor, String text) {
        @Override public String toString() { return "Change[redacted]"; }
    }
    public record Mutation(Long expectedVersion, String mutationId, Anchor anchor, List<Change> changes) {}
    public record State(long version, Anchor anchor, List<Change> annotations, Set<String> deleted) {}
    public record Result(State state, boolean conflict) {}
    private record Entry(State state, boolean local) {}

    private final JdbcTemplate db;
    private final DocumentGrantService grants;
    private final DocumentImportService imports;
    private final DocumentCipher cipher;
    private final ObjectMapper mapper;

    public ReadingStateService(JdbcTemplate db, DocumentGrantService grants, DocumentImportService imports,
                               DocumentCipher cipher, ObjectMapper mapper) {
        this.db = db;
        this.grants = grants;
        this.imports = imports;
        this.cipher = cipher;
        this.mapper = mapper;
    }

    private static ApiException invalid() { return ApiException.invalid("Invalid reading-state request"); }
    private static ApiException missing() { return new ApiException(404, "STATE_UNAVAILABLE", "Reading state unavailable"); }
    private static ApiException limit() { return new ApiException(413, "STATE_LIMIT", "Reading-state capacity exceeded"); }
    private static boolean uuid(String id) {
        return id != null && id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    public Link link(String actor, OptIn input) {
        cipher.requireKey();
        if (input == null || !Boolean.TRUE.equals(input.consent) ||
                (input.matchKey == null) == (input.revisionId == null)) throw invalid();
        db.queryForObject("SELECT id FROM accounts WHERE id=? FOR UPDATE", String.class, actor);
        String id = input.revisionId;
        if (id == null) {
            if (!input.matchKey.matches("[a-f0-9]{64}")) throw invalid();
            DocumentLifecycleService.finishPending(db,actor,input.matchKey);
            var existing = db.queryForList("SELECT revision_id FROM reading_states WHERE account_id=? AND match_key=?",
                    String.class, actor, input.matchKey);
            if (!existing.isEmpty()) {
                get(actor,existing.getFirst());
                return new Link(existing.getFirst());
            }
            if (db.queryForObject("SELECT COUNT(*) FROM reading_states WHERE account_id=? AND match_key IS NOT NULL",
                    Integer.class,actor) >= 500) throw limit();
            var grant = new Grant(Scope.OWNER, null, Set.of(READ,SYNC),
                    "position-consent:" + UUID.randomUUID(), null, OffsetDateTime.now().plusYears(100));
            id = grants.register(null,null,actor,input.matchKey,List.of(grant)).revisionId();
        } else {
            if (!uuid(id)) throw invalid();
            var now = OffsetDateTime.now();
            if (grants.downloadable(actor,List.of(id),now).isEmpty()) throw missing();
            // Only the private uploader can extend their own live import consent.
            var own = db.queryForList("""
                    SELECT g.id FROM document_grants g JOIN document_revisions d ON g.revision_id=d.id
                    WHERE d.owner_account_id=? AND d.id=? AND g.scope='OWNER'
                    AND g.evidence_ref LIKE 'owner-consent:%' AND g.revoked_at IS NULL
                    AND g.granted_at<=? AND g.expires_at>?
                    """, String.class,actor,id,now,now);
            if (own.size()!=1) throw missing();
            if (grants.allow(actor,id,SYNC,now)!=Decision.ALLOW)
                db.update("INSERT INTO document_grant_uses(grant_id,use_name) VALUES(?,'sync')",own.getFirst());
            if (db.queryForObject("SELECT COUNT(*) FROM reading_states WHERE account_id=? AND revision_id=?",
                    Integer.class,actor,id)>0) {
                get(actor,id);
                return new Link(id);
            }
        }
        db.update("INSERT INTO reading_states(account_id,revision_id,match_key,version) VALUES(?,?,?,0)",
                actor,id,input.matchKey);
        return new Link(id);
    }

    private static String context(String actor, String id, long version) {
        return "reading-v1|" + actor + "|" + id + "|" + version;
    }

    private Entry load(String actor, String id, boolean lock) {
        cipher.requireKey();
        if (!uuid(id)) throw missing();
        var rows = db.query("SELECT version,encrypted_state,match_key FROM reading_states WHERE account_id=? AND revision_id=?"
                + (lock ? " FOR UPDATE" : ""), (rs,i) -> {
            long version = rs.getLong(1);
            State state;
            try {
                state = version == 0 ? new State(0,null,List.of(),Set.of())
                    : mapper.readValue(cipher.decrypt(rs.getBytes(2),context(actor,id,version)), State.class);
            } catch (IOException error) { throw DocumentCipher.unavailable(); }
            return new Entry(state,rs.getString(3)!=null);
        },actor,id);
        var now = OffsetDateTime.now();
        if (rows.isEmpty() || grants.allow(actor,id,READ,now)!=Decision.ALLOW ||
                grants.allow(actor,id,SYNC,now)!=Decision.ALLOW) throw missing();
        return rows.getFirst();
    }

    public State get(String actor, String id) {
        return load(actor,id,false).state;
    }

    private static void validate(Anchor a, JsonNode manifest) {
        if (a==null || a.spineIndex==null || a.blockId==null || a.graphemeOffset==null ||
            a.spineIndex<0 || a.spineIndex>=2000 || a.blockId<0 || a.blockId>=200000 ||
            a.graphemeOffset<0 || a.graphemeOffset>5242880) throw invalid();
        if (manifest==null) return; // Only the selecting device has the local document.
        if (manifest.has("pages")) {
            if (a.spineIndex>=manifest.path("pages").asInt() || a.blockId!=0 || a.graphemeOffset!=0) throw invalid();
        } else {
            var chapter = manifest.path("lengths").path(a.spineIndex);
            if (!chapter.isArray() || (chapter.isEmpty() ? a.blockId!=0 || a.graphemeOffset!=0
                    : a.graphemeOffset>=chapter.path(a.blockId).asInt())) throw invalid();
        }
    }

    public Result put(String actor, String id, Mutation mutation) {
        Entry entry = load(actor,id,true);
        State prior = entry.state;
        if (mutation==null || !uuid(mutation.mutationId) || mutation.expectedVersion==null ||
            mutation.expectedVersion<0 || mutation.changes==null || mutation.changes.size()>128 ||
            entry.local && !mutation.changes.isEmpty()) throw invalid();
        String hash;
        try { hash=AccountService.digest(mapper.writeValueAsString(mutation)); }
        catch (IOException error) { throw invalid(); }
        var seen = db.queryForList("""
                SELECT request_hash FROM reading_mutations WHERE account_id=? AND revision_id=? AND mutation_id=?
                """,String.class,actor,id,mutation.mutationId);
        if (!seen.isEmpty()) return new Result(prior,!seen.getFirst().equals(hash));
        if (mutation.expectedVersion!=prior.version) return new Result(prior,true);
        JsonNode manifest=null;
        if (!entry.local) {
            try { manifest = mapper.readTree(imports.readingManifest(actor,id)); }
            catch (IOException error) { throw DocumentCipher.unavailable(); }
        }
        validate(mutation.anchor,manifest);
        var live=new LinkedHashMap<String,Change>();
        for (var item : prior.annotations) live.put(item.id,item);
        var dead=new TreeSet<>(prior.deleted);
        var touched=new HashSet<String>();
        for (var c : mutation.changes) {
            if (c==null || !uuid(c.id) || !touched.add(c.id) || c.kind==null) throw invalid();
            if (c.kind.equals("delete")) {
                if (c.text!=null || c.anchor!=null) throw invalid();
                live.remove(c.id);
                dead.add(c.id);
            } else {
                if (dead.contains(c.id)) return new Result(prior,true);
                if (c.kind.equals("note")) {
                    if (c.text==null || c.text.isBlank() || c.text.length()>2000) throw invalid();
                } else if (!c.kind.equals("bookmark") || c.text!=null) throw invalid();
                validate(c.anchor,manifest);
                if (live.containsKey(c.id) && !live.get(c.id).kind.equals(c.kind)) throw invalid();
                live.put(c.id,c);
            }
        }
        if (dead.size()>4096 || live.size()>500) throw limit();
        State next=new State(prior.version+1,mutation.anchor,List.copyOf(live.values()),dead);
        try {
            byte[] bytes=mapper.writeValueAsBytes(next);
            if (bytes.length>524288) throw limit();
            db.update("UPDATE reading_states SET version=?,encrypted_state=? WHERE account_id=? AND revision_id=?",
                    next.version,cipher.encrypt(bytes,context(actor,id,next.version)),actor,id);
        } catch (IOException error) { throw invalid(); }
        db.update("INSERT INTO reading_mutations VALUES(?,?,?,?,?)",actor,id,mutation.mutationId,hash,next.version);
        // Older receipts can be dropped: the monotonic version still rejects stale writes.
        if (next.version>256) db.update("""
                DELETE FROM reading_mutations WHERE account_id=? AND revision_id=? AND applied_version<=?
                """,actor,id,next.version-256);
        return new Result(next,false);
    }
}
