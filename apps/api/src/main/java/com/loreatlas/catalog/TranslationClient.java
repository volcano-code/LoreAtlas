package com.loreatlas.catalog;

import static com.loreatlas.catalog.BudgetService.*;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The browser never supplies a URL, model, credential, text or per-call budget. */
@Component
public class TranslationClient {
    record Part(String id,String text) {
        @Override public String toString(){ return id; }
    }
    record Term(String original,String translation) {
        @Override public String toString(){return "[term]";}
    }
    record Batch(String requestId,String model,List<Part> segments,List<Term> terms,String context,int maxTokens) {
        @Override public String toString(){return requestId;}
    }
    enum Outcome { OK, INVALID, NOT_SENT, UNKNOWN }
    record Reply(Outcome outcome,Usage usage,Map<String,String> targets) {
        @Override public String toString(){return outcome.name();}
    }
    private static final ObjectMapper JSON=new ObjectMapper()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION.mappedFeature())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final String model,secret;
    private final URI uri;
    private final HttpClient client;
    public TranslationClient(@Value("${LOREATLAS_TRANSLATION_URL:}") String base,
            @Value("${LOREATLAS_TRANSLATION_SECRET:}") String secret,
            @Value("${LOREATLAS_TRANSLATE_MODEL:qwen3:8b-q4_K_M}") String model) {
        this.secret=secret;
        this.model=model;
        if (base.isBlank()) { uri=null; client=null; return; }
        if (!base.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}") || URI.create(base).getPort()<1
                || URI.create(base).getPort()>65535 || !secret.matches("[!-~]{32,512}")
                || !model.equals("qwen3:8b-q4_K_M"))
            throw new IllegalArgumentException("Configure a loopback translation service, local model and secret");
        uri=URI.create(base+"/internal/v1/translate");
        client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }
    boolean enabled(){return uri!=null;}
    Tariff tariff(){return local(model);}

    private static long number(JsonNode node) throws IOException {
        if(!node.isIntegralNumber() || !node.canConvertToLong()) throw new IOException();
        return node.asLong();
    }
    Reply translate(Batch batch) {
        var unsent=new Reply(Outcome.NOT_SENT,null,Map.of());
        var unknown=new Reply(Outcome.UNKNOWN,null,Map.of());
        if (!enabled()) return unsent;
        try {
            var request=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(120))
                    .header("Content-Type","application/json").header("Authorization","Bearer "+secret)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(batch))).build();
            // A response may stall after sending the headers. Bound both the full transfer
            // and the number of bytes accepted, including chunked replies.
            var bytes=new ByteArrayOutputStream();
            var future=client.sendAsync(request,HttpResponse.BodyHandlers.ofByteArrayConsumer(chunk->
                    chunk.ifPresent(part->{
                        if(part.length>1_048_576-bytes.size()) throw new IllegalArgumentException("Oversized reply");
                        bytes.writeBytes(part);
                    })));
            try {
                var response=future.get(120,TimeUnit.SECONDS);
                var result=JSON.readTree(bytes.toByteArray());
                if(result.has("requestId") && !batch.requestId.equals(result.path("requestId").asText())) return unknown;
                if ("NOT_DISPATCHED".equals(result.path("code").asText()) &&
                        Set.of(400,401,403,413,415,429,503).contains(response.statusCode())) return unsent;
                if (!batch.requestId.equals(result.path("requestId").asText())) return unknown;
                var u=result.path("usage");
                var usage=new Usage(number(u.path("inputTokens")),number(u.path("outputTokens")),number(u.path("cachedTokens")));
                if(response.statusCode()==422 && "INVALID_TRANSLATION".equals(result.path("code").asText()))
                    return new Reply(Outcome.INVALID,usage,Map.of());
                if (response.statusCode()!=200 || usage.inputTokens()==0 || usage.outputTokens()==0 || usage.outputTokens()>batch.maxTokens) return unknown;
                var translations=new HashMap<String,String>();
                var rows=result.path("translations");
                if(!rows.isArray() || rows.size()!=batch.segments.size()) return unknown;
                for (var row:rows) {
                    var id=row.path("id").textValue();
                    var text=row.path("text").textValue();
                    if(id==null || text==null || text.isBlank() || text.length()>100000
                            || translations.put(id,text)!=null) return unknown;
                }
                for (var part:batch.segments) if(!translations.containsKey(part.id)) return unknown;
                return new Reply(Outcome.OK,usage,translations);
            } catch(ExecutionException ex) {
                if(ex.getCause() instanceof ConnectException || ex.getCause() instanceof HttpConnectTimeoutException)
                    return unsent;
                return unknown;
            } finally { future.cancel(true); }
        } catch (TimeoutException ex) { return unknown; }
        catch (InterruptedException ex) { Thread.currentThread().interrupt(); return unknown; }
        catch (IOException|RuntimeException ex) { return unknown; }
    }
}
