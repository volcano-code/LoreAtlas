package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;

/** Real embedded Tomcat, real HTTP Accept negotiation, and real database sessions. */
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@ContextConfiguration(initializers=CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class RecommendationRunHttpIntegrationTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired AccountService accounts;
    @Autowired RecommendationRunService runs;
    private final HttpClient client=HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
    IssuedSession owner,other;
    String id;

    @BeforeEach void setup() {
        jdbc.update("DELETE FROM catalogue_changes"); jdbc.update("DELETE FROM correction_proposals");
        jdbc.update("DELETE FROM accounts"); jdbc.update("DELETE FROM auth_rate_buckets");
        owner=accounts.register(new Registration("real_sse_owner","synthetic-real-http-passphrase",null),null);
        other=accounts.register(new Registration("real_sse_other","synthetic-real-http-passphrase",null),null);
        id=runs.create(owner.session().user().id(),new RecommendationRequest("40k",null,null,false,3,List.of(),false,"baseline"),"real-http-fixture").run().id();
    }
    @AfterEach void closeClient() { client.shutdownNow(); }

    @Test void successfulOwnerSseReturnsCommittedEventsAndTerminalCursorIsEmpty() throws Exception {
        var claim=runs.claim("synthetic-real-http-worker");
        var response=mapper.createObjectNode().put("runId",UUID.randomUUID().toString()).put("mode","catalogue_workflow").put("query","40k")
                .put("strategy","baseline").put("elapsedMs",0).put("toolCalls",0);
        response.putObject("constraints"); response.putArray("items"); response.putArray("steps"); response.putArray("warnings"); response.putArray("trace");
        var execution=response.putObject("execution"); execution.put("planner","fixed").put("modelCalls",0).put("stopReason","no_match")
                .putNull("corpusRevision"); execution.put("candidateCount",0).put("vectorUsed",false).put("reranker","none").putArray("retrievals");
        assertThat(runs.succeed(id,claim.workerId(),response)).isTrue(); runs.release(id,claim.workerId());
        var stream=send(builder(owner,""));
        assertThat(stream.statusCode()).isEqualTo(200);
        assertThat(stream.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        assertThat(stream.body()).contains("id:1","id:2","id:3","event:run","\"type\":\"terminal\"","\"status\":\"succeeded\"");
        var exhausted=send(builder(owner,"?after=3").header("Last-Event-ID","3"));
        assertThat(exhausted.statusCode()).isEqualTo(200); assertThat(exhausted.body()).doesNotContain("event:run");
        var suffix=send(builder(owner,"").header("Last-Event-ID","2"));
        assertThat(suffix.statusCode()).isEqualTo(200); assertThat(suffix.body()).contains("id:3").doesNotContain("id:1\n","id:2\n");
    }

    @Test void guestOtherOwnerAndDeletedRunReturnJsonErrorsEvenWhenOnlySseIsAccepted() throws Exception {
        assertError(send(builder(null,"")),401,"AUTH_REQUIRED");
        assertError(send(builder(other,"")),404,"RUN_NOT_FOUND");
        runs.cancel(owner.session().user().id(),id); runs.delete(owner.session().user().id(),id);
        assertError(send(builder(owner,"")),404,"RUN_NOT_FOUND");
    }

    @Test void cursorErrorsRetainJsonContractInsteadOfMaskingValidationAsServerFailure() throws Exception {
        assertError(send(builder(owner,"?after=0").header("Last-Event-ID","1")),400,"INVALID_REQUEST");
        assertError(send(builder(owner,"?after=40")),400,"INVALID_REQUEST");
        assertError(send(builder(owner,"?after=not-an-integer")),400,"INVALID_REQUEST");
        assertError(send(builder(owner,"").header("Last-Event-ID","0").header("Last-Event-ID","1")),400,"INVALID_REQUEST");
    }

    @Test void revokingARealOpenStreamClosesItAndReconnectReturnsJsonUnauthorized() throws Exception {
        HttpResponse<java.io.InputStream> open=client.send(builder(owner,"").build(),HttpResponse.BodyHandlers.ofInputStream());
        assertThat(open.statusCode()).isEqualTo(200);
        try(var body=open.body(); var reader=Executors.newSingleThreadExecutor()) {
            Future<byte[]> finished=reader.submit(()->body.readNBytes(64*1024));
            accounts.logout(accounts.resolve(owner.cookieToken()));
            assertThat(finished.get(4,TimeUnit.SECONDS).length).isLessThan(64*1024);
        }
        assertThat(runs.owned(owner.session().user().id(),id).status()).isEqualTo("queued");
        assertError(send(builder(owner,"")),401,"AUTH_REQUIRED");
    }

    private HttpRequest.Builder builder(IssuedSession session,String suffix) {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1/me/recommendation-runs/"+id+"/stream"+suffix))
                .timeout(Duration.ofSeconds(6)).header("Accept","text/event-stream").GET();
        if(session!=null) request.header("Cookie",AccountSecurity.COOKIE_NAME+"="+session.cookieToken());
        return request;
    }
    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception { return client.send(builder.build(),HttpResponse.BodyHandlers.ofString()); }
    private void assertError(HttpResponse<String> response,int expected,String code) throws Exception {
        assertThat(response.statusCode()).isEqualTo(expected);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        JsonNode json=mapper.readTree(response.body()); assertThat(json.path("error").path("code").asText()).isEqualTo(code);
        assertThat(json.path("requestId").asText()).matches("[a-f0-9-]{36}");
        assertThat(response.body()).doesNotContain(owner.cookieToken(),owner.session().csrfToken(),owner.session().user().id(),other.session().user().id());
    }
}
