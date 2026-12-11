package com.loreatlas.catalog;

import static com.loreatlas.catalog.ReviewModels.*;
import static com.loreatlas.catalog.Models.Source;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Human reviewed metadata corrections; no model execution or arbitrary URL fetching. */
@Service
@Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
public class ReviewService {
    private static final List<String> FIELDS = List.of("title", "author", "series", "year", "intro", "aliases");
    private static final Set<String> STATUSES = Set.of("pending", "approved", "rejected");
    private final JdbcTemplate jdbc;
    private final CatalogueService catalogue;
    private final ObjectMapper mapper;
    public ReviewService(JdbcTemplate jdbc, CatalogueService catalogue, ObjectMapper mapper) {
        this.jdbc = jdbc; this.catalogue = catalogue; this.mapper = mapper;
    }

    public Context context(String workId) { return snapshot(workId).context(); }

    public Map<String,Object> history(String workId, int limit, int offset) {
        pagination(limit, offset);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM works WHERE id=?)", Boolean.class, workId)))
            throw new ApiException(404, "WORK_NOT_FOUND", "Work not found");
        long total = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM catalogue_changes WHERE work_id=?", Long.class, workId));
        var items = jdbc.query("SELECT * FROM catalogue_changes WHERE work_id=? ORDER BY reviewed_at DESC,id DESC LIMIT ? OFFSET ?",
                (rs,n) -> new PublicChange(rs.getString("id"), rs.getString("work_id"), parse(rs.getString("previous_values")),
                        parse(rs.getString("applied_changes")), evidence(rs.getString("evidence_snapshot")), time(rs,"reviewed_at")), workId, limit, offset);
        return Map.of("items", items, "total", total, "limit", limit, "offset", offset);
    }

    public Map<String,Object> list(String accountId, String status, int limit, int offset) {
        pagination(limit, offset);
        require(status == null || STATUSES.contains(status), "Unknown correction status");
        String where = " WHERE 1=1";
        var parameters = new ArrayList<Object>();
        if (accountId != null) { where += " AND account_id=?"; parameters.add(accountId); }
        if (status != null) { where += " AND status=?"; parameters.add(status); }
        long total = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM correction_proposals" + where, Long.class, parameters.toArray()));
        parameters.add(limit); parameters.add(offset);
        var items = jdbc.query("SELECT * FROM correction_proposals" + where + " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?",
                this::correction, parameters.toArray());
        return Map.of("items", items, "total", total, "limit", limit, "offset", offset);
    }

    public Correction owned(String accountId, String id) {
        return single(jdbc.query("SELECT * FROM correction_proposals WHERE id=? AND account_id=?", this::correction, id, accountId));
    }

    public Map<String,Object> inspect(String id) {
        Correction correction = find(id);
        Context current = context(correction.workId());
        return Map.of("correction", correction, "current", current, "stale", !current.baseRevision().equals(correction.baseRevision()));
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Correction submit(String accountId, Submission input, String key) {
        require(input != null, "A correction is required");
        require(key != null && key.matches("[A-Za-z0-9._:-]{1,128}"), "A valid Idempotency-Key is required");
        require(input.workId() != null && input.workId().matches("[a-z0-9][a-z0-9-]{0,119}"), "Invalid work ID");
        require(input.baseRevision() != null && input.baseRevision().matches("[a-f0-9]{64}"), "Invalid baseRevision");
        text(input.reason(), 2000, "reason");
        require(input.changes() != null && input.changes().isObject() && !input.changes().isEmpty(), "A nonempty changes object is required");
        require(input.evidence() != null && !input.evidence().isEmpty() && input.evidence().size() <= 5, "Provide one to five evidence entries");
        for (EvidenceInput entry : input.evidence()) {
            require(entry != null && entry.sourceId() != null, "Invalid evidence source");
            text(entry.locator(), 300, "evidence.locator"); text(entry.note(), 1000, "evidence.note");
        }
        // Serialization with imports also makes the pending limit and idempotency check atomic.
        lock();
        String requestHash = digest(mapper.valueToTree(input));
        var existing = jdbc.query("SELECT * FROM correction_proposals WHERE account_id=? AND idempotency_key=?", this::correction, accountId, key);
        if (!existing.isEmpty()) {
            String stored = jdbc.queryForObject("SELECT request_hash FROM correction_proposals WHERE id=?", String.class, existing.getFirst().id());
            if (!requestHash.equals(stored)) throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "This key was used for different content");
            return existing.getFirst();
        }
        Snapshot current = snapshot(input.workId());
        fresh(input.baseRevision(), current.context().baseRevision());
        ObjectNode changes = checkedChanges(input.changes(), current.context().values());
        var sources = new HashMap<String,Source>();
        current.context().sources().forEach(source -> sources.put(source.id(), source));
        var seen = new HashSet<String>();
        var evidence = new ArrayList<Evidence>();
        for (EvidenceInput entry : input.evidence()) {
            require(sources.containsKey(entry.sourceId()) && seen.add(entry.sourceId()), "Evidence must identify distinct sources linked to this work");
            evidence.add(new Evidence(sources.get(entry.sourceId()), entry.locator(), entry.note()));
        }
        long pending = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM correction_proposals WHERE account_id=? AND status='pending'", Long.class, accountId));
        if (pending >= 20) throw new ApiException(409, "CORRECTION_LIMIT", "At most 20 pending corrections are allowed per account");
        ObjectNode previous = mapper.createObjectNode();
        changes.fieldNames().forEachRemaining(field -> previous.set(field, current.context().values().get(field)));
        String id = UUID.randomUUID().toString();
        jdbc.update("""
            INSERT INTO correction_proposals(id,account_id,work_id,work_title,base_revision,idempotency_key,request_hash,
                previous_values,proposed_changes,reason,evidence_snapshot,status,created_at)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,'pending',?)
            """, id, accountId, input.workId(), current.work().path("title").asText(), input.baseRevision(), key, requestHash,
                json(previous), json(changes), input.reason(), json(evidence), OffsetDateTime.now());
        return find(id);
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Correction review(String id, Decision input) {
        require(input != null && Set.of("approve", "reject").contains(Objects.toString(input.decision(), "")), "Unknown review decision");
        text(input.note(), 2000, "review note");
        lock();
        Correction correction = find(id);
        String nextStatus = "approve".equals(input.decision()) ? "approved" : "rejected";
        if (!"pending".equals(correction.status())) {
            if (nextStatus.equals(correction.status()) && input.note().equals(correction.reviewNote())) return correction;
            throw new ApiException(409, "CORRECTION_REVIEWED", "This correction already has a final decision");
        }
        OffsetDateTime now = OffsetDateTime.now();
        if ("approved".equals(nextStatus)) {
            fresh(correction.baseRevision(), context(correction.workId()).baseRevision());
            catalogue.applyReviewedChanges(correction.workId(), (ObjectNode) correction.changes());
            jdbc.update("INSERT INTO catalogue_changes(id,work_id,previous_values,applied_changes,evidence_snapshot,reviewed_at) VALUES(?,?,?,?,?,?)",
                    correction.id(), correction.workId(), json(correction.previousValues()), json(correction.changes()), json(correction.evidence()), now);
        }
        jdbc.update("UPDATE correction_proposals SET status=?,review_note=?,reviewed_at=? WHERE id=?",
                nextStatus, input.note(), now, id);
        return find(id);
    }

    private Snapshot snapshot(String workId) {
        JsonNode work = mapper.valueToTree(catalogue.detail(workId));
        ObjectNode values = mapper.createObjectNode();
        FIELDS.forEach(field -> values.set(field, work.get(field)));
        List<Source> sources = mapper.convertValue(work.get("sources"), new TypeReference<>() {});
        return new Snapshot(work, new Context(workId, digest(work), values, sources));
    }
    private record Snapshot(JsonNode work, Context context) {}

    private ObjectNode checkedChanges(JsonNode changes, JsonNode current) {
        ObjectNode result = mapper.createObjectNode();
        changes.fields().forEachRemaining(entry -> {
            String name = entry.getKey(); JsonNode value = entry.getValue();
            require(FIELDS.contains(name), "This field cannot be changed through corrections");
            switch (name) {
                case "title", "author" -> nodeText(value, 300, name);
                case "intro" -> nodeText(value, 1200, name);
                case "series" -> require(value.isNull() || value.isTextual() && value.textValue().length() <= 300, "Invalid series");
                case "year" -> require(value.isNull() || value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 1900 && value.intValue() <= 2100, "Invalid year");
                case "aliases" -> {
                    require(value.isArray() && value.size() <= 50, "Invalid aliases");
                    var unique = new TreeSet<String>();
                    for (JsonNode alias : value) { nodeText(alias, 300, "alias"); require(unique.add(alias.textValue()), "Duplicate alias"); }
                    value = mapper.valueToTree(unique);
                    // Aliases are a set; changing their order is not a correction.
                    var prior = new TreeSet<String>(); current.get("aliases").forEach(alias -> prior.add(alias.textValue()));
                    if (unique.equals(prior)) return;
                }
                default -> throw new IllegalStateException("Unhandled editable field");
            }
            if (!value.equals(current.get(name))) result.set(name, value);
        });
        require(!result.isEmpty(), "The proposal does not change any editable value");
        return result;
    }

    private void lock() { jdbc.queryForObject("SELECT id FROM catalogue_lock WHERE id=1 FOR UPDATE", Integer.class); }
    private Correction find(String id) { return single(jdbc.query("SELECT * FROM correction_proposals WHERE id=?", this::correction, id)); }
    private static Correction single(List<Correction> rows) {
        if (rows.isEmpty()) throw new ApiException(404, "CORRECTION_NOT_FOUND", "Correction not found");
        return rows.getFirst();
    }
    private Correction correction(ResultSet rs, int row) throws SQLException {
        return new Correction(rs.getString("id"), rs.getString("work_id"), rs.getString("work_title"), rs.getString("base_revision"),
                parse(rs.getString("previous_values")), parse(rs.getString("proposed_changes")), rs.getString("reason"),
                evidence(rs.getString("evidence_snapshot")), rs.getString("status"), rs.getString("review_note"), time(rs,"created_at"), time(rs,"reviewed_at"));
    }
    private static String time(ResultSet rs, String field) throws SQLException {
        OffsetDateTime value = rs.getObject(field, OffsetDateTime.class); return value == null ? null : value.toString();
    }
    private List<Evidence> evidence(String value) { return mapper.convertValue(parse(value), new TypeReference<>() {}); }
    private JsonNode parse(String value) {
        try { return mapper.readTree(value); } catch (JsonProcessingException e) { throw new IllegalStateException("Invalid persisted correction data", e); }
    }
    private String json(Object value) {
        try { return mapper.writeValueAsString(value); } catch (JsonProcessingException e) { throw new IllegalStateException("Cannot serialize correction", e); }
    }
    private String digest(JsonNode value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json(canonical(value)).getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            ObjectNode result = mapper.createObjectNode(); var keys = new TreeSet<String>(); value.fieldNames().forEachRemaining(keys::add);
            keys.forEach(key -> result.set(key, canonical(value.get(key)))); return result;
        }
        if (value.isArray()) { var result = mapper.createArrayNode(); value.forEach(item -> result.add(canonical(item))); return result; }
        return value;
    }
    private static void pagination(int limit, int offset) { require(limit >= 1 && limit <= 50 && offset >= 0 && offset <= 10000, "Invalid pagination"); }
    private static void fresh(String base, String current) {
        if (!base.equals(current)) throw new ApiException(409, "CORRECTION_STALE", "The work or its sources changed; reload the current data and submit a new correction");
    }
    private static void nodeText(JsonNode value, int max, String field) { require(value.isTextual(), "Invalid " + field); text(value.textValue(), max, field); }
    private static void text(String value, int max, String field) { require(value != null && !value.isBlank() && value.length() <= max, "Invalid " + field); }
    private static void require(boolean condition, String message) { if (!condition) throw new ApiException(422, "VALIDATION_ERROR", message); }
}
