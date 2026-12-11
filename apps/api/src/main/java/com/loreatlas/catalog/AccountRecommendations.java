package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** The only account-aware bridge to Python. No browser URL, cookie or account ID crosses this boundary. */
@Service
public class AccountRecommendations {
    private static final int MAX_REQUEST = 64 * 1024;
    private static final int MAX_RESPONSE = 2 * 1024 * 1024;
    private static final Set<String> STRATEGIES = Set.of("baseline", "bm25", "hybrid", "rerank", "agent");
    private final BookshelfService shelves;
    private final ObjectMapper mapper;
    private final HttpClient client;
    private final URI endpoint;
    private final Duration timeout;

    public AccountRecommendations(BookshelfService shelves, ObjectMapper mapper,
                                  @Value("${account.agent-url}") String agentUrl,
                                  @Value("${account.agent-timeout-ms:15000}") long timeoutMs) {
        this.shelves = shelves; this.mapper = mapper;
        URI origin = URI.create(agentUrl);
        if (!("http".equals(origin.getScheme()) || "https".equals(origin.getScheme())) || origin.getHost() == null
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null
                || !(origin.getRawPath() == null || origin.getRawPath().isEmpty() || "/".equals(origin.getRawPath())))
            throw new IllegalArgumentException("Configure a fixed HTTP(S) recommendation service origin");
        if (timeoutMs < 100 || timeoutMs > 30_000) throw new IllegalArgumentException("Agent timeout must be between 100 and 30000 ms");
        endpoint = origin.resolve("/v1/recommendations");
        timeout = Duration.ofMillis(timeoutMs);
        client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(Math.min(2000, timeoutMs)))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** Normalize only caller intent; persistent idempotency must not depend on a later shelf state. */
    RecommendationRequest normalize(RecommendationRequest input) {
        if (input == null) throw ApiException.invalid("A recommendation request is required");
        String query = input.query() == null ? "" : input.query().strip();
        if (query.isEmpty() || query.codePointCount(0, query.length()) > 500) throw ApiException.invalid("Query must contain 1 to 500 characters");
        if (input.category() != null && !DatasetValidator.CATEGORIES.contains(input.category())) throw ApiException.invalid("Unknown category");
        if (input.entityId() != null) BookshelfService.workId(input.entityId());
        String strategy = input.strategy() == null ? "baseline" : input.strategy();
        if (!STRATEGIES.contains(strategy)) throw ApiException.invalid("Unknown recommendation strategy");
        int limit = input.limit() == null ? 3 : input.limit();
        if (limit < 1 || limit > 5) throw ApiException.invalid("Recommendation limit must be between 1 and 5");
        var explicit = new TreeSet<String>();
        if (input.excludeWorkIds() != null) {
            if (input.excludeWorkIds().size() > 500) throw ApiException.invalid("At most 500 exclusion IDs are supported");
            for (String id : input.excludeWorkIds()) { BookshelfService.workId(id); explicit.add(id); }
        }
        return new RecommendationRequest(query, input.category(), input.entityId(), Boolean.TRUE.equals(input.chineseOnly()),
                limit, List.copyOf(explicit), !Boolean.FALSE.equals(input.excludeRead()), strategy);
    }

    Prepared prepare(String accountId, RecommendationRequest input) {
        RecommendationRequest normalized = normalize(input);
        return prepareNormalized(normalized, normalized.excludeRead() ? shelves.readIds(accountId) : List.of());
    }

    Prepared prepareNormalized(RecommendationRequest input, List<String> readIds) {
        var exclusions = new TreeSet<>(input.excludeWorkIds());
        if (input.excludeRead()) exclusions.addAll(readIds);
        if (exclusions.size() > 500) throw new ApiException(422, "EXCLUSION_CAPACITY_EXCEEDED", "Combined account and explicit exclusions exceed 500 works");
        var payload = new LinkedHashMap<String,Object>();
        payload.put("query", input.query()); payload.put("category", input.category()); payload.put("entityId", input.entityId());
        payload.put("chineseOnly", input.chineseOnly()); payload.put("limit", input.limit());
        payload.put("excludeWorkIds", List.copyOf(exclusions)); payload.put("strategy", input.strategy());
        byte[] body;
        try { body = mapper.writeValueAsBytes(payload); }
        catch (java.io.IOException e) { throw new IllegalStateException("Cannot serialize recommendation request", e); }
        if (body.length > MAX_REQUEST) throw new ApiException(413, "PAYLOAD_TOO_LARGE", "Recommendation request exceeds 64 KiB");
        return new Prepared(input, List.copyOf(exclusions), body);
    }

    public JsonNode recommend(String accountId, RecommendationRequest input) {
        Prepared prepared = prepare(accountId, input);
        byte[] body = prepared.body();
        HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(timeout)
                .header("Content-Type", "application/json").header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
        CompletableFuture<HttpResponse<byte[]>> pending = client.sendAsync(request, ignored -> new BoundedBodySubscriber(MAX_RESPONSE));
        try {
            // This deadline covers the complete response body, including a peer that stalls after headers.
            HttpResponse<byte[]> response = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() == 429 || response.statusCode() == 503)
                throw new ApiException(503, "AGENT_UNAVAILABLE", "Recommendation service is temporarily unavailable");
            if (response.statusCode() != 200) throw invalidResponse();
            String contentType = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
            if (!"application/json".equalsIgnoreCase(contentType)) throw invalidResponse();
            JsonNode result = mapper.readTree(response.body());
            verifyResult(result, prepared.request(), new HashSet<>(prepared.exclusions()), prepared.request().limit(), prepared.request().strategy());
            return result;
        } catch (TimeoutException e) {
            pending.cancel(true);
            throw new ApiException(504, "AGENT_TIMEOUT", "Recommendation service timed out; retry later");
        } catch (InterruptedException e) {
            pending.cancel(true); Thread.currentThread().interrupt();
            throw new ApiException(503, "AGENT_UNAVAILABLE", "Recommendation request was interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof java.net.http.HttpTimeoutException)
                throw new ApiException(504, "AGENT_TIMEOUT", "Recommendation service timed out; retry later");
            if (cause instanceof ResponseTooLargeException) throw invalidResponse();
            throw new ApiException(503, "AGENT_UNAVAILABLE", "Recommendation service is temporarily unavailable");
        } catch (java.io.IOException e) { throw invalidResponse(); }
    }

    void verifyResult(JsonNode result, RecommendationRequest input, Set<String> exclusions, int limit, String strategy) {
        String mode = switch (strategy) {
            case "baseline" -> "catalogue_workflow";
            case "agent" -> "adaptive_catalogue";
            default -> "hybrid_retrieval";
        };
        if (result == null || !result.isObject() || !mode.equals(result.path("mode").asText())
                || !result.path("runId").isTextual() || !result.path("query").isTextual()
                || !input.query().equals(result.path("query").textValue())
                || !result.path("constraints").isObject() || !result.path("items").isArray()
                || result.path("items").size() > limit || !result.path("steps").isArray()
                || !result.path("warnings").isArray() || !boundedInteger(result.path("elapsedMs"), 0, 60_000)
                || !boundedInteger(result.path("toolCalls"), 0, 8))
            throw invalidResponse();
        // The M1 baseline fixture remains accepted. Any advertised M4 telemetry is validated as a complete set.
        boolean telemetry = result.has("strategy") || result.has("execution") || result.has("trace");
        if (!"baseline".equals(strategy) || telemetry) verifyExecution(result, strategy);
        var seen = new HashSet<String>();
        for (JsonNode item : result.path("items")) {
            JsonNode work = item.path("work");
            String id = work.path("id").asText("");
            if (!work.isObject() || !id.matches("[a-z0-9][a-z0-9-]{0,119}") || exclusions.contains(id) || !seen.add(id)
                    || !item.path("reason").isTextual() || !references(item.path("evidenceIds"), work.path("sourceIds"))
                    || (input.category() != null && !input.category().equals(work.path("category").asText()))
                    || (Boolean.TRUE.equals(input.chineseOnly()) && !verifiedChineseEdition(work)))
                throw invalidResponse();
            if (input.entityId() != null) {
                boolean matched = false;
                for (JsonNode relation : work.path("entities")) if (input.entityId().equals(relation.path("entityId").asText())) {
                    matched = "source_checked".equals(relation.path("reviewStatus").asText())
                            && Set.of("protagonist", "major_support", "setting").contains(relation.path("role").asText())
                            && references(relation.path("evidenceIds"), work.path("sourceIds"));
                }
                if (!matched) throw invalidResponse();
            }
            if (item.hasNonNull("retrieval")) verifyRetrieval(item.path("retrieval"));
        }
    }

    private void verifyExecution(JsonNode result, String strategy) {
        if (!strategy.equals(result.path("strategy").asText())) throw invalidResponse();
        JsonNode execution = result.path("execution"), trace = result.path("trace");
        if (!execution.isObject() || !trace.isArray() || trace.size() > 32
                || !boundedInteger(execution.path("modelCalls"), 0, 3)
                || !boundedInteger(execution.path("candidateCount"), 0, 500)
                || !boundedStrings(execution.path("retrievals"), 8, 64)
                || !execution.path("vectorUsed").isBoolean() || execution.path("vectorUsed").booleanValue()
                || !Set.of("completed", "no_match", "clarification", "budget", "provider_error").contains(execution.path("stopReason").asText())
                || !Set.of("none", "feature").contains(execution.path("reranker").asText())) throw invalidResponse();
        String planner = execution.path("planner").asText();
        if ("agent".equals(strategy) ? !Set.of("policy", "llm").contains(planner) : !"fixed".equals(planner)) throw invalidResponse();
        if (!"llm".equals(planner) && execution.path("modelCalls").intValue() != 0) throw invalidResponse();
        JsonNode revision = execution.path("corpusRevision");
        if (!revision.isNull() && !(revision.isTextual() && revision.textValue().matches("[a-f0-9]{64}"))) throw invalidResponse();
        int sequence = 1;
        for (JsonNode step : trace) {
            if (!step.isObject() || !boundedInteger(step.path("sequence"), sequence, sequence)
                    || !boundedText(step.path("action"), 64) || !boundedText(step.path("detail"), 1000)
                    || !Set.of("completed", "skipped", "blocked").contains(step.path("status").asText())
                    || !boundedInteger(step.path("elapsedMs"), 0, 60_000)) throw invalidResponse();
            sequence++;
        }
    }

    private void verifyRetrieval(JsonNode retrieval) {
        if (!retrieval.isObject() || !boundedStrings(retrieval.path("channels"), 8, 64)) throw invalidResponse();
        for (String key : List.of("bm25Score", "rrfScore", "featureScore")) {
            JsonNode score = retrieval.path(key);
            if (!score.isNumber() || !Double.isFinite(score.doubleValue()) || score.doubleValue() < 0) throw invalidResponse();
        }
    }

    private static boolean boundedInteger(JsonNode node, int minimum, int maximum) {
        return node.isIntegralNumber() && node.canConvertToInt() && node.intValue() >= minimum && node.intValue() <= maximum;
    }

    private static boolean boundedText(JsonNode node, int maximum) {
        return node.isTextual() && !node.textValue().isBlank() && node.textValue().length() <= maximum;
    }

    private static boolean boundedStrings(JsonNode node, int maximum, int length) {
        if (!node.isArray() || node.size() > maximum) return false;
        for (JsonNode value : node) if (!boundedText(value, length)) return false;
        return true;
    }

    private static boolean references(JsonNode evidence, JsonNode sourceIds) {
        if (!boundedStrings(evidence, 100, 120) || evidence.isEmpty() || !boundedStrings(sourceIds, 100, 120) || sourceIds.isEmpty()) return false;
        var sources = new HashSet<String>();
        for (JsonNode source : sourceIds) if (!source.textValue().matches("[a-z0-9][a-z0-9-]{0,119}") || !sources.add(source.textValue())) return false;
        var seen = new HashSet<String>();
        for (JsonNode source : evidence) if (!sources.contains(source.textValue()) || !seen.add(source.textValue())) return false;
        return true;
    }

    private static boolean verifiedChineseEdition(JsonNode work) {
        if (!work.path("verifiedChinese").isBoolean() || !work.path("verifiedChinese").booleanValue()
                || !work.path("editions").isArray() || work.path("editions").size() > 30) return false;
        for (JsonNode edition : work.path("editions"))
            if ("zh-CN".equals(edition.path("language").asText()) && "verified".equals(edition.path("verification").asText())
                    && references(edition.path("sourceIds"), work.path("sourceIds"))) return true;
        return false;
    }

    private static ApiException invalidResponse() { return new ApiException(502, "AGENT_RESPONSE_INVALID", "Recommendation service returned an invalid response"); }

    record Prepared(RecommendationRequest request, List<String> exclusions, byte[] body) {
        @Override public String toString() { return "Prepared[private]"; }
    }

    /** Stops network consumption at a fixed byte count; never buffers an unlimited provider body. */
    private static final class BoundedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maximum;
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        BoundedBodySubscriber(int maximum) { this.maximum = maximum; }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(1); }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                if (buffer.remaining() > maximum - bytes.size()) {
                    subscription.cancel(); result.completeExceptionally(new ResponseTooLargeException()); return;
                }
                byte[] chunk = new byte[buffer.remaining()]; buffer.get(chunk); bytes.writeBytes(chunk);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { result.completeExceptionally(error); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
    }
    private static final class ResponseTooLargeException extends RuntimeException {}
}
