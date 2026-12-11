package com.loreatlas.catalog;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** One successful startup handshake per process; later Agent failures keep normal run semantics. */
@Component
public class AgentStartupGate {
    static final int MAX_BODY=4096;
    static final long DEADLINE_MS=1500, RETRY_MS=2000;
    private final ObjectMapper mapper;
    private final BuildVersion version;
    private final boolean enabled;
    private final URI endpoint;
    private final HttpClient client;
    private final ThreadPoolExecutor executor=new ThreadPoolExecutor(2,2,0,TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16),Thread.ofPlatform().daemon().name("agent-startup-",0).factory(),
            new ThreadPoolExecutor.AbortPolicy());
    private final AtomicBoolean passed=new AtomicBoolean(), probing=new AtomicBoolean(), closed=new AtomicBoolean();
    private final AtomicReference<CompletableFuture<?>> active=new AtomicReference<>();
    private volatile long nextProbe=System.nanoTime();

    public AgentStartupGate(ObjectMapper mapper,BuildVersion version,
                            @Value("${account.agent-url}") String origin,
                            @Value("${recommendation-runs.worker-enabled:true}") boolean enabled) {
        this.mapper=mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.version=version; this.enabled=enabled;
        URI uri=URI.create(origin);
        if(!Set.of("http","https").contains(uri.getScheme()) || uri.getHost()==null || uri.getRawUserInfo()!=null
                || uri.getRawQuery()!=null || uri.getRawFragment()!=null
                || !(uri.getRawPath()==null || uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath())))
            throw new IllegalArgumentException("Configure a fixed Agent HTTP(S) origin");
        endpoint=uri.resolve("/ready");
        client=HttpClient.newBuilder().connectTimeout(Duration.ofMillis(DEADLINE_MS))
                .followRedirects(HttpClient.Redirect.NEVER).executor(executor).build();
    }

    public String status() { return !enabled?"disabled":passed.get()?"passed":"waiting"; }

    boolean readyToClaim() {
        if(closed.get() || !enabled) return false;
        if(passed.get()) return true;
        if(System.nanoTime()-nextProbe<0 || !probing.compareAndSet(false,true)) return false;
        try {
            if(!closed.get() && !"unknown".equals(version.value()) && probe() && !closed.get()) passed.set(true);
            return passed.get();
        } finally {
            nextProbe=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(RETRY_MS);
            probing.set(false);
        }
    }

    private boolean probe() {
        long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(DEADLINE_MS);
        HttpRequest request=HttpRequest.newBuilder(endpoint).timeout(Duration.ofMillis(DEADLINE_MS))
                .header("Accept","application/json").GET().build();
        AtomicReference<BoundedBody> subscriber=new AtomicReference<>();
        CompletableFuture<HttpResponse<byte[]>> pending=null;
        try {
            pending=client.sendAsync(request,info->{
                String type=info.headers().firstValue("Content-Type").orElse("").split(";",2)[0].strip();
                boolean accepted=info.statusCode()==200 && "application/json".equalsIgnoreCase(type)
                        && info.headers().firstValueAsLong("Content-Length").orElse(0)<=MAX_BODY;
                BoundedBody body=new BoundedBody(accepted); subscriber.set(body); return body;
            });
            active.set(pending);
            if(closed.get()) return false;
            long left=deadline-System.nanoTime();
            if(left<=0) return false;
            byte[] body=pending.get(left,TimeUnit.NANOSECONDS).body();
            JsonNode result=mapper.readTree(body);
            return System.nanoTime()-deadline<=0 && keys(result,Set.of("status","service","version","checks"))
                    && "ok".equals(result.path("status").textValue())
                    && "agent".equals(result.path("service").textValue())
                    && version.value().equals(result.path("version").textValue())
                    && keys(result.get("checks"),Set.of("catalogue"))
                    && "up".equals(result.path("checks").path("catalogue").textValue());
        } catch(InterruptedException ignored) {
            Thread.currentThread().interrupt(); return false;
        } catch(Exception ignored) {
            return false;
        } finally {
            if(pending!=null) { if(!pending.isDone()) pending.cancel(true); active.compareAndSet(pending,null); }
            BoundedBody body=subscriber.get(); if(body!=null) body.cancel();
        }
    }

    private static boolean keys(JsonNode value,Set<String> expected) {
        if(value==null || !value.isObject() || value.size()!=expected.size()) return false;
        for(String key:expected) if(!value.has(key)) return false;
        return true;
    }

    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final boolean accepted;
        private final CompletableFuture<byte[]> result=new CompletableFuture<>();
        private final ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        private volatile Flow.Subscription subscription;
        BoundedBody(boolean accepted) { this.accepted=accepted; }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public void onSubscribe(Flow.Subscription value) {
            subscription=value;
            if(!accepted) reject(); else value.request(1);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            if(result.isDone()) { cancel(); return; }
            for(ByteBuffer buffer:buffers) {
                if(buffer.remaining()>MAX_BODY-bytes.size()) { reject(); return; }
                byte[] part=new byte[buffer.remaining()]; buffer.get(part); bytes.writeBytes(part);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable failure) { result.completeExceptionally(failure); }
        @Override public void onComplete() { result.complete(bytes.toByteArray()); }
        private void reject() { cancel(); result.completeExceptionally(new IllegalStateException("Invalid Agent readiness response")); }
        void cancel() { Flow.Subscription value=subscription; if(value!=null) value.cancel(); }
    }

    @PreDestroy void close() {
        if(!closed.compareAndSet(false,true)) return;
        CompletableFuture<?> pending=active.getAndSet(null); if(pending!=null) pending.cancel(true);
        client.shutdownNow(); executor.shutdownNow();
    }
}
