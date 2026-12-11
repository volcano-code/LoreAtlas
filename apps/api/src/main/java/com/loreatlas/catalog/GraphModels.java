package com.loreatlas.catalog;

import java.util.List;

/** A source-preserving bibliographic projection, not inferred lore relationships. */
public final class GraphModels {
    private GraphModels() {}

    public record Node(String id, String recordId, String kind, String name, String englishName,
                       String category, List<String> categories, String chineseTitleStatus,
                       Boolean verifiedChinese) {}
    public record Edge(String id, String source, String target, String role,
                       List<String> evidenceIds, String reviewStatus) {}
    public record Counts(int works, int entities, int relations) {}
    public record Limits(int maxWorks, int maxEntities, int maxEdges) {}
    public record Graph(int schemaVersion, String kind, String rootEntityId, String category,
                        int depth, int limit, String revision, boolean truncated, Counts counts,
                        Limits limits, List<Node> nodes, List<Edge> edges, List<Models.Source> sources) {}
}
