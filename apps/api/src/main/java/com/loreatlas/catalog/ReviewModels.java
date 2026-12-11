package com.loreatlas.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import static com.loreatlas.catalog.Models.Source;

public final class ReviewModels {
    private ReviewModels() {}
    public record EvidenceInput(String sourceId, String locator, String note) {}
    public record Submission(String workId, String baseRevision, JsonNode changes, String reason, List<EvidenceInput> evidence) {}
    public record Decision(String decision, String note) {}
    public record Evidence(Source source, String locator, String note) {}
    public record Context(String workId, String baseRevision, JsonNode values, List<Source> sources) {}
    public record Correction(String id, String workId, String workTitle, String baseRevision,
                             JsonNode previousValues, JsonNode changes, String reason, List<Evidence> evidence,
                             String status, String reviewNote, String createdAt, String reviewedAt) {}
    public record PublicChange(String id, String workId, JsonNode previousValues, JsonNode changes,
                               List<Evidence> evidence, String reviewedAt) {}
}
