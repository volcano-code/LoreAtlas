package com.loreatlas.catalog;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** M5 public DTOs. Account ownership is always supplied by the session, never a request DTO. */
public final class ReadingModels {
    private ReadingModels() {}

    public record RouteFile(int schemaVersion, String datasetVersion, List<RouteDefinition> routes) {}
    public record RouteDefinition(String id, String title, String category, List<String> entityIds,
                                  String summary, String orderBasis, String orderExplanation,
                                  List<String> sourceIds, List<RouteStepDefinition> steps) {}
    public record RouteStepDefinition(String workId, String reason, List<String> evidenceIds) {}
    public record RouteSummary(String id, String title, String category, List<String> entityIds,
                               String summary, String orderBasis, String orderExplanation, int stepCount,
                               boolean available, String unavailableReason, String revision) {}
    public record RouteStep(int position, Map<String,Object> work, String reason, List<String> evidenceIds) {}
    public record RouteDetail(String id, String title, String category, List<String> entityIds,
                              String summary, String orderBasis, String orderExplanation, int stepCount,
                              boolean available, String unavailableReason, String revision,
                              List<RouteStep> steps, List<Models.Source> sources) {}

    public record GuestPreviewRequest(String routeId, String targetWorkId, Boolean chineseOnly,
                                      List<String> completedWorkIds) {}
    public record AccountPreviewRequest(String routeId, String targetWorkId, Boolean chineseOnly) {}
    public record SaveRequest(String routeId, String targetWorkId, Boolean chineseOnly, String expectedRevision) {}
    public record PlanStep(int position, Map<String,Object> work, String reason, List<String> evidenceIds, String state) {}
    public record Blocker(String workId, String code, String message) {}
    public record PlanPreview(String routeId, String routeTitle, String category, String orderBasis,
                              String orderExplanation, String revision, String targetWorkId, boolean chineseOnly,
                              String status, List<PlanStep> steps, List<Models.Source> sources,
                              String nextWorkId, int completedCount, int totalSteps,
                              List<Blocker> blockers, List<String> warnings) {}
    public record SavedPlan(String id, OffsetDateTime createdAt, boolean stale, PlanPreview plan) {}
    public record SaveResult(boolean created, SavedPlan plan) {}
}
