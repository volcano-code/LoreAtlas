package com.loreatlas.catalog;

import static com.loreatlas.catalog.DocumentGrantService.*;
import static com.loreatlas.catalog.DocumentGrantService.Use.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.transaction.annotation.Isolation.*;

import java.io.*;
import java.security.*;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.Semaphore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The same database transaction publishes the approved revision and the encrypted manifest. */
@Service
@EnableScheduling
@Transactional(isolation=READ_COMMITTED)
public class DocumentImportService {
    static final int PART_SIZE = 1024 * 1024;
    private static final Map<String,Integer> LIMITS = Map.of("txt",5, "epub",30, "pdf",100);
    private static final String COLUMNS = """
            SELECT id,owner_account_id,format,byte_length,content_sha256,work_id,edition_id,edition_identity,
                   evidence_ref,grant_expires_at,expires_at,revision_id,encrypted_title,allow_translate
            FROM document_uploads
            """;
    private final JdbcTemplate jdbc;
    private final DocumentCipher cipher;
    private final DocumentGrantService grants;
    // Bound total in-process parser memory, especially for compressed books.
    private final Semaphore inspector = new Semaphore(1);

    public DocumentImportService(JdbcTemplate jdbc, DocumentCipher cipher, DocumentGrantService grants) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.grants = grants;
    }

    public record Request(String title, String format, long byteLength, String sha256, boolean consent,
                          String workId, String editionId, String evidenceRef, OffsetDateTime expiresAt, Boolean allowExport, Boolean allowTranslate) {
        @Override public String toString() { return "Request[redacted]"; }
    }

    public record Upload(String uploadId, String title, String format, int byteLength, int partSize, List<Integer> received,
                         String revisionId, OffsetDateTime expiresAt, String sha256, boolean available,
                         String workId, String editionId, OffsetDateTime grantExpiresAt, String evidenceRef) {
        @Override public String toString() { return "Upload[redacted]"; }
    }

    record Part(byte[] bytes, String sha256) {}
    private record Row(String id, String owner, String format, int length, String digest, String work, String edition,
                       String identity, String evidence, OffsetDateTime until, OffsetDateTime expiry,
                       String revision, byte[] title,boolean translate) {
        int count() { return (length + PART_SIZE - 1) / PART_SIZE; }
        int size(int n) {
            if (n < 0 || n >= count()) throw ApiException.invalid("Invalid part number");
            return Math.min(length - n * PART_SIZE, PART_SIZE);
        }
        String context(String purpose) {
            // All identifiers have restricted alphabets. Bind each object to
            // immutable upload metadata and a distinct purpose/part number.
            return String.join("|", "loreatlas-v1", id, owner, format, String.valueOf(length), digest, work, edition,
                    identity, evidence, until.toInstant().toString(), purpose);
        }
    }

    private Row row(ResultSet rs, int index) throws SQLException {
        return new Row(rs.getString("id"), rs.getString("owner_account_id"), rs.getString("format"),
                rs.getInt("byte_length"), rs.getString("content_sha256"), rs.getString("work_id"),
                rs.getString("edition_id"), rs.getString("edition_identity"), rs.getString("evidence_ref"),
                rs.getObject("grant_expires_at", OffsetDateTime.class), rs.getObject("expires_at", OffsetDateTime.class),
                rs.getString("revision_id"), rs.getBytes("encrypted_title"),rs.getBoolean("allow_translate"));
    }

    Upload create(String owner, Request request) {
        cipher.requireKey();
        var now = now();
        validate(owner, request, now);
        purgeExpired();
        // One quota and deduplication decision at a time per account. All
        // licensed imports share the existing catalogue serialization row.
        if (owner == null) lockCatalogue();
        else if (jdbc.queryForList("SELECT id FROM accounts WHERE id=? FOR UPDATE", String.class, owner).isEmpty())
            throw new ApiException(401, "AUTH_REQUIRED", "Sign in to upload");
        if (owner!=null) DocumentLifecycleService.finishPending(jdbc,owner,request.sha256);
        var existing = owned(owner);
        long reserved = 0;
        for (Row row : existing) {
            reserved += row.length;
            if (!row.digest.equals(request.sha256)) continue;
            if (row.translate!=Boolean.TRUE.equals(request.allowTranslate) || row.length != request.byteLength || !row.format.equals(request.format)
                    || !Objects.equals(row.work, request.workId) || !Objects.equals(row.edition, request.editionId)
                    || (owner == null && (!row.evidence.equals(request.evidenceRef)
                    || !row.until.isEqual(request.expiresAt.truncatedTo(ChronoUnit.MICROS)))))
                throw conflict();
            requireAccess(row);
            Upload resumed = summary(row);
            if (!resumed.title.equals(request.title.strip())) throw conflict();
            return resumed;
        }
        if (existing.size() >= 50 || reserved + request.byteLength > 256L * PART_SIZE)
            throw new ApiException(413, "UPLOAD_QUOTA_EXCEEDED", "Upload count or reserved storage exceeds quota");
        String identity = editionIdentity(request.workId, request.editionId);
        if (request.workId != null && identity == null) throw ApiException.invalid("Edition does not belong to work");
        String id = UUID.randomUUID().toString();
        var until = owner == null ? request.expiresAt.truncatedTo(ChronoUnit.MICROS) : now.plusYears(100);
        Row initial = new Row(id, owner, request.format, (int) request.byteLength, request.sha256, request.workId,
                request.editionId, identity, owner == null ? request.evidenceRef : "owner-consent:" + id,
                until, until.isBefore(now.plusDays(1)) ? until : now.plusDays(1), null, null, Boolean.TRUE.equals(request.allowTranslate));
        jdbc.update("""
                INSERT INTO document_uploads(id,owner_account_id,encrypted_title,format,byte_length,content_sha256,
                    work_id,edition_id,edition_identity,evidence_ref,grant_expires_at,created_at,expires_at,allow_translate)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, owner, cipher.encrypt(request.title.strip().getBytes(UTF_8), initial.context("title")),
                initial.format, initial.length, initial.digest, initial.work, initial.edition, identity,
                initial.evidence, until, now, initial.expiry,initial.translate);
        return summary(find(owner, id));
    }

    private void validate(String owner, Request r, OffsetDateTime now) {
        if (r == null || !r.consent || r.title == null || r.title.isBlank() || r.title.codePointCount(0,r.title.length()) > 200
                || r.title.codePoints().anyMatch(Character::isISOControl) || r.format == null || !LIMITS.containsKey(r.format)
                || r.byteLength < 1 || !digest(r.sha256) || (r.workId == null) != (r.editionId == null)
                || (r.workId != null && (!slug(r.workId) || !slug(r.editionId))))
            throw ApiException.invalid("Invalid document metadata or missing consent");
        if (r.byteLength > LIMITS.get(r.format) * PART_SIZE) throw DocumentInspector.limit();
        if (owner == null) {
            if (r.allowTranslate!=null || r.workId == null || r.evidenceRef == null || !r.evidenceRef.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
                    || r.expiresAt == null || !r.expiresAt.isAfter(now) || !Boolean.TRUE.equals(r.allowExport))
                throw ApiException.invalid("Public imports require edition, evidence, expiry and export authorization");
        } else if (r.evidenceRef != null || r.expiresAt != null || r.allowExport != null) {
            throw ApiException.invalid("Personal uploads cannot grant public rights");
        }
    }

    private String editionIdentity(String work, String edition) {
        if (work == null) return null;
        var identities = jdbc.query("SELECT language,isbn,title,publisher,translator FROM editions WHERE work_id=? AND id=?",
                (rs,n) -> {
                    StringBuilder fields = new StringBuilder();
                    for (int i=1; i<=5; i++) {
                        String value = rs.getString(i);
                        fields.append(value == null ? -1 : value.length()).append(':').append(value);
                    }
                    return AccountService.digest(fields.toString());
                }, work, edition);
        return identities.isEmpty() ? null : identities.getFirst();
    }

    @Transactional(readOnly=true, isolation=REPEATABLE_READ)
    List<Upload> list(String owner) {
        cipher.requireKey();
        return visible(owner, owned(owner), false);
    }

    @Transactional(readOnly=true, isolation=REPEATABLE_READ)
    List<Upload> publicEditions(String work) {
        cipher.requireKey();
        if (!slug(work)) throw ApiException.invalid("Invalid work ID");
        return visible(null, jdbc.query(COLUMNS + """
                WHERE owner_account_id IS NULL AND revision_id IS NOT NULL AND work_id=? ORDER BY id
                """, this::row, work), true);
    }

    private List<Row> owned(String owner) {
        return jdbc.query(COLUMNS + """
                WHERE owner_account_id IS NOT DISTINCT FROM ? AND (expires_at IS NULL OR expires_at>?)
                AND NOT EXISTS (SELECT 1 FROM document_purges p WHERE p.revision_id=document_uploads.revision_id)
                ORDER BY created_at DESC,id
                """, this::row, owner, now());
    }

    private List<Upload> visible(String owner, List<Row> rows, boolean publicListing) {
        var revisions = rows.stream().map(Row::revision).filter(Objects::nonNull).toList();
        var allowed = grants.downloadable(owner, revisions, now());
        // Keep disabled entries visible to their uploader for cleanup. Public
        // browsing never exposes pending records, lapsed rights or evidence.
        var items = new ArrayList<Upload>();
        for (var row : rows) {
            boolean available = row.revision != null && allowed.contains(row.revision);
            if (available || !publicListing) items.add(summary(row, available, publicListing));
        }
        return items;
    }

    private void requireAccess(Row row) {
        if (row.revision != null && grants.downloadable(row.owner, List.of(row.revision), now()).isEmpty()) throw missing();
    }

    private Upload summary(Row row) { return summary(row, row.revision != null, false); }

    private Upload summary(Row row, boolean available, boolean publicListing) {
        String title = new String(cipher.decrypt(row.title, row.context("title")), UTF_8);
        List<Integer> received = row.revision == null ? jdbc.queryForList(
                "SELECT part_number FROM document_upload_parts WHERE upload_id=? ORDER BY part_number", Integer.class, row.id)
                : java.util.stream.IntStream.range(0, row.count()).boxed().toList();
        return new Upload(row.id, title, row.format, row.length, PART_SIZE, received, row.revision, row.expiry,
                row.digest, available, row.work, row.edition, row.owner == null ? row.until : null,
                row.owner == null && !publicListing ? row.evidence : null);
    }

    private Row find(String owner, String id) {
        cipher.requireKey();
        var rows = jdbc.query(COLUMNS + """
                WHERE id=? AND owner_account_id IS NOT DISTINCT FROM ? FOR UPDATE
                """, this::row, id, owner);
        if (rows.isEmpty()) throw missing();
        Row row = rows.getFirst();
        if (row.expiry != null && !row.expiry.isAfter(now())) throw missing();
        return row;
    }

    Upload put(String owner, String id, int n, String hash, byte[] bytes) {
        Row row = find(owner, id);
        requireAccess(row);
        if (!digest(hash) || row.size(n) != bytes.length) throw ApiException.invalid("Invalid part length or digest");
        if (!hash.equals(hash(bytes))) throw mismatch();
        var previous = jdbc.queryForList("SELECT part_sha256 FROM document_upload_parts WHERE upload_id=? AND part_number=?",
                String.class, id, n);
        if (!previous.isEmpty()) {
            if (!hash.equals(previous.getFirst())) throw conflict();
        } else {
            if (row.revision != null) throw conflict();
            jdbc.update("INSERT INTO document_upload_parts(upload_id,part_number,part_sha256,encrypted_bytes) VALUES(?,?,?,?)",
                    id, n, hash, cipher.encrypt(bytes, row.context("part:" + n + ":" + hash)));
        }
        return summary(row);
    }

    Upload complete(String owner, String id) {
        Row row = find(owner, id);
        requireAccess(row);
        Upload current = summary(row);
        if (row.revision != null) return current;
        if (current.received.size() != row.count())
            throw new ApiException(409, "UPLOAD_INCOMPLETE", "One or more parts are missing");
        String manifest = inspect(row,-1);
        if (row.work != null) {
            lockCatalogue();
            if (!row.identity.equals(editionIdentity(row.work, row.edition)))
                throw new ApiException(409, "EDITION_CHANGED", "Edition changed during upload");
        }
        if (!row.expiry.isAfter(now()) || !row.until.isAfter(now())) throw missing();
        var grant = new Grant(owner == null ? Scope.PUBLIC : Scope.OWNER, null,
                row.translate && owner!=null ? Set.of(READ, HOST, EXPORT, TRANSLATE) : Set.of(READ, HOST, EXPORT), row.evidence, null, row.until);
        var registered = grants.register(row.work, row.edition, owner, row.digest, List.of(grant));
        jdbc.update("UPDATE document_uploads SET revision_id=?,encrypted_manifest=?,expires_at=NULL WHERE id=?",
                registered.revisionId(), cipher.encrypt(manifest.getBytes(UTF_8), row.context("manifest:" + registered.revisionId())), id);
        return summary(find(owner, id));
    }

    String extract(String revision, int index) {
        cipher.requireKey();
        var rows=jdbc.query(COLUMNS+" WHERE revision_id=?",this::row,revision);
        if (rows.isEmpty()) throw DocumentLifecycleService.unavailable();
        Row row=rows.getFirst();
        var manifests=jdbc.queryForList("SELECT encrypted_manifest FROM document_uploads WHERE id=?",byte[].class,row.id);
        if (manifests.isEmpty()) throw DocumentLifecycleService.unavailable();
        try {
            var manifest=new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                    cipher.decrypt(manifests.getFirst(),row.context("manifest:"+revision)));
            if (index>=manifest.path(row.format.equals("pdf")?"pages":"chapters").asInt())
                throw DocumentLifecycleService.unavailable();
        } catch (IOException ex) { throw DocumentCipher.unavailable(); }
        return inspect(row,index);
    }

    private String inspect(Row row,int index) {
        if (!inspector.tryAcquire()) throw new ApiException(503, "DOCUMENT_INSPECTOR_BUSY", "Retry completion shortly");
        try {
            var digest = sha256();
            // Decrypt one bounded part at a time. Hash at the part boundary
            // before a parser can buffer, skip, or close its input.
            var streams = new Enumeration<InputStream>() {
                private int index;
                public boolean hasMoreElements() { return index < row.count(); }
                public InputStream nextElement() {
                    var part = load(row, index++);
                    digest.update(part.bytes);
                    return new ByteArrayInputStream(part.bytes);
                }
            };
            String manifest;
            try (var input = new SequenceInputStream(streams)) {
                manifest = DocumentInspector.inspect(row.format, input, row.length,index);
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(row.digest)) throw mismatch();
            return manifest;
        } catch (IOException invalid) {
            throw new ApiException(503, "DOCUMENT_INSPECTOR_UNAVAILABLE", "Document inspector is unavailable");
        } finally { inspector.release(); }
    }

    @Transactional(readOnly=true, isolation=READ_COMMITTED)
    Part read(String actor, String id, int n) {
        cipher.requireKey();
        var rows = jdbc.query(COLUMNS + """
                WHERE id=? AND revision_id IS NOT NULL AND (owner_account_id IS NULL OR owner_account_id=?)
                """, this::row, id, actor);
        if (rows.isEmpty()) throw missing();
        Row row = rows.getFirst();
        requireAccess(row);
        // A revision link must authenticate under the key used at publication,
        // independently of the database authorization check above.
        byte[] manifest = jdbc.queryForObject("SELECT encrypted_manifest FROM document_uploads WHERE id=?", byte[].class, id);
        cipher.decrypt(manifest, row.context("manifest:" + row.revision));
        var part=load(row,n);
        requireAccess(row);
        return part;
    }

    // Caller enforces live read, host and translate grants; export is independent.
    byte[] translationManifest(String revision) {
        var rows=jdbc.query(COLUMNS+" WHERE revision_id=?",this::row,revision);
        if (rows.isEmpty()) throw DocumentLifecycleService.unavailable();
        var row=rows.getFirst();
        var manifest=jdbc.queryForObject("SELECT encrypted_manifest FROM document_uploads WHERE id=?",byte[].class,row.id);
        return cipher.decrypt(manifest,row.context("manifest:"+revision));
    }

    byte[] readingManifest(String actor, String revision) {
        var rows = jdbc.query(COLUMNS + " WHERE revision_id=? AND owner_account_id=?", this::row,revision,actor);
        if (rows.isEmpty()) throw missing();
        Row row=rows.getFirst();
        requireAccess(row);
        var manifest=jdbc.queryForObject("SELECT encrypted_manifest FROM document_uploads WHERE id=?",byte[].class,row.id);
        return cipher.decrypt(manifest,row.context("manifest:" + revision));
    }

    private Part load(Row row, int n) {
        int size = row.size(n);
        var parts = jdbc.query("SELECT part_sha256, encrypted_bytes FROM document_upload_parts WHERE upload_id=? AND part_number=?",
                (rs, i) -> {
                    String hash = rs.getString(1);
                    byte[] bytes = cipher.decrypt(rs.getBytes(2), row.context("part:" + n + ":" + hash));
                    if (bytes.length != size || !hash(bytes).equals(hash)) throw DocumentCipher.unavailable();
                    return new Part(bytes, hash);
                }, row.id, n);
        if (parts.isEmpty()) throw DocumentCipher.unavailable();
        return parts.getFirst();
    }

    void delete(String owner, String id) {
        var row = find(owner, id);
        if (row.revision == null) jdbc.update("DELETE FROM document_uploads WHERE id=?", id);
        else {
            // The legacy upload API promises a completed deletion at 204.
            if (jdbc.queryForList("""
                    SELECT id FROM document_revisions WHERE id=? AND owner_account_id IS NOT DISTINCT FROM ?
                        AND content_sha256=? AND work_id IS NOT DISTINCT FROM ? AND edition_id IS NOT DISTINCT FROM ?
                    """,String.class,row.revision,owner,row.digest,row.work,row.edition).isEmpty())
                throw DocumentCipher.unavailable();
            var receipt=DocumentLifecycleService.queue(jdbc,owner,row.revision);
            DocumentLifecycleService.purge(jdbc,receipt.purgeId());
        }
    }

    @Scheduled(initialDelay=3600000, fixedDelay=3600000)
    public void purgeExpired() {
        if (cipher.enabled()) jdbc.update("DELETE FROM document_uploads WHERE revision_id IS NULL AND expires_at<=CURRENT_TIMESTAMP");
    }

    private void lockCatalogue() { jdbc.queryForObject("SELECT id FROM catalogue_lock WHERE id=1 FOR UPDATE", Integer.class); }
    private static OffsetDateTime now() { return OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS); }
    private static boolean slug(String value) { return value != null && value.matches("[a-z0-9][a-z0-9-]{0,119}"); }
    private static boolean digest(String value) { return value != null && value.matches("[a-f0-9]{64}"); }
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static String hash(byte[] data) { return HexFormat.of().formatHex(sha256().digest(data)); }
    private static ApiException missing() { return new ApiException(404, "UPLOAD_NOT_FOUND", "Upload not found"); }
    private static ApiException conflict() { return new ApiException(409, "UPLOAD_CONFLICT", "Upload metadata or part conflicts with existing data"); }
    private static ApiException mismatch() { return new ApiException(422, "DIGEST_MISMATCH", "Document or part digest mismatch"); }
}
