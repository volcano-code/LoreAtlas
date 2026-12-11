package com.loreatlas.catalog;

import java.util.List;

public final class Models {
    private Models() {}
    public record Permissions(boolean metadata, boolean embedding, boolean llmContext, boolean fullText) {}
    public record Source(String id, String title, String url, String sourceType, String checkedAt,
                         Permissions permissions, String notes) {}
    public record Entity(String id, String name, String englishName, String type,
                         List<String> aliases, List<String> categories) {}
    public record Relation(String entityId, String role, List<String> evidenceIds, String reviewStatus) {}
    public record Edition(String id, String language, String title, String publisher, String translator,
                          String isbn, String verification, List<String> sourceIds, String access, String url) {}
    public record Work(String id, String title, String chineseTitle, String chineseTitleStatus,
                       String category, String author, String series, Double sequence, String kind,
                       Integer year, String intro, String introStatus, List<String> aliases,
                       boolean verifiedChinese, boolean siteReadable, List<String> sourceIds,
                       List<Relation> entities, List<Edition> editions) {}
    public record Dataset(int schemaVersion, String datasetVersion, List<Source> sources,
                          List<Entity> entities, List<Work> works) {}
    public record ImportResult(String jobId, String status, int created, int updated, int unchanged,
                               String datasetVersion) {}
}
