package com.loreatlas.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.List;

public final class RecommendationRunModels {
    private RecommendationRunModels() {}
    public record RunError(String code, String message) {}
    public record Summary(String id, String status, String query, String strategy,
                          OffsetDateTime createdAt, OffsetDateTime startedAt, OffsetDateTime finishedAt,
                          int lastSequence, RunError error) {}
    public record Detail(String id, String status, String query, String strategy,
                         OffsetDateTime createdAt, OffsetDateTime startedAt, OffsetDateTime finishedAt,
                         int lastSequence, RunError error, AccountModels.RecommendationRequest request,
                         List<String> effectiveExcludeWorkIds, JsonNode result) {}
    public record Created(Detail run, boolean created) {}
    public record Event(int sequence, String type, OffsetDateTime createdAt, JsonNode data) {}
    public record Events(String runId, List<Event> items, int lastSequence, String status) {}
    record Claim(String id, String workerId, OffsetDateTime deadline, AccountModels.RecommendationRequest request,
                 List<String> exclusions, String payload) {
        @Override public String toString() { return "Claim[private]"; }
    }
}
