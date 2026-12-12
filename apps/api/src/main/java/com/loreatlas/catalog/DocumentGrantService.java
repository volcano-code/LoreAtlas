package com.loreatlas.catalog;

import com.fasterxml.jackson.annotation.JsonValue;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Rights belong to a file revision. Catalogue permissions never grant a document use. */
@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class DocumentGrantService {
    public enum Scope { OWNER, ACCOUNT, PUBLIC }
    public enum Decision { ALLOW, DENY }
    public enum Use {
        READ("read"), HOST("host"), SYNC("sync"), OCR("ocr"), TRANSLATE("translate"),
        SEND_EXTERNAL("sendExternal"), EMBED("embed"), CONTEXT("context"), EXPORT("export");

        @JsonValue public final String value;
        Use(String value) { this.value = value; }
        static Use parse(String value) {
            for (Use use : values()) if (use.value.equals(value)) return use;
            throw new IllegalStateException("Unsupported document use");
        }
    }

    public record Access(String workId, String editionId, String revisionId, List<Use> uses) {}
    record Grant(Scope scope, String accountId, Set<Use> uses, String evidenceRef,
                 String destination, OffsetDateTime expiresAt) {}
    record Registration(String revisionId, List<String> grantIds) {}

    private static final int MAX_VISIBLE = 100;
    // A revision owned by an account stays private, even if a bad import were
    // to attach a broader grant. Null actors can match only PUBLIC.
    private static final String EFFECTIVE = """
            FROM document_revisions d
            LEFT JOIN editions e ON e.id=d.edition_id AND e.work_id=d.work_id
                AND e.language=d.edition_language AND e.isbn IS NOT DISTINCT FROM d.edition_isbn
                AND e.title=d.edition_title
                AND e.publisher IS NOT DISTINCT FROM d.edition_publisher
                AND e.translator IS NOT DISTINCT FROM d.edition_translator
            JOIN document_grants g ON g.revision_id=d.id
            JOIN document_grant_uses u ON u.grant_id=g.id
            WHERE g.granted_at<=:now AND g.expires_at>:now AND g.revoked_at IS NULL
                AND (e.id IS NOT NULL OR (d.work_id IS NULL AND d.owner_account_id IS NOT NULL))
                AND REGEXP_LIKE(g.evidence_ref, '^[A-Za-z0-9]')
                AND NOT REGEXP_LIKE(g.evidence_ref, '[^A-Za-z0-9._:-]')
                AND (u.use_name<>'sendExternal' OR CHAR_LENGTH(TRIM(g.destination))>0)
                AND ((d.owner_account_id=:actor AND g.scope='OWNER')
                    OR (d.owner_account_id IS NULL AND
                        (g.scope='PUBLIC' OR (g.scope='ACCOUNT' AND g.account_id=:actor))))
            """;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    public DocumentGrantService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    /** A summary is never an authorization token. Recheck each operation at use time. */
    public List<Access> access(String actor, String workId, OffsetDateTime now) {
        if (!slug(workId)) throw ApiException.invalid("Invalid work ID");
        if (jdbc.queryForList("SELECT id FROM works WHERE id=?", String.class, workId).isEmpty())
            throw new ApiException(404, "WORK_NOT_FOUND", "Work not found");

        // Only readable revisions consume the bound. DISTINCT caps each at the
        // number of uses even with overlapping account and public grants.
        String sql = """
                SELECT DISTINCT revision_id, edition_id, use_name FROM (
                    SELECT d.id AS revision_id, d.edition_id, u.use_name,
                        MAX(CASE WHEN u.use_name='read' THEN 1 ELSE 0 END) OVER (PARTITION BY d.id) AS readable
                """ + EFFECTIVE + """
                    AND d.work_id=:workId
                ) visible WHERE readable=1 ORDER BY revision_id LIMIT :bound
                """;
        var params = parameters(actor, now).addValue("workId", workId)
                .addValue("bound", MAX_VISIBLE * Use.values().length + 1);
        var editions = new LinkedHashMap<String,String>();
        var uses = new HashMap<String,EnumSet<Use>>();
        named.query(sql, params, (RowCallbackHandler) row -> {
            String revision = row.getString("revision_id");
            editions.put(revision, row.getString("edition_id"));
            if (editions.size() > MAX_VISIBLE)
                throw new ApiException(413, "ACCESS_CAPACITY_EXCEEDED", "Too many readable document revisions");
            uses.computeIfAbsent(revision, key -> EnumSet.noneOf(Use.class)).add(Use.parse(row.getString("use_name")));
        });
        return editions.entrySet().stream().map(entry -> new Access(workId, entry.getValue(), entry.getKey(),
                List.copyOf(uses.get(entry.getKey())))).toList();
    }

    /** Original bytes require all three rights. Public files are always evaluated
     * anonymously, even if an authenticated account has additional personal grants. */
    Set<String> downloadable(String actor, List<String> revisions, OffsetDateTime now) {
        if (revisions.isEmpty()) return Set.of();
        String sql = "SELECT d.id " + EFFECTIVE + """
                AND d.id IN (:revisions) AND u.use_name IN ('host','read','export')
                AND EXISTS (SELECT 1 FROM document_uploads a WHERE a.revision_id=d.id
                    AND a.owner_account_id IS NOT DISTINCT FROM d.owner_account_id
                    AND a.work_id IS NOT DISTINCT FROM d.work_id AND a.edition_id IS NOT DISTINCT FROM d.edition_id
                    AND a.content_sha256=d.content_sha256)
                GROUP BY d.id HAVING COUNT(DISTINCT u.use_name)=3
                """;
        return Set.copyOf(named.queryForList(sql, parameters(actor, now).addValue("revisions", revisions), String.class));
    }

    // Chapter delivery requires hosting and reading, independent of permission to export the source.
    DocumentContentService.Permit hostedUntil(String actor,String id,OffsetDateTime now) {
        String sql = """
                SELECT u.use_name,d.owner_account_id,
                  LEAST(MAX(g.expires_at),(SELECT a.grant_expires_at FROM document_uploads a WHERE a.revision_id=d.id)) AS until_time
                """ + EFFECTIVE + """
                AND d.id=:id AND u.use_name IN ('host','read')
                AND EXISTS (SELECT 1 FROM document_uploads a WHERE a.revision_id=d.id
                    AND a.owner_account_id IS NOT DISTINCT FROM d.owner_account_id
                    AND a.work_id IS NOT DISTINCT FROM d.work_id AND a.edition_id IS NOT DISTINCT FROM d.edition_id
                    AND a.content_sha256=d.content_sha256 AND a.grant_expires_at>:now)
                GROUP BY u.use_name,d.id,d.owner_account_id
                """;
        var limits=named.query(sql,parameters(actor,now).addValue("id",id),
                (rs,n)->new DocumentContentService.Permit(rs.getObject("until_time",OffsetDateTime.class),
                        rs.getString("owner_account_id")!=null));
        return limits.size()==2 ? Collections.min(limits,Comparator.comparing(DocumentContentService.Permit::expiresAt)) : null;
    }

    public Decision allow(String actor, String revisionId, Use use, OffsetDateTime now) {
        return allow(actor, revisionId, use, null, now);
    }

    /** An external transfer always needs the exact approved destination ID. */
    public Decision allow(String actor, String revisionId, Use use, String destination, OffsetDateTime now) {
        if (revisionId == null || use == null || now == null ||
                (use == Use.SEND_EXTERNAL ? !slug(destination) : destination != null)) return Decision.DENY;
        String sql = "SELECT 1 " + EFFECTIVE + " AND d.id=:revision AND u.use_name=:use"
                + (use == Use.SEND_EXTERNAL ? " AND g.destination=:destination" : "") + " LIMIT 1";
        var params = parameters(actor, now).addValue("revision", revisionId).addValue("use", use.value)
                .addValue("destination", destination);
        return named.queryForList(sql, params, Integer.class).isEmpty() ? Decision.DENY : Decision.ALLOW;
    }

    private static MapSqlParameterSource parameters(String actor, OffsetDateTime now) {
        return new MapSqlParameterSource().addValue("actor", actor, java.sql.Types.VARCHAR).addValue("now", now);
    }

    /** Trusted importer only. Evidence is an opaque reference to a separately
     * reviewed permission record. No path, content or credential is accepted. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Registration register(String workId, String editionId, String ownerId, String sha256, List<Grant> grants) {
        boolean unbound = ownerId != null && workId == null && editionId == null;
        if ((!unbound && (!slug(workId) || !slug(editionId))) || sha256 == null || !sha256.matches("[a-f0-9]{64}")
                || grants == null || grants.isEmpty() || grants.size() > 100)
            throw ApiException.invalid("Invalid document revision");
        if (!unbound) jdbc.queryForObject("SELECT id FROM catalogue_lock WHERE id=1 FOR UPDATE", Integer.class);
        if (ownerId != null) requireAccount(ownerId);
        String revision = UUID.randomUUID().toString();
        var now = OffsetDateTime.now();
        int inserted = unbound ? jdbc.update("""
                INSERT INTO document_revisions(id, owner_account_id, content_sha256, created_at) VALUES(?,?,?,?)
                """, revision, ownerId, sha256, now) : jdbc.update("""
                INSERT INTO document_revisions(id, work_id, edition_id, edition_language, edition_isbn,
                    edition_title, edition_publisher, edition_translator, owner_account_id, content_sha256, created_at, glossary_universe)
                SELECT ?, work_id, id, language, isbn, title, publisher, translator, ?, ?, ?,
                    (SELECT category FROM works WHERE works.id=editions.work_id)
                FROM editions WHERE work_id=? AND id=?
                """, revision, ownerId, sha256, now, workId, editionId);
        if (inserted != 1) throw ApiException.invalid("Edition does not belong to this work");
        var ids = new ArrayList<String>();
        for (Grant grant : grants) {
            validate(grant, ownerId, now);
            String id = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO document_grants(id, revision_id, scope, account_id, evidence_ref,
                        destination, granted_at, expires_at) VALUES(?,?,?,?,?,?,?,?)
                    """, id, revision, grant.scope().name(), grant.accountId(), grant.evidenceRef(),
                    grant.destination(), now, grant.expiresAt());
            for (Use use : grant.uses())
                jdbc.update("INSERT INTO document_grant_uses(grant_id, use_name) VALUES(?,?)", id, use.value);
            ids.add(id);
        }
        return new Registration(revision, List.copyOf(ids));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    boolean revoke(String grantId) {
        var revisions=jdbc.queryForList("""
                SELECT id FROM document_revisions WHERE id=(SELECT revision_id FROM document_grants WHERE id=?) FOR UPDATE
                """,String.class,grantId);
        if (revisions.isEmpty() || jdbc.update("UPDATE document_grants SET revoked_at=CURRENT_TIMESTAMP WHERE id=? AND revoked_at IS NULL",
                grantId)!=1) return false;
        String id=revisions.getFirst();
        // An individual withdrawal must not remove another subject's active or future grant.
        var owners=jdbc.queryForList("""
                SELECT owner_account_id FROM document_revisions d WHERE id=?
                AND NOT EXISTS (SELECT 1 FROM document_grants g WHERE g.revision_id=d.id
                    AND g.revoked_at IS NULL AND g.expires_at>CURRENT_TIMESTAMP)
                """,String.class,id);
        if (!owners.isEmpty()) DocumentLifecycleService.queue(jdbc,owners.getFirst(),id);
        return true;
    }

    private void validate(Grant grant, String ownerId, OffsetDateTime now) {
        if (grant == null || grant.scope() == null || (grant.scope() == Scope.OWNER) != (ownerId != null)
                || (grant.scope() == Scope.ACCOUNT) != (grant.accountId() != null)
                || grant.evidenceRef() == null || !grant.evidenceRef().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                || grant.expiresAt() == null || !grant.expiresAt().isAfter(now)
                || grant.uses() == null || grant.uses().isEmpty() || grant.uses().stream().anyMatch(Objects::isNull)
                || (grant.uses().contains(Use.SEND_EXTERNAL) ? !slug(grant.destination()) : grant.destination() != null))
            throw ApiException.invalid("Invalid document grant");
        if (grant.accountId() != null) requireAccount(grant.accountId());
    }

    private void requireAccount(String id) {
        if (jdbc.queryForList("SELECT id FROM accounts WHERE id=?", String.class, id).isEmpty())
            throw ApiException.invalid("Unknown account");
    }

    private static boolean slug(String value) {
        return value != null && value.matches("[a-z0-9][a-z0-9-]{0,119}");
    }
}
