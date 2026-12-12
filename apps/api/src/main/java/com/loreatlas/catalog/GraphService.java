package com.loreatlas.catalog;

import static com.loreatlas.catalog.GraphModels.*;
import static com.loreatlas.catalog.Models.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.stereotype.Service;

@Service
public class GraphService {
    static final int MAX_ENTITIES = 80;
    static final int MAX_EDGES = 200;
    private static final Permissions METADATA_ONLY = new Permissions(true, false, false, false);
    private static final Set<String> CATEGORIES = Set.of("fantasy", "aos", "30k", "40k");
    private static final Set<String> ROLES = Set.of("protagonist", "major_support", "setting");
    private final CatalogueService catalogue;
    private final ObjectMapper mapper;

    public GraphService(CatalogueService catalogue, ObjectMapper mapper) {
        this.catalogue = catalogue;
        this.mapper = mapper;
    }

    public Graph graph(String rootId, String requestedCategory, int depth, int limit) {
        if (rootId == null || !rootId.matches("[a-z0-9][a-z0-9-]{0,119}"))
            throw ApiException.invalid("A valid entity ID is required");
        String category = requestedCategory == null || requestedCategory.isEmpty() ? null : requestedCategory;
        if (category != null && !CATEGORIES.contains(category)) throw ApiException.invalid("Invalid category");
        if (depth < 1 || depth > 2) throw ApiException.invalid("Graph depth must be 1 or 2");
        if (limit < 1 || limit > 40) throw ApiException.invalid("Graph work limit must be between 1 and 40");

        // Cross-bean invocation retains CatalogueService's existing REPEATABLE_READ
        // transaction and complete-corpus capacity checks. Everything below is pure
        // projection of this one immutable view; there are no follow-up DB reads.
        JsonNode snapshot = catalogue.snapshot();
        Map<String, Entity> entities = new HashMap<>();
        for (JsonNode value : snapshot.path("entities")) {
            Entity entity = mapper.convertValue(value, Entity.class);
            entities.put(entity.id(), entity);
        }
        Entity root = entities.get(rootId);
        if (root == null) throw new ApiException(404, "ENTITY_NOT_FOUND", "Entity not found");
        if (category != null && !root.categories().contains(category))
            throw new ApiException(400, "ENTITY_CATEGORY_MISMATCH", "Entity does not belong to this category");

        Map<String, Source> availableSources = new HashMap<>();
        for (JsonNode value : snapshot.path("sources")) {
            Source source = mapper.convertValue(value, Source.class);
            availableSources.put(source.id(), source);
        }
        var eligibleWorks = new ArrayList<JsonNode>();
        for (JsonNode work : snapshot.path("works")) {
            if (category != null && !category.equals(work.path("category").asText())) continue;
            if (relations(work).stream().anyMatch(relation -> rootId.equals(relation.path("entityId").asText())))
                eligibleWorks.add(work);
        }
        eligibleWorks.sort(Comparator.comparing(work -> work.path("id").asText()));
        boolean truncated = eligibleWorks.size() > limit;
        List<JsonNode> works = eligibleWorks.subList(0, Math.min(limit, eligibleWorks.size()));
        Map<String, Node> nodes = new TreeMap<>();
        Map<String, Edge> edges = new TreeMap<>();
        nodes.put("entity:" + rootId, entityNode(root));
        var includedEntityIds = new HashSet<String>();
        includedEntityIds.add(rootId);

        // Retain every selected work's root connection before expanding any of the
        // secondary entities. A busy early work cannot hide later root connections.
        for (JsonNode work : works) {
            nodes.put("work:" + work.path("id").asText(), workNode(work));
            List<JsonNode> rootRelations = relations(work).stream()
                    .filter(relation -> rootId.equals(relation.path("entityId").asText())).toList();
            if (rootRelations.size() != 1) throw unavailable();
            Edge edge = edge(work, rootRelations.getFirst(), entities, availableSources);
            edges.put(edge.id(), edge);
        }
        if (depth == 2) {
            for (JsonNode work : works) {
                List<JsonNode> secondary = relations(work).stream()
                        .filter(relation -> !rootId.equals(relation.path("entityId").asText()))
                        .sorted(Comparator.comparing(relation -> relation.path("entityId").asText())).toList();
                for (JsonNode relation : secondary) {
                    Edge edge = edge(work, relation, entities, availableSources);
                    String entityId = relation.path("entityId").asText();
                    if (edges.size() == MAX_EDGES
                            || (!includedEntityIds.contains(entityId) && includedEntityIds.size() == MAX_ENTITIES)) {
                        truncated = true;
                        continue;
                    }
                    includedEntityIds.add(entityId);
                    nodes.put("entity:" + entityId, entityNode(entities.get(entityId)));
                    if (edges.putIfAbsent(edge.id(), edge) != null) throw unavailable();
                }
            }
        }
        var evidenceIds = new TreeSet<String>();
        edges.values().forEach(edge -> evidenceIds.addAll(edge.evidenceIds()));
        List<Source> sources = evidenceIds.stream().map(availableSources::get).toList();
        return new Graph(1, "bibliographic", rootId, category, depth, limit,
                snapshot.path("revision").asText(), truncated,
                new Counts(works.size(), includedEntityIds.size(), edges.size()),
                new Limits(limit, MAX_ENTITIES, MAX_EDGES), List.copyOf(nodes.values()),
                List.copyOf(edges.values()), sources);
    }

    private Edge edge(JsonNode work, JsonNode relation, Map<String, Entity> entities,
                      Map<String, Source> sources) {
        String workId = work.path("id").asText();
        String entityId = relation.path("entityId").asText();
        String category = work.path("category").asText();
        Entity entity = entities.get(entityId);
        if (entity == null || !entity.categories().contains(category) || !CATEGORIES.contains(category)
                || !ROLES.contains(relation.path("role").asText())
                || !"source_checked".equals(relation.path("reviewStatus").asText())) throw unavailable();
        Set<String> workSources = new HashSet<>();
        work.path("sourceIds").forEach(id -> workSources.add(id.asText()));
        Set<String> evidence = new TreeSet<>();
        if (!relation.path("evidenceIds").isArray() || relation.path("evidenceIds").isEmpty()) throw unavailable();
        for (JsonNode id : relation.path("evidenceIds")) {
            Source source = sources.get(id.asText());
            if (!id.isTextual() || !workSources.contains(id.asText()) || source == null
                    || !METADATA_ONLY.equals(source.permissions())
                    || !safeSourceUrl(source.url()) || !evidence.add(id.asText())) throw unavailable();
        }
        return new Edge("relation:" + workId + ":" + entityId, "entity:" + entityId, "work:" + workId,
                relation.path("role").asText(), List.copyOf(evidence), "source_checked");
    }

    private static boolean safeSourceUrl(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                    && (uri.getPort() == -1 || uri.getPort() == 443);
        } catch (IllegalArgumentException | NullPointerException e) {
            return false;
        }
    }

    private static List<JsonNode> relations(JsonNode work) {
        if (!work.path("entities").isArray()) throw unavailable();
        var result = new ArrayList<JsonNode>();
        work.path("entities").forEach(result::add);
        return result;
    }

    private static Node entityNode(Entity entity) {
        if (!Set.of("character", "faction").contains(entity.type())) throw unavailable();
        return new Node("entity:" + entity.id(), entity.id(), entity.type(), entity.name(), entity.englishName(),
                null, entity.categories(), null, null);
    }

    private static Node workNode(JsonNode work) {
        String title = work.path("title").asText();
        String chinese = work.path("chineseTitle").isTextual() ? work.path("chineseTitle").asText() : null;
        String category = work.path("category").asText();
        return new Node("work:" + work.path("id").asText(), work.path("id").asText(), "work",
                chinese == null || chinese.isBlank() ? title : chinese, title, category, List.of(category),
                work.path("chineseTitleStatus").asText(), work.path("verifiedChinese").asBoolean());
    }

    private static ApiException unavailable() {
        return new ApiException(409, "GRAPH_UNAVAILABLE", "Graph evidence is unavailable or inconsistent");
    }
}
