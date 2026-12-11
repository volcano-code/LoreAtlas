package com.loreatlas.catalog;

import static com.loreatlas.catalog.Models.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
public class CatalogueService {
    private static final int SNAPSHOT_MAX_WORKS = 500;
    private static final int SNAPSHOT_MAX_ENTITIES = 500;
    private static final int SNAPSHOT_MAX_SOURCES = 2000;
    private static final int SNAPSHOT_MAX_BYTES = 4 * 1024 * 1024;
    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;
    private final ObjectMapper mapper;
    private final DatasetValidator validator;
    public CatalogueService(JdbcTemplate jdbc, ObjectMapper mapper, DatasetValidator validator) {
        this.jdbc = jdbc; this.named = new NamedParameterJdbcTemplate(jdbc); this.mapper = mapper; this.validator = validator;
    }

    public Map<String,Object> search(String q, String category, String entity, boolean chineseOnly, int limit, int offset) {
        checkQuery(q, category);
        if (limit < 1 || limit > 100 || offset < 0 || offset > 100_000) throw ApiException.invalid("Invalid pagination");
        if (entity != null && !entity.isBlank() && !entity.matches("[a-z0-9][a-z0-9-]{0,119}")) throw ApiException.invalid("Invalid entity ID");
        var params = new HashMap<String,Object>();
        String where = " WHERE 1=1";
        if (category != null && !category.isBlank()) { where += " AND w.category=:category"; params.put("category", category); }
        if (entity != null && !entity.isBlank()) {
            where += " AND EXISTS (SELECT 1 FROM work_entities we WHERE we.work_id=w.id AND we.entity_id=:entity)";
            params.put("entity", entity);
        }
        if (chineseOnly) where += " AND w.verified_chinese=TRUE";
        if (q != null && !q.isBlank()) {
            params.put("term", like(q.strip()));
            where += """
                 AND (LOWER(w.title) LIKE :term ESCAPE '!' OR LOWER(w.chinese_title) LIKE :term ESCAPE '!'
                   OR LOWER(w.author) LIKE :term ESCAPE '!' OR LOWER(w.series) LIKE :term ESCAPE '!'
                   OR EXISTS (SELECT 1 FROM work_aliases wa WHERE wa.work_id=w.id AND wa.alias_normalized LIKE :term ESCAPE '!')
                   OR EXISTS (SELECT 1 FROM work_entities we JOIN entities e ON e.id=we.entity_id
                     WHERE we.work_id=w.id AND (LOWER(e.name) LIKE :term ESCAPE '!' OR LOWER(e.english_name) LIKE :term ESCAPE '!'
                       OR EXISTS (SELECT 1 FROM entity_aliases ea WHERE ea.entity_id=e.id AND ea.alias_normalized LIKE :term ESCAPE '!'))))
                """;
        }
        long total = Objects.requireNonNull(named.queryForObject("SELECT COUNT(*) FROM works w" + where, params, Long.class));
        params.put("limit", limit); params.put("offset", offset);
        var page = named.query("SELECT w.* FROM works w" + where + " ORDER BY w.category, w.title, w.id LIMIT :limit OFFSET :offset", params, this::workColumns);
        var items = hydrateWorks(page);
        return Map.of("items", items, "total", total, "limit", limit, "offset", offset);
    }

    public Map<String,Object> detail(String id) {
        var rows = jdbc.query("SELECT * FROM works WHERE id=?", this::workColumns, id);
        if (rows.isEmpty()) throw new ApiException(404,"WORK_NOT_FOUND","Work not found");
        var view = hydrateWorks(rows).getFirst();
        @SuppressWarnings("unchecked") var ids = (List<String>) view.get("sourceIds");
        view.put("sources", named.query("SELECT * FROM sources WHERE id IN (:ids) ORDER BY id", Map.of("ids",ids), this::sourceColumns));
        return view;
    }

    /** Internal bounded bulk read for private bookshelves; hydration uses seven queries, not one per work. */
    public Map<String,Map<String,Object>> byIds(Collection<String> ids) {
        if (ids.size() > 500) throw ApiException.invalid("At most 500 work IDs are supported");
        if (ids.isEmpty()) return Map.of();
        var rows = named.query("SELECT * FROM works WHERE id IN (:ids) ORDER BY id", Map.of("ids", ids), this::workColumns);
        var result = new LinkedHashMap<String,Map<String,Object>>();
        for (var work : hydrateWorks(rows)) result.put((String)work.get("id"), work);
        return result;
    }

    public void checkDatabase() { jdbc.queryForObject("SELECT 1", Integer.class); }

    /** One read-only MVCC view, including hydration and source rights. Never returns a partial corpus. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ObjectNode snapshot() {
        long total = count("works");
        if (total > SNAPSHOT_MAX_WORKS || count("entities") > SNAPSHOT_MAX_ENTITIES
                || count("sources") > SNAPSHOT_MAX_SOURCES) throw snapshotCapacityExceeded();
        var versions = jdbc.queryForList("SELECT data_value FROM catalogue_metadata WHERE name='datasetVersion'", String.class);
        var content = new LinkedHashMap<String,Object>();
        content.put("datasetVersion", versions.isEmpty() ? "empty" : versions.getFirst());
        content.put("complete", true);
        content.put("total", total);
        content.put("works", hydrateWorks(jdbc.query("SELECT * FROM works ORDER BY id", this::workColumns)));
        content.put("entities", entities(null, null));
        content.put("sources", sources());
        // Sort object keys recursively; database child lists already have stable ORDER BY clauses.
        // Import timestamps, job IDs, private accounts and operational state are deliberately absent.
        ObjectNode result = (ObjectNode) canonicalJson(mapper.valueToTree(content));
        result.put("revision", hash(result));
        try {
            if (mapper.writeValueAsBytes(result).length > SNAPSHOT_MAX_BYTES) throw snapshotCapacityExceeded();
        } catch (JsonProcessingException e) { throw new IllegalStateException("Cannot serialize catalogue snapshot", e); }
        return result;
    }

    private JsonNode canonicalJson(JsonNode node) {
        if (node.isObject()) {
            ObjectNode result = mapper.createObjectNode();
            var keys = new TreeSet<String>(); node.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) result.set(key, canonicalJson(node.get(key)));
            return result;
        }
        if (node.isArray()) {
            var result = mapper.createArrayNode();
            node.forEach(value -> result.add(canonicalJson(value)));
            return result;
        }
        return node;
    }

    private static ApiException snapshotCapacityExceeded() {
        return new ApiException(413, "SNAPSHOT_CAPACITY_EXCEEDED", "Complete catalogue snapshot exceeds the supported capacity");
    }

    public Map<String,Object> stats() {
        var counts = new LinkedHashMap<String,Long>();
        for (String category : List.of("fantasy", "aos", "30k", "40k"))
            counts.put(category, jdbc.queryForObject("SELECT COUNT(*) FROM works WHERE category=?", Long.class, category));
        var versions = jdbc.queryForList("SELECT data_value FROM catalogue_metadata WHERE name='datasetVersion'", String.class);
        return Map.of("totalWorks", count("works"), "categoryCounts", counts,
                "verifiedChineseEditions", jdbc.queryForObject("SELECT COUNT(*) FROM editions WHERE language='zh-CN' AND verification='verified'", Long.class),
                "readableWorks", jdbc.queryForObject("SELECT COUNT(*) FROM works WHERE site_readable=TRUE", Long.class),
                "reviewedRelations", count("work_entities"), "datasetVersion", versions.isEmpty() ? "empty" : versions.getFirst());
    }

    public List<Entity> entities(String q, String category) {
        checkQuery(q, category);
        String sql = "SELECT e.* FROM entities e WHERE 1=1";
        var params = new HashMap<String,Object>();
        if (category != null && !category.isBlank()) {
            sql += " AND EXISTS(SELECT 1 FROM entity_categories ec WHERE ec.entity_id=e.id AND ec.category=:category)";
            params.put("category", category);
        }
        if (q != null && !q.isBlank()) {
            sql += " AND (LOWER(e.name) LIKE :term ESCAPE '!' OR LOWER(e.english_name) LIKE :term ESCAPE '!'"
                    + " OR EXISTS(SELECT 1 FROM entity_aliases ea WHERE ea.entity_id=e.id AND ea.alias_normalized LIKE :term ESCAPE '!'))";
            params.put("term", like(q.strip()));
        }
        var rows = named.query(sql + " ORDER BY e.name, e.id LIMIT 500", params, (rs,n) -> new Entity(rs.getString("id"),rs.getString("name"),
                rs.getString("english_name"),rs.getString("entity_type"),List.of(),List.of()));
        if (rows.isEmpty()) return List.of();
        Map<String,Object> ids = Map.of("ids",rows.stream().map(Entity::id).toList());
        var aliases = groupStrings("SELECT entity_id,alias FROM entity_aliases WHERE entity_id IN (:ids) ORDER BY entity_id,alias",ids,"entity_id","alias");
        var categories = groupStrings("SELECT entity_id,category FROM entity_categories WHERE entity_id IN (:ids) ORDER BY entity_id,category",ids,"entity_id","category");
        return rows.stream().map(e -> new Entity(e.id(),e.name(),e.englishName(),e.type(),aliases.getOrDefault(e.id(),List.of()),categories.getOrDefault(e.id(),List.of()))).toList();
    }
    public List<Source> sources() { return jdbc.query("SELECT * FROM sources ORDER BY id", this::sourceColumns); }

    /** Bounded citation reads for route revisions; unrelated catalogue rows do not affect a route. */
    public Map<String,Source> sourcesByIds(Collection<String> ids) {
        if (ids.size() > 2000) throw ApiException.invalid("At most 2000 source IDs are supported");
        if (ids.isEmpty()) return Map.of();
        var result = new LinkedHashMap<String,Source>();
        named.query("SELECT * FROM sources WHERE id IN (:ids) ORDER BY id", Map.of("ids", ids), this::sourceColumns)
                .forEach(source -> result.put(source.id(), source));
        return result;
    }

    public Map<String,Entity> entitiesByIds(Collection<String> ids) {
        if (ids.size() > 2000) throw ApiException.invalid("At most 2000 entity IDs are supported");
        if (ids.isEmpty()) return Map.of();
        Map<String,Object> params = Map.of("ids", ids);
        var rows = named.query("SELECT * FROM entities WHERE id IN (:ids) ORDER BY id", params,
                (rs,n) -> new Entity(rs.getString("id"), rs.getString("name"), rs.getString("english_name"),
                        rs.getString("entity_type"), List.of(), List.of()));
        var aliases = groupStrings("SELECT entity_id,alias FROM entity_aliases WHERE entity_id IN (:ids) ORDER BY entity_id,alias", params, "entity_id", "alias");
        var categories = groupStrings("SELECT entity_id,category FROM entity_categories WHERE entity_id IN (:ids) ORDER BY entity_id,category", params, "entity_id", "category");
        var result = new LinkedHashMap<String,Entity>();
        rows.forEach(entity -> result.put(entity.id(), new Entity(entity.id(), entity.name(), entity.englishName(), entity.type(),
                aliases.getOrDefault(entity.id(), List.of()), categories.getOrDefault(entity.id(), List.of()))));
        return result;
    }

    /** Called only after review preconditions, while holding the import lock in the caller's transaction. */
    @Transactional(propagation=Propagation.MANDATORY)
    public void applyReviewedChanges(String id, ObjectNode changes) {
        ObjectNode node = mapper.valueToTree(detail(id));
        node.remove("sources");
        node.withArray("entities").forEach(relation -> ((ObjectNode)relation).remove(List.of("name", "englishName", "type")));
        Set<String> editable = Set.of("title", "author", "series", "year", "intro", "aliases");
        changes.fields().forEachRemaining(entry -> {
            if (!editable.contains(entry.getKey())) throw new IllegalStateException("Non-editable correction field");
            node.set(entry.getKey(), entry.getValue());
        });
        Work corrected = mapper.convertValue(node, Work.class);
        // Changes have already passed the complete field validator; every non-editable
        // field comes directly from the currently persisted, validated catalogue.
        saveWork(corrected, hash(corrected), false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<ImportResult> initializeIfEmpty(Supplier<Dataset> loadSeed) {
        // The same lock used by explicit imports protects the emptiness check and
        // seed load as one operation, including across multiple API instances.
        jdbc.queryForObject("SELECT id FROM catalogue_lock WHERE id=1 FOR UPDATE",Integer.class);
        Long existing=jdbc.queryForObject("SELECT (SELECT COUNT(*) FROM works) + (SELECT COUNT(*) FROM entities) + (SELECT COUNT(*) FROM sources) + (SELECT COUNT(*) FROM import_jobs) + (SELECT COUNT(*) FROM catalogue_metadata)",Long.class);
        if (Objects.requireNonNull(existing)>0) return Optional.empty();
        // Keep file parsing lazy: existing installations do not depend on the
        // bundled seed remaining present or unchanged after an administrator edit.
        return Optional.of(importDataset(loadSeed.get(),null));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ImportResult importDataset(Dataset dataset, String idempotencyKey) {
        validator.validate(dataset);
        String hash = hash(dataset);
        String key = idempotencyKey == null || idempotencyKey.isBlank() ? "sha256:" + hash : idempotencyKey;
        if (!key.matches("[A-Za-z0-9._:-]{1,128}")) throw ApiException.invalid("Invalid Idempotency-Key");
        // Serialize imports across API instances. Retry/replay decisions happen inside this transaction.
        jdbc.queryForObject("SELECT id FROM catalogue_lock WHERE id=1 FOR UPDATE", Integer.class);
        var existing = jdbc.queryForList("SELECT * FROM import_jobs WHERE idempotency_key=?", key);
        if (!existing.isEmpty()) {
            var job = existing.getFirst();
            if (!hash.equals(job.get("content_hash"))) throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "This key was used for different content");
            return result(job);
        }
        var includedIds = new HashSet<String>(); dataset.works().forEach(w -> includedIds.add(w.id()));
        for (Entity e : dataset.entities()) {
            var referenced = jdbc.queryForList("SELECT w.id,w.category FROM works w JOIN work_entities we ON w.id=we.work_id WHERE we.entity_id=?", e.id());
            for (var row : referenced) if (!includedIds.contains(row.get("id")) && !e.categories().contains(row.get("category")))
                throw ApiException.invalid("Entity change conflicts with an existing work category");
        }
        for (Work w : dataset.works()) for (Edition ed : w.editions()) {
            var owners = jdbc.queryForList("SELECT work_id FROM editions WHERE id=?", String.class, ed.id());
            if (!owners.isEmpty() && !owners.getFirst().equals(w.id())) throw ApiException.invalid("Edition ID belongs to another work");
        }
        dataset.sources().forEach(this::saveSource);
        dataset.entities().forEach(this::saveEntity);
        int created = 0, updated = 0, unchanged = 0;
        for (Work w : dataset.works()) {
            String contentHash = hash(w);
            var current = jdbc.queryForList("SELECT content_hash FROM works WHERE id=?", String.class, w.id());
            if (current.isEmpty()) { saveWork(w, contentHash, true); created++; }
            else if (current.getFirst().equals(contentHash)) { unchanged++; }
            else { saveWork(w, contentHash, false); updated++; }
        }
        if (jdbc.update("UPDATE catalogue_metadata SET data_value=? WHERE name='datasetVersion'", dataset.datasetVersion()) == 0)
            jdbc.update("INSERT INTO catalogue_metadata(name,data_value) VALUES('datasetVersion',?)", dataset.datasetVersion());
        String jobId = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO import_jobs(job_id,idempotency_key,content_hash,dataset_version,status,created_count,updated_count,unchanged_count,completed_at) VALUES(?,?,?,?,?,?,?,?,?)",
                jobId, key, hash, dataset.datasetVersion(), "completed", created, updated, unchanged, OffsetDateTime.now());
        return new ImportResult(jobId, "completed", created, updated, unchanged, dataset.datasetVersion());
    }

    public List<Map<String,Object>> imports() {
        return jdbc.query("SELECT * FROM import_jobs ORDER BY completed_at DESC,job_id DESC LIMIT 100", (rs, n) -> {
            var out = new LinkedHashMap<String,Object>();
            out.put("jobId", rs.getString("job_id")); out.put("status", rs.getString("status"));
            out.put("created", rs.getInt("created_count")); out.put("updated", rs.getInt("updated_count"));
            out.put("unchanged", rs.getInt("unchanged_count")); out.put("datasetVersion", rs.getString("dataset_version"));
            out.put("completedAt", rs.getObject("completed_at", OffsetDateTime.class).toString()); return out;
        });
    }

    private ImportResult result(Map<String,Object> job) {
        return new ImportResult((String)job.get("job_id"), (String)job.get("status"), ((Number)job.get("created_count")).intValue(),
                ((Number)job.get("updated_count")).intValue(), ((Number)job.get("unchanged_count")).intValue(), (String)job.get("dataset_version"));
    }
    private void saveSource(Source s) {
        var p = s.permissions();
        if (jdbc.update("UPDATE sources SET title=?,url=?,source_type=?,checked_at=?,metadata_allowed=?,embedding_allowed=?,llm_context_allowed=?,full_text_allowed=?,notes=? WHERE id=?",
                s.title(),s.url(),s.sourceType(),s.checkedAt(),p.metadata(),p.embedding(),p.llmContext(),p.fullText(),Objects.toString(s.notes(),""),s.id()) == 0)
            jdbc.update("INSERT INTO sources(id,title,url,source_type,checked_at,metadata_allowed,embedding_allowed,llm_context_allowed,full_text_allowed,notes) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    s.id(),s.title(),s.url(),s.sourceType(),s.checkedAt(),p.metadata(),p.embedding(),p.llmContext(),p.fullText(),Objects.toString(s.notes(),""));
    }
    private void saveEntity(Entity e) {
        if (jdbc.update("UPDATE entities SET name=?,english_name=?,entity_type=? WHERE id=?",e.name(),e.englishName(),e.type(),e.id()) == 0)
            jdbc.update("INSERT INTO entities(id,name,english_name,entity_type) VALUES(?,?,?,?)",e.id(),e.name(),e.englishName(),e.type());
        jdbc.update("DELETE FROM entity_aliases WHERE entity_id=?",e.id());
        jdbc.update("DELETE FROM entity_categories WHERE entity_id=?",e.id());
        for (String alias : e.aliases()) jdbc.update("INSERT INTO entity_aliases(entity_id,alias,alias_normalized) VALUES(?,?,?)",e.id(),alias,normalize(alias));
        for (String category : e.categories()) jdbc.update("INSERT INTO entity_categories(entity_id,category) VALUES(?,?)",e.id(),category);
    }
    private void saveWork(Work w, String contentHash, boolean create) {
        if (create) {
            jdbc.update("INSERT INTO works(id,title,chinese_title,chinese_title_status,category,author,series,sequence_number,kind,publication_year,intro,intro_status,verified_chinese,site_readable,content_hash) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    w.id(),w.title(),w.chineseTitle(),w.chineseTitleStatus(),w.category(),w.author(),w.series(),w.sequence(),w.kind(),w.year(),w.intro(),w.introStatus(),w.verifiedChinese(),w.siteReadable(),contentHash);
        } else {
            jdbc.update("UPDATE works SET title=?,chinese_title=?,chinese_title_status=?,category=?,author=?,series=?,sequence_number=?,kind=?,publication_year=?,intro=?,intro_status=?,verified_chinese=?,site_readable=?,content_hash=? WHERE id=?",
                    w.title(),w.chineseTitle(),w.chineseTitleStatus(),w.category(),w.author(),w.series(),w.sequence(),w.kind(),w.year(),w.intro(),w.introStatus(),w.verifiedChinese(),w.siteReadable(),contentHash,w.id());
            jdbc.update("DELETE FROM work_aliases WHERE work_id=?",w.id());
            jdbc.update("DELETE FROM work_sources WHERE work_id=?",w.id());
            jdbc.update("DELETE FROM work_entities WHERE work_id=?",w.id());
            jdbc.update("DELETE FROM editions WHERE work_id=?",w.id());
        }
        for (String alias : w.aliases()) jdbc.update("INSERT INTO work_aliases(work_id,alias,alias_normalized) VALUES(?,?,?)",w.id(),alias,normalize(alias));
        for (String source : w.sourceIds()) jdbc.update("INSERT INTO work_sources(work_id,source_id) VALUES(?,?)",w.id(),source);
        for (Relation r : w.entities()) {
            jdbc.update("INSERT INTO work_entities(work_id,entity_id,role,review_status) VALUES(?,?,?,?)",w.id(),r.entityId(),r.role(),r.reviewStatus());
            for (String source : r.evidenceIds()) jdbc.update("INSERT INTO relation_evidence(work_id,entity_id,source_id) VALUES(?,?,?)",w.id(),r.entityId(),source);
        }
        for (Edition e : w.editions()) {
            jdbc.update("INSERT INTO editions(id,work_id,language,title,publisher,translator,isbn,verification,access,url) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    e.id(),w.id(),e.language(),e.title(),e.publisher(),e.translator(),e.isbn(),e.verification(),e.access(),e.url());
            for (String source : e.sourceIds()) jdbc.update("INSERT INTO edition_sources(edition_id,source_id) VALUES(?,?)",e.id(),source);
        }
    }

    // Six bulk hydration queries, independent of page size. The page's base rows and
    // total count make eight SQL statements for any nonempty catalogue page.
    private List<Map<String,Object>> hydrateWorks(List<Work> rows) {
        if (rows.isEmpty()) return List.of();
        Map<String,Object> ids = Map.of("ids",rows.stream().map(Work::id).toList());
        var aliases = groupStrings("SELECT work_id,alias FROM work_aliases WHERE work_id IN (:ids) ORDER BY work_id,alias",ids,"work_id","alias");
        var sources = groupStrings("SELECT work_id,source_id FROM work_sources WHERE work_id IN (:ids) ORDER BY work_id,source_id",ids,"work_id","source_id");
        var evidence = new HashMap<RelationKey,List<String>>();
        named.query("SELECT work_id,entity_id,source_id FROM relation_evidence WHERE work_id IN (:ids) ORDER BY work_id,entity_id,source_id",ids,
                (RowCallbackHandler) rs -> evidence.computeIfAbsent(new RelationKey(rs.getString("work_id"),rs.getString("entity_id")),key -> new ArrayList<>()).add(rs.getString("source_id")));
        var editionSources = groupStrings("SELECT es.edition_id,es.source_id FROM edition_sources es JOIN editions ed ON ed.id=es.edition_id WHERE ed.work_id IN (:ids) ORDER BY es.edition_id,es.source_id",ids,"edition_id","source_id");
        var editions = new HashMap<String,List<Edition>>();
        named.query("SELECT * FROM editions WHERE work_id IN (:ids) ORDER BY work_id,language,id",ids,(RowCallbackHandler) rs -> {
            String editionId=rs.getString("id");
            Edition e=new Edition(editionId,rs.getString("language"),rs.getString("title"),rs.getString("publisher"),rs.getString("translator"),
                    rs.getString("isbn"),rs.getString("verification"),editionSources.getOrDefault(editionId,List.of()),rs.getString("access"),rs.getString("url"));
            editions.computeIfAbsent(rs.getString("work_id"),key -> new ArrayList<>()).add(e);
        });
        var relations = new HashMap<String,List<Map<String,Object>>>();
        named.query("SELECT we.work_id,we.entity_id,we.role,we.review_status,e.name,e.english_name,e.entity_type FROM work_entities we JOIN entities e ON e.id=we.entity_id WHERE we.work_id IN (:ids) ORDER BY we.work_id,we.entity_id",ids,(RowCallbackHandler) rs -> {
            String workId=rs.getString("work_id"),entityId=rs.getString("entity_id");
            var relation = new LinkedHashMap<String,Object>();
            relation.put("entityId",entityId);relation.put("role",rs.getString("role"));
            relation.put("reviewStatus",rs.getString("review_status"));
            relation.put("evidenceIds",evidence.getOrDefault(new RelationKey(workId,entityId),List.of()));
            relation.put("name",rs.getString("name"));relation.put("englishName",rs.getString("english_name"));relation.put("type",rs.getString("entity_type"));
            relations.computeIfAbsent(workId,key -> new ArrayList<>()).add(relation);
        });
        var result = new ArrayList<Map<String,Object>>(rows.size());
        for (Work row : rows) {
            Map<String,Object> view=mapper.convertValue(row,new TypeReference<LinkedHashMap<String,Object>>() {});
            view.put("aliases",aliases.getOrDefault(row.id(),List.of()));view.put("sourceIds",sources.getOrDefault(row.id(),List.of()));
            view.put("editions",editions.getOrDefault(row.id(),List.of()));view.put("entities",relations.getOrDefault(row.id(),List.of()));
            result.add(view);
        }
        return result;
    }
    private Map<String,List<String>> groupStrings(String sql,Map<String,Object> parameters,String keyColumn,String valueColumn) {
        var grouped=new HashMap<String,List<String>>();
        named.query(sql,parameters,(RowCallbackHandler) rs -> grouped.computeIfAbsent(rs.getString(keyColumn),key -> new ArrayList<>()).add(rs.getString(valueColumn)));
        return grouped;
    }
    private record RelationKey(String workId,String entityId) {}
    private Work workColumns(ResultSet rs,int row) throws SQLException {
        return new Work(rs.getString("id"),rs.getString("title"),rs.getString("chinese_title"),rs.getString("chinese_title_status"),rs.getString("category"),rs.getString("author"),
                rs.getString("series"),rs.getObject("sequence_number",Double.class),rs.getString("kind"),rs.getObject("publication_year",Integer.class),rs.getString("intro"),rs.getString("intro_status"),
                List.of(),rs.getBoolean("verified_chinese"),rs.getBoolean("site_readable"),List.of(),List.of(),List.of());
    }
    private Source sourceColumns(ResultSet rs,int row) throws SQLException {
        return new Source(rs.getString("id"),rs.getString("title"),rs.getString("url"),rs.getString("source_type"),rs.getString("checked_at"),
                new Permissions(rs.getBoolean("metadata_allowed"),rs.getBoolean("embedding_allowed"),rs.getBoolean("llm_context_allowed"),rs.getBoolean("full_text_allowed")),rs.getString("notes"));
    }
    private long count(String table) { // Callers use compile-time table names only.
        return Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM " + table,Long.class));
    }
    private static void checkQuery(String q,String category) {
        if (q != null && q.length() > 200) throw ApiException.invalid("Query exceeds 200 characters");
        if (category != null && !category.isBlank() && !DatasetValidator.CATEGORIES.contains(category)) throw ApiException.invalid("Unknown category");
    }
    private static String normalize(String value) { return Normalizer.normalize(value,Normalizer.Form.NFKC).toLowerCase(Locale.ROOT); }
    private static String like(String value) { return "%" + normalize(value).replace("!","!!").replace("%","!%").replace("_","!_") + "%"; }
    private String hash(Object value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsString(value).getBytes(StandardCharsets.UTF_8))); }
        catch (JsonProcessingException | java.security.NoSuchAlgorithmException e) { throw new IllegalStateException("Cannot hash dataset",e); }
    }
}
