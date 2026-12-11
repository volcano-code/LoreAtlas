package com.loreatlas.catalog;

import static com.loreatlas.catalog.RecommendationRunModels.*;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ArrayNode;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** A strict, bounded NDJSON transport. Only actual Agent trace frames are persisted. */
@Component
public class RecommendationStreamClient {
    static final int MAX_STREAM=3*1024*1024, MAX_LINE=2*1024*1024;
    private static final Map<String,String> REMOTE_ERRORS=Map.of(
            "CATALOGUE_UNAVAILABLE","The catalogue could not be read; retry later",
            "WORKFLOW_TIMEOUT","The recommendation workflow exceeded its deadline",
            "TOOL_BUDGET_EXCEEDED","The recommendation workflow exhausted its tool budget",
            "WORKFLOW_FAILED","The recommendation workflow failed",
            "RESULT_TOO_LARGE","The recommendation result exceeded its size limit");
    private final ObjectMapper mapper;
    private final AccountRecommendations bridge;
    private final HttpClient client;
    private final URI endpoint;
    private final long timeoutMs;
    public RecommendationStreamClient(ObjectMapper mapper,AccountRecommendations bridge,
                                      @Value("${account.agent-url}") String origin,
                                      @Value("${account.agent-timeout-ms:15000}") long timeoutMs) {
        this.mapper=mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.bridge=bridge;
        URI uri=URI.create(origin);
        if(!Set.of("http","https").contains(uri.getScheme()) || uri.getHost()==null || uri.getRawUserInfo()!=null
                || uri.getRawQuery()!=null || uri.getRawFragment()!=null || !(uri.getRawPath()==null || uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath())))
            throw new IllegalArgumentException("Configure a fixed Agent HTTP(S) origin");
        if(timeoutMs<100 || timeoutMs>30_000) throw new IllegalArgumentException("Agent timeout must be between 100 and 30000 ms");
        this.timeoutMs=timeoutMs; endpoint=uri.resolve("/v1/recommendations/stream");
        client=HttpClient.newBuilder().connectTimeout(Duration.ofMillis(Math.min(2000,timeoutMs)))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    JsonNode execute(Claim claim,Consumer<JsonNode> onTrace,BooleanSupplier stillRunning) throws InterruptedException {
        HttpRequest request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type","application/json").header("Accept","application/x-ndjson")
                .POST(HttpRequest.BodyPublishers.ofString(claim.payload(),StandardCharsets.UTF_8)).build();
        AtomicReference<Frames> subscriber=new AtomicReference<>();
        CompletableFuture<HttpResponse<JsonNode>> pending=client.sendAsync(request,info->{
            Frames frames=new Frames(claim,onTrace,info.statusCode(),info.headers().firstValue("Content-Type").orElse(""));
            subscriber.set(frames); return frames;
        });
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        try {
            for(;;) {
                if(!stillRunning.getAsBoolean()) throw new CancellationException("Run is no longer active");
                long left=deadline-System.nanoTime();
                if(left<=0) throw new ApiException(504,"AGENT_TIMEOUT","Recommendation service timed out; create a new run to retry");
                try { return pending.get(Math.min(TimeUnit.NANOSECONDS.toMillis(left)+1,100),TimeUnit.MILLISECONDS).body(); }
                catch(TimeoutException ignored) { /* Recheck durable cancellation and total-body deadline. */ }
            }
        } catch(ExecutionException e) {
            Throwable cause=e.getCause();
            while(cause instanceof CompletionException && cause.getCause()!=null) cause=cause.getCause();
            if(cause instanceof ApiException api) throw api;
            if(cause instanceof java.net.http.HttpTimeoutException)
                throw new ApiException(504,"AGENT_TIMEOUT","Recommendation service timed out; create a new run to retry");
            if(cause instanceof CancellationException cancelled) throw cancelled;
            throw new ApiException(503,"AGENT_UNAVAILABLE","Recommendation service is temporarily unavailable");
        } finally {
            if(!pending.isDone()) pending.cancel(true);
            Frames frames=subscriber.get(); if(frames!=null) frames.cancel();
        }
    }
    @PreDestroy void close() { client.shutdownNow(); }

    private final class Frames implements HttpResponse.BodySubscriber<JsonNode> {
        private final Claim claim;
        private final Consumer<JsonNode> onTrace;
        private final CompletableFuture<JsonNode> result=new CompletableFuture<>();
        private final ByteArrayOutputStream line=new ByteArrayOutputStream();
        private final ArrayNode traces=mapper.createArrayNode();
        private final ApiException rejected;
        private volatile Flow.Subscription subscription;
        private int total;
        private JsonNode terminal;
        private ApiException remoteError;
        private boolean terminalSeen;
        Frames(Claim claim,Consumer<JsonNode> onTrace,int status,String type) {
            this.claim=claim; this.onTrace=onTrace;
            rejected=status==429 || status==503?new ApiException(503,"AGENT_UNAVAILABLE","Recommendation service is temporarily unavailable")
                    :status!=200 || !"application/x-ndjson".equalsIgnoreCase(type.split(";",2)[0].strip())?invalid():null;
        }
        @Override public CompletionStage<JsonNode> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription value) {
            subscription=value;
            if(rejected!=null) { value.cancel(); result.completeExceptionally(rejected); }
            else value.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            if(result.isDone()) { cancel(); return; }
            try {
                for(ByteBuffer buffer:buffers) {
                    if(buffer.remaining()>MAX_STREAM-total) throw invalid();
                    total+=buffer.remaining();
                    while(buffer.hasRemaining()) {
                        byte value=buffer.get();
                        if(value=='\n') { frame(line.toByteArray()); line.reset(); }
                        else { if(line.size()>=MAX_LINE) throw invalid(); line.write(value); }
                    }
                }
                subscription.request(1);
            } catch(RuntimeException e) { cancel(); result.completeExceptionally(e instanceof ApiException || e instanceof CancellationException?e:invalid()); }
        }
        private void frame(byte[] bytes) {
            if(bytes.length==0 || terminalSeen) throw invalid();
            JsonNode value;
            try { value=mapper.readTree(bytes); } catch(java.io.IOException e) { throw invalid(); }
            if(value==null || !value.isObject() || !value.path("type").isTextual()) throw invalid();
            switch(value.path("type").textValue()) {
                case "trace" -> {
                    if(bytes.length>8*1024 || !keys(value,Set.of("type","trace")) || traces.size()>=32) throw invalid();
                    JsonNode trace=value.get("trace");
                    if(!keys(trace,Set.of("sequence","action","status","detail","elapsedMs"))
                            || !integer(trace.path("sequence"),traces.size()+1,traces.size()+1)
                            || !text(trace.path("action"),64) || !text(trace.path("detail"),1000)
                            || !Set.of("completed","skipped","blocked").contains(trace.path("status").asText())
                            || !integer(trace.path("elapsedMs"),0,60000)) throw invalid();
                    onTrace.accept(trace); traces.add(trace.deepCopy());
                }
                case "result" -> {
                    if(!keys(value,Set.of("type","result"))) throw invalid();
                    JsonNode response=value.get("result");
                    bridge.verifyResult(response,claim.request(),new HashSet<>(claim.exclusions()),claim.request().limit(),claim.request().strategy());
                    if(!claim.request().query().equals(response.path("query").asText()) || !response.path("trace").equals(traces)
                            || !response.path("execution").isObject()) throw invalid();
                    if(claim.request().entityId()!=null) for(JsonNode item:response.path("items")) {
                        boolean related=false;
                        for(JsonNode relation:item.path("work").path("entities")) if(claim.request().entityId().equals(relation.path("entityId").asText())) related=true;
                        if(!related) throw invalid();
                    }
                    terminal=response; terminalSeen=true;
                }
                case "error" -> {
                    if(bytes.length>2048 || !keys(value,Set.of("type","error")) || !keys(value.get("error"),Set.of("code","message"))) throw invalid();
                    String code=value.path("error").path("code").asText("");
                    if(!REMOTE_ERRORS.containsKey(code) || !text(value.path("error").path("message"),300)) throw invalid();
                    // The peer's text is not persisted: use our fixed non-sensitive message for the allowed code.
                    remoteError=new ApiException(502,code,REMOTE_ERRORS.get(code)); terminalSeen=true;
                }
                default -> throw invalid();
            }
        }
        @Override public void onError(Throwable error) { result.completeExceptionally(error); }
        @Override public void onComplete() {
            if(line.size()!=0 || !terminalSeen) result.completeExceptionally(invalid());
            else if(remoteError!=null) result.completeExceptionally(remoteError);
            else result.complete(terminal);
        }
        void cancel() { Flow.Subscription current=subscription; if(current!=null) current.cancel(); }
    }
    private static boolean keys(JsonNode value,Set<String> keys) {
        if(value==null || !value.isObject() || value.size()!=keys.size()) return false;
        for(String key:keys) if(!value.has(key)) return false; return true;
    }
    private static boolean text(JsonNode value,int maximum) { return value.isTextual() && !value.textValue().isBlank() && value.textValue().length()<=maximum; }
    private static boolean integer(JsonNode value,int min,int max) { return value.isIntegralNumber() && value.canConvertToInt() && value.intValue()>=min && value.intValue()<=max; }
    private static ApiException invalid() { return new ApiException(502,"AGENT_RESPONSE_INVALID","Recommendation service returned an invalid execution stream"); }
}
