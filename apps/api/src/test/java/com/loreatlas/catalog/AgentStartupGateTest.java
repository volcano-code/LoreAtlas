package com.loreatlas.catalog;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AgentStartupGateTest {
    private static final String HEALTHY="{\"status\":\"ok\",\"service\":\"agent\",\"version\":\"synthetic-build-42\",\"checks\":{\"catalogue\":\"up\"}}";
    private final AtomicReference<String> mode=new AtomicReference<>("ok");
    private final AtomicInteger calls=new AtomicInteger(), redirected=new AtomicInteger();
    private final CountDownLatch flushed=new CountDownLatch(1), release=new CountDownLatch(1);
    private final ExecutorService peers=Executors.newFixedThreadPool(3);
    private HttpServer server;
    private AgentStartupGate gate;

    @BeforeEach void setup() throws IOException {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0); server.setExecutor(peers);
        server.createContext("/ready",this::respond);
        server.createContext("/redirect-target",exchange->{redirected.incrementAndGet(); exchange.close();});
        server.start(); gate=new AgentStartupGate(new ObjectMapper(),HealthControllerTest.version("synthetic-build-42"),origin(),true);
    }
    @AfterEach void cleanup() {
        release.countDown(); gate.close(); server.stop(0); peers.shutdownNow();
    }
    private String origin() { return "http://127.0.0.1:"+server.getAddress().getPort(); }

    @Test void completeHandshakePassesOnlyOnceAndLaterFailureDoesNotPauseExecution() {
        assertThat(gate.status()).isEqualTo("waiting");
        assertThat(gate.readyToClaim()).isTrue();
        assertThat(gate.status()).isEqualTo("passed");
        mode.set("unavailable");
        for(int i=0;i<10;i++) assertThat(gate.readyToClaim()).isTrue();
        assertThat(calls.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings={"unavailable","redirect","wrong-service","wrong-version","not-ok","catalogue-down","no-checks",
            "extra-field","duplicate-key","trailing-json","malformed","wrong-type","oversize-length","oversize-chunks","invalid-utf8"})
    void invalidPeerCannotReleaseQueuedWork(String failure) {
        mode.set(failure);
        assertThat(gate.readyToClaim()).isFalse();
        assertThat(gate.status()).isEqualTo("waiting");
        assertThat(calls.get()).isEqualTo(1);
        assertThat(redirected.get()).isZero();
    }

    @Test void repeatedDispatcherTicksDoNotProbeBeforeRetryInterval() throws Exception {
        mode.set("unavailable"); assertThat(gate.readyToClaim()).isFalse();
        mode.set("ok");
        for(int i=0;i<5;i++) assertThat(gate.readyToClaim()).isFalse();
        assertThat(calls.get()).isEqualTo(1);
        Thread.sleep(AgentStartupGate.RETRY_MS+30);
        assertThat(gate.readyToClaim()).isTrue(); assertThat(calls.get()).isEqualTo(2);
    }

    @Test void validJsonPrefixDoesNotReleaseBarrierBeforeCompleteBodyEof() throws Exception {
        mode.set("delayed-eof");
        try(var caller=Executors.newSingleThreadExecutor()) {
            Future<Boolean> pending=caller.submit(gate::readyToClaim);
            assertThat(flushed.await(1,TimeUnit.SECONDS)).isTrue();
            Thread.sleep(150);
            assertThat(pending.isDone()).isFalse(); assertThat(gate.status()).isEqualTo("waiting");
            assertThat(gate.readyToClaim()).isFalse(); assertThat(calls.get()).isEqualTo(1);
            release.countDown(); assertThat(pending.get(1,TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings={"headers-stall","body-stall"})
    void completeResponseDeadlineAlsoCoversHeadersAndBodyStalls(String failure) {
        mode.set(failure); long start=System.nanoTime();
        assertThat(gate.readyToClaim()).isFalse();
        long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
        assertThat(elapsed).isBetween(1100L,2700L);
        assertThat(gate.status()).isEqualTo("waiting"); assertThat(calls.get()).isEqualTo(1);
    }

    @Test void disabledWorkerAndUnknownVersionNeverMakeRemoteCalls() {
        gate.close(); gate=new AgentStartupGate(new ObjectMapper(),HealthControllerTest.version("synthetic-build-42"),origin(),false);
        assertThat(gate.readyToClaim()).isFalse(); assertThat(gate.status()).isEqualTo("disabled");
        gate.close(); gate=new AgentStartupGate(new ObjectMapper(),HealthControllerTest.version(null),origin(),true);
        assertThat(gate.readyToClaim()).isFalse(); assertThat(gate.status()).isEqualTo("waiting");
        assertThat(calls.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings={"http://user:pass@localhost","http://localhost/prefix","http://localhost?query=1","http://localhost#fragment","file:///tmp/agent","ftp://localhost"})
    void originCannotSmuggleCredentialsPathsOrNonHttpSchemes(String origin) {
        assertThatThrownBy(()->new AgentStartupGate(new ObjectMapper(),HealthControllerTest.version("synthetic-build-42"),origin,true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void respond(HttpExchange exchange) throws IOException {
        calls.incrementAndGet();
        try(exchange) {
            String failure=mode.get();
            if(failure.equals("headers-stall")) { pause(); return; }
            exchange.getResponseHeaders().set("Content-Type",failure.equals("wrong-type")?"text/plain":"application/json; charset=utf-8");
            if(failure.equals("redirect")) exchange.getResponseHeaders().set("Location",origin()+"/redirect-target");
            int status=failure.equals("unavailable")?503:failure.equals("redirect")?307:200;
            String body=switch(failure) {
                case "wrong-service" -> HEALTHY.replace("\"agent\"","\"catalogue\"");
                case "wrong-version" -> HEALTHY.replace("synthetic-build-42","wrong-build");
                case "not-ok" -> HEALTHY.replace("\"ok\"","\"unavailable\"");
                case "catalogue-down" -> HEALTHY.replace("\"up\"","\"down\"");
                case "no-checks" -> "{\"status\":\"ok\",\"service\":\"agent\",\"version\":\"synthetic-build-42\"}";
                case "extra-field" -> HEALTHY.replace("{\"status\"","{\"unexpected\":true,\"status\"");
                case "duplicate-key" -> HEALTHY.replace("{\"status\"","{\"status\":\"unavailable\",\"status\"");
                case "trailing-json" -> HEALTHY+"{}";
                case "malformed" -> "{broken";
                case "oversize-length","oversize-chunks" -> HEALTHY+" ".repeat(AgentStartupGate.MAX_BODY);
                default -> HEALTHY;
            };
            byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status,failure.equals("oversize-length")?bytes.length:0);
            if(failure.equals("invalid-utf8")) exchange.getResponseBody().write(new byte[]{(byte)0xff});
            else exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().flush(); flushed.countDown();
            if(failure.equals("body-stall") || failure.equals("delayed-eof")) pause();
        } catch(IOException ignored) { /* Expected when the bounded client cancels a rejected response. */ }
    }
    private void pause() {
        try { release.await(5,TimeUnit.SECONDS); }
        catch(InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }
}
