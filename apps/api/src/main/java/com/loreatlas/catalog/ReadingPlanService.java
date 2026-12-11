package com.loreatlas.catalog;

import static com.loreatlas.catalog.ReadingModels.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
public class ReadingPlanService {
    static final int CAPACITY = 20;
    static final int MAX_SNAPSHOT_BYTES = 256 * 1024;
    private static final String UNAVAILABLE = "路线引用的书目、主题或来源已失效，请等待目录维护后重新预览。";
    private static final List<String> WARNINGS = List.of(
            "阅读顺序按本路线说明整理，不表示唯一阅读方式或剧情年代顺序。",
            "已核实中文译本不代表站内提供小说全文。");
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final CatalogueService catalogue;
    private final BookshelfService shelves;
    private final ReadingRouteCatalogue routes;

    public ReadingPlanService(JdbcTemplate jdbc, ObjectMapper mapper, CatalogueService catalogue,
                              BookshelfService shelves, ReadingRouteCatalogue routes) {
        this.jdbc = jdbc; this.mapper = mapper; this.catalogue = catalogue; this.shelves = shelves; this.routes = routes;
    }

    public Map<String,Object> routes(String category, String entityId) {
        if (category != null && !category.isBlank() && !DatasetValidator.CATEGORIES.contains(category))
            throw ApiException.invalid("Unknown category");
        if (entityId != null && !entityId.isBlank()) BookshelfService.workId(entityId);
        var selected = routes.all().stream().filter(route -> category == null || category.isBlank() || route.category().equals(category))
                .filter(route -> entityId == null || entityId.isBlank() || route.entityIds().contains(entityId)).toList();
        Context context = context(selected);
        // A theme removed from the current catalogue must not look like a valid entity search result.
        if (entityId != null && !entityId.isBlank() && !context.entities().containsKey(entityId)) return Map.of("items", List.of(), "total", 0);
        var items = selected.stream().map(route -> summary(resolve(route, context))).toList();
        return Map.of("items", items, "total", items.size());
    }

    public RouteDetail route(String id) {
        RouteDefinition definition = routes.requireRoute(id);
        Resolved resolved = requireAvailable(resolve(definition, context(List.of(definition))));
        return bounded(new RouteDetail(definition.id(), definition.title(), definition.category(), definition.entityIds(),
                definition.summary(), definition.orderBasis(), definition.orderExplanation(), definition.steps().size(),
                true, null, resolved.revision(), resolved.steps(), resolved.sources()));
    }

    public PlanPreview preview(GuestPreviewRequest input) {
        if (input == null) throw ApiException.invalid("A reading plan request is required");
        return currentPlan(input.routeId(), input.targetWorkId(), Boolean.TRUE.equals(input.chineseOnly()), completed(input.completedWorkIds()));
    }

    public PlanPreview previewForAccount(String accountId, AccountPreviewRequest input) {
        if (input == null) throw ApiException.invalid("A reading plan request is required");
        return currentPlan(input.routeId(), input.targetWorkId(), Boolean.TRUE.equals(input.chineseOnly()), new HashSet<>(shelves.readIds(accountId)));
    }

    /** The two shared locks give READ_COMMITTED a stable catalogue and owner-shelf view during a save. */
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public SaveResult save(String accountId, SaveRequest input) {
        if (input == null || input.expectedRevision() == null || !input.expectedRevision().matches("[a-f0-9]{64}"))
            throw ApiException.invalid("A valid expectedRevision is required");
        jdbc.queryForObject("SELECT id FROM catalogue_lock WHERE id=1 FOR UPDATE", Integer.class);
        lockAccount(accountId);
        PlanPreview plan = currentPlan(input.routeId(), input.targetWorkId(), Boolean.TRUE.equals(input.chineseOnly()),
                new HashSet<>(shelves.readIds(accountId)));
        if (!plan.revision().equals(input.expectedRevision()))
            throw new ApiException(409, "READING_PLAN_STALE", "The route changed; preview the current route before saving");
        if ("blocked".equals(plan.status()))
            throw new ApiException(422, "READING_PLAN_BLOCKED", "The selected Chinese-only route contains an unverified unread edition");
        var matching = jdbc.query("""
                SELECT * FROM reading_plans WHERE account_id=? AND route_id=? AND target_work_id=?
                AND chinese_only=? AND route_revision=?
                """, this::row, accountId, plan.routeId(), plan.targetWorkId(), plan.chineseOnly(), plan.revision());
        if (!matching.isEmpty()) {
            Row row = matching.getFirst();
            return new SaveResult(false, new SavedPlan(row.id(), row.createdAt(), false, plan));
        }
        int count = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans WHERE account_id=?", Integer.class, accountId));
        if (count >= CAPACITY) throw new ApiException(422, "READING_PLAN_LIMIT", "At most 20 saved reading plans are supported");
        String snapshot = encoded(plan);
        String id = UUID.randomUUID().toString();
        OffsetDateTime createdAt = OffsetDateTime.now();
        jdbc.update("""
                INSERT INTO reading_plans(id,account_id,route_id,target_work_id,chinese_only,route_revision,snapshot_json,created_at)
                VALUES(?,?,?,?,?,?,?,?)
                """, id, accountId, plan.routeId(), plan.targetWorkId(), plan.chineseOnly(), plan.revision(), snapshot, createdAt);
        return new SaveResult(true, new SavedPlan(id, createdAt, false, plan));
    }

    public Map<String,Object> list(String accountId) {
        var rows = jdbc.query("SELECT * FROM reading_plans WHERE account_id=? ORDER BY created_at DESC,id LIMIT 20", this::row, accountId);
        var reads = new HashSet<>(shelves.readIds(accountId));
        Context context = context(definitionsFor(rows));
        var items = rows.stream().map(row -> saved(row, reads, context)).toList();
        return Map.of("items", items, "total", items.size());
    }

    public SavedPlan owned(String accountId, String id) {
        Row row = ownedRow(accountId, id);
        return saved(row, new HashSet<>(shelves.readIds(accountId)), context(definitionsFor(List.of(row))));
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void delete(String accountId, String id) {
        planId(id); lockAccount(accountId);
        if (jdbc.update("DELETE FROM reading_plans WHERE account_id=? AND id=?", accountId, id) == 0) throw notFound();
    }

    private PlanPreview currentPlan(String id, String targetId, boolean chineseOnly, Set<String> readIds) {
        RouteDefinition definition = routes.requireRoute(id);
        if (targetId != null) BookshelfService.workId(targetId);
        Resolved resolved = requireAvailable(resolve(definition, context(List.of(definition))));
        String target = targetId == null ? definition.steps().getLast().workId() : targetId;
        int targetIndex = -1;
        for (int i=0; i<resolved.steps().size(); i++) if (target.equals(resolved.steps().get(i).work().get("id"))) targetIndex = i;
        if (targetIndex < 0) throw ApiException.invalid("The target must be a work in this route");
        var selected = resolved.steps().subList(0, targetIndex + 1).stream()
                .map(step -> new PlanStep(step.position(), step.work(), step.reason(), step.evidenceIds(), "pending")).toList();
        return bounded(progress(new PlanPreview(definition.id(), definition.title(), definition.category(), definition.orderBasis(),
                definition.orderExplanation(), resolved.revision(), target, chineseOnly, "ready", selected, resolved.sources(),
                null, 0, selected.size(), List.of(), WARNINGS), readIds));
    }

    private SavedPlan saved(Row row, Set<String> reads, Context context) {
        RouteDefinition definition = routes.find(row.snapshot().routeId());
        Resolved current = definition == null ? null : resolve(definition, context);
        boolean stale = current == null || current.unavailableReason() != null || !row.snapshot().revision().equals(current.revision());
        return new SavedPlan(row.id(), row.createdAt(), stale, progress(row.snapshot(), reads));
    }

    private PlanPreview progress(PlanPreview original, Set<String> reads) {
        var blockers = new ArrayList<Blocker>();
        int complete = 0;
        String firstUnread = null;
        for (PlanStep step : original.steps()) {
            String id = (String)step.work().get("id");
            if (reads.contains(id)) complete++;
            else {
                if (firstUnread == null) firstUnread = id;
                if (original.chineseOnly() && !Boolean.TRUE.equals(step.work().get("verifiedChinese")))
                    blockers.add(new Blocker(id, "CHINESE_EDITION_UNVERIFIED", "本步骤尚无已核实中文译本，未从路线中删除。"));
            }
        }
        String status = !blockers.isEmpty() ? "blocked" : complete == original.steps().size() ? "completed" : "ready";
        String next = "ready".equals(status) ? firstUnread : null;
        var steps = original.steps().stream().map(step -> {
            String id = (String)step.work().get("id");
            String state = reads.contains(id) ? "read"
                    : original.chineseOnly() && !Boolean.TRUE.equals(step.work().get("verifiedChinese")) ? "unavailable_zh"
                    : id.equals(next) ? "next" : "pending";
            return new PlanStep(step.position(), step.work(), step.reason(), step.evidenceIds(), state);
        }).toList();
        return new PlanPreview(original.routeId(), original.routeTitle(), original.category(), original.orderBasis(), original.orderExplanation(),
                original.revision(), original.targetWorkId(), original.chineseOnly(), status, steps, original.sources(), next, complete,
                steps.size(), List.copyOf(blockers), original.warnings());
    }

    private Collection<RouteDefinition> definitionsFor(List<Row> rows) {
        var ids = new TreeSet<String>(); rows.forEach(row -> ids.add(row.snapshot().routeId()));
        return ids.stream().map(routes::find).filter(Objects::nonNull).toList();
    }

    private Context context(Collection<RouteDefinition> definitions) {
        var workIds = new TreeSet<String>(); var entityIds = new TreeSet<String>(); var sourceIds = new TreeSet<String>();
        for (RouteDefinition route : definitions) {
            route.steps().forEach(step -> workIds.add(step.workId())); entityIds.addAll(route.entityIds()); sourceIds.addAll(route.sourceIds());
        }
        var works = catalogue.byIds(workIds);
        for (var work : works.values()) {
            sourceIds.addAll(strings(work.get("sourceIds")));
            for (var relation : objects(work.get("entities"))) entityIds.add((String)relation.get("entityId"));
        }
        return new Context(works, catalogue.entitiesByIds(entityIds), catalogue.sourcesByIds(sourceIds));
    }

    private Resolved resolve(RouteDefinition definition, Context context) {
        var selectedWorks = new TreeMap<String,Map<String,Object>>();
        var selectedEntities = new TreeMap<String,Models.Entity>();
        var selectedSources = new TreeMap<String,Models.Source>();
        var neededEntities = new TreeSet<>(definition.entityIds());
        var neededSources = new TreeSet<>(definition.sourceIds());
        var steps = new ArrayList<RouteStep>();
        int position = 0;
        for (RouteStepDefinition step : definition.steps()) {
            var work = context.works().get(step.workId());
            if (work == null || !definition.category().equals(work.get("category"))
                    || !strings(work.get("sourceIds")).containsAll(step.evidenceIds())) return unavailable(definition);
            selectedWorks.put(step.workId(), work); neededSources.addAll(strings(work.get("sourceIds")));
            for (var relation : objects(work.get("entities"))) neededEntities.add((String)relation.get("entityId"));
            steps.add(new RouteStep(++position, work, step.reason(), step.evidenceIds()));
        }
        for (String id : neededEntities) {
            Models.Entity entity = context.entities().get(id);
            if (entity == null || !entity.categories().contains(definition.category())) return unavailable(definition);
            selectedEntities.put(id, entity);
        }
        for (String id : neededSources) {
            Models.Source source = context.sources().get(id);
            if (source == null || source.permissions() == null || !source.permissions().metadata()) return unavailable(definition);
            selectedSources.put(id, source);
        }
        JsonNode content = canonical(mapper.valueToTree(Map.of("route", definition, "works", selectedWorks.values(),
                "entities", selectedEntities.values(), "sources", selectedSources.values())));
        byte[] bytes = bytes(content);
        if (bytes.length > MAX_SNAPSHOT_BYTES) return new Resolved(definition, null, List.of(), List.of(), "路线引用的元数据超过256KiB容量，请维护者缩小路线范围。");
        String revision = digest(bytes);
        return new Resolved(definition, revision, List.copyOf(steps), List.copyOf(selectedSources.values()), null);
    }

    private RouteSummary summary(Resolved resolved) {
        RouteDefinition route = resolved.definition();
        return new RouteSummary(route.id(), route.title(), route.category(), route.entityIds(), route.summary(), route.orderBasis(),
                route.orderExplanation(), route.steps().size(), resolved.unavailableReason() == null, resolved.unavailableReason(), resolved.revision());
    }
    private static Resolved unavailable(RouteDefinition route) { return new Resolved(route, null, List.of(), List.of(), UNAVAILABLE); }
    private static Resolved requireAvailable(Resolved route) {
        if (route.unavailableReason() != null) throw new ApiException(409, "ROUTE_UNAVAILABLE", route.unavailableReason());
        return route;
    }
    private Row ownedRow(String accountId, String id) {
        planId(id);
        var rows = jdbc.query("SELECT * FROM reading_plans WHERE account_id=? AND id=?", this::row, accountId, id);
        if (rows.isEmpty()) throw notFound();
        return rows.getFirst();
    }
    private Row row(java.sql.ResultSet rs, int rowNumber) throws java.sql.SQLException {
        try {
            return new Row(rs.getString("id"), rs.getObject("created_at", OffsetDateTime.class), mapper.readValue(rs.getString("snapshot_json"), PlanPreview.class));
        } catch (JsonProcessingException e) { throw new IllegalStateException("Cannot read stored reading plan", e); }
    }
    private void lockAccount(String id) {
        if (jdbc.queryForList("SELECT id FROM accounts WHERE id=? FOR UPDATE", String.class, id).isEmpty())
            throw new ApiException(401, "AUTH_REQUIRED", "Sign in to use saved reading plans");
    }
    private static Set<String> completed(List<String> values) {
        if (values == null) return Set.of();
        if (values.size() > 500) throw ApiException.invalid("At most 500 completed work IDs are supported");
        var result = new HashSet<String>();
        for (String value : values) { BookshelfService.workId(value); result.add(value); }
        return result;
    }
    private static void planId(String value) {
        if (value == null || !value.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")) throw notFound();
    }
    private static ApiException notFound() { return new ApiException(404, "READING_PLAN_NOT_FOUND", "Saved reading plan not found"); }
    private <T> T bounded(T value) { encoded(value); return value; }
    private String encoded(Object value) {
        byte[] bytes = bytes(value);
        if (bytes.length > MAX_SNAPSHOT_BYTES) throw new ApiException(413, "READING_PLAN_CAPACITY_EXCEEDED", "Reading plan metadata exceeds 256 KiB");
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }
    private byte[] bytes(Object value) {
        try { return mapper.writeValueAsBytes(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Cannot serialize reading metadata", e); }
    }
    private static String digest(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    private JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            ObjectNode result = mapper.createObjectNode();
            var keys = new TreeSet<String>(); node.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) result.set(key, canonical(node.get(key)));
            return result;
        }
        if (node.isArray()) {
            var result = mapper.createArrayNode(); node.forEach(value -> result.add(canonical(value))); return result;
        }
        return node;
    }
    @SuppressWarnings("unchecked") private static List<String> strings(Object value) { return (List<String>)value; }
    @SuppressWarnings("unchecked") private static List<Map<String,Object>> objects(Object value) { return (List<Map<String,Object>>)value; }
    private record Context(Map<String,Map<String,Object>> works, Map<String,Models.Entity> entities, Map<String,Models.Source> sources) {}
    private record Resolved(RouteDefinition definition, String revision, List<RouteStep> steps, List<Models.Source> sources, String unavailableReason) {}
    private record Row(String id, OffsetDateTime createdAt, PlanPreview snapshot) {}
}
