package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import static com.loreatlas.catalog.RecommendationRunModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.*;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@ContextConfiguration(initializers=CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class RecommendationRunIntegrationTest {
    private static final String ORIGIN="http://localhost:3000";
    private static final ObjectMapper STUB_MAPPER=new ObjectMapper();
    private static final AtomicReference<String> MODE=new AtomicReference<>("ok");
    private static final AtomicReference<JsonNode> CAPTURED=new AtomicReference<>();
    private static final AtomicReference<Map<String,List<String>>> HEADERS=new AtomicReference<>();
    private static final AtomicReference<JsonNode> CUSTOM_RESULT=new AtomicReference<>();
    private static final AtomicInteger CALLS=new AtomicInteger();
    private static final AtomicInteger READY_CALLS=new AtomicInteger();
    private static final AtomicReference<String> READY_MODE=new AtomicReference<>("ok"), READY_VERSION=new AtomicReference<>("unknown");
    private static final ExecutorService PEERS=Executors.newVirtualThreadPerTaskExecutor();
    private static final HttpServer STUB=startStub();
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("account.agent-url",()->"http://127.0.0.1:"+STUB.getAddress().getPort());
        // Normal protocol fixtures include database callbacks and fragmented network writes.
        // Exercise the short stalled-body deadline with its own client below.
        registry.add("account.agent-timeout-ms",()->5000);
    }
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired AccountService accounts;
    @Autowired BookshelfService shelves;
    @Autowired CatalogueService catalogue;
    @Autowired RecommendationRunService runs;
    @Autowired RecommendationStreamClient client;
    @Autowired AccountRecommendations bridge;
    @Autowired BuildVersion buildVersion;
    IssuedSession owner;
    @BeforeEach void reset() {
        jdbc.update("DELETE FROM catalogue_changes"); jdbc.update("DELETE FROM correction_proposals");
        jdbc.update("DELETE FROM accounts"); jdbc.update("DELETE FROM auth_rate_buckets");
        jdbc.update("DELETE FROM works"); jdbc.update("DELETE FROM entities"); jdbc.update("DELETE FROM sources");
        jdbc.update("DELETE FROM import_jobs"); jdbc.update("DELETE FROM catalogue_metadata");
        catalogue.importDataset(fixture(),null); owner=register("run_owner");
        MODE.set("ok"); CAPTURED.set(null); HEADERS.set(null); CUSTOM_RESULT.set(null); CALLS.set(0);
        READY_MODE.set("ok"); READY_VERSION.set(buildVersion.value()); READY_CALLS.set(0);
    }
    @AfterAll static void closeStub() { STUB.stop(0); PEERS.shutdownNow(); }

    @Test void durableCreateFreezesShelfBeforeIdempotentRetriesAndNormalizesIntent() {
        shelves.put(account(),"run-work-one",new ShelfChange("read",0L));
        Created first=runs.create(account(),request(),"retry-key");
        assertThat(first.created()).isTrue(); assertThat(first.run().effectiveExcludeWorkIds()).containsExactly("run-work-one");
        shelves.put(account(),"run-work-two",new ShelfChange("read",0L));
        Created repeated=runs.create(account(),new RecommendationRequest(" 40k ","40k",null,false,3,List.of(),true,"baseline"),"retry-key");
        assertThat(repeated.created()).isFalse(); assertThat(repeated.run()).isEqualTo(first.run());
        assertThat(runs.events(account(),first.run().id(),0).items()).extracting(Event::type).containsExactly("accepted");
        assertThat(CALLS.get()).isZero();
        assertCode(()->runs.create(account(),new RecommendationRequest("different",null,null,null,null,null,null),"retry-key"),"IDEMPOTENCY_CONFLICT");
    }

    @Test void explicitExclusionsDeduplicateAndOrderWithoutDependingOnCallerArrayOrder() {
        var first=new RecommendationRequest("40k",null,null,null,null,List.of("run-work-two","run-work-one","run-work-one"),false);
        var second=new RecommendationRequest("40k",null,null,false,3,List.of("run-work-one","run-work-two"),false,"baseline");
        Created created=runs.create(account(),first,"canonical");
        assertThat(runs.create(account(),second,"canonical").run().id()).isEqualTo(created.run().id());
        assertThat(created.run().effectiveExcludeWorkIds()).containsExactly("run-work-one","run-work-two");
    }

    @Test void invalidRequestsFailBeforeAnyRowsAreCommitted() throws Exception {
        for(String key:List.of("","with space","x".repeat(129))) assertCode(()->runs.create(account(),request(),key),"INVALID_REQUEST");
        mvc.perform(auth(post(base()),owner).contentType(MediaType.APPLICATION_JSON).content(json(request())))
                .andExpect(status().isBadRequest());
        mvc.perform(auth(post(base()),owner).header("Idempotency-Key","a","b").contentType(MediaType.APPLICATION_JSON).content(json(request())))
                .andExpect(status().isBadRequest());
        mvc.perform(auth(post(base()),owner).header("Idempotency-Key","a").contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"40k\",\"accountId\":\"forged\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(auth(post(base()),owner).header("Idempotency-Key","a").contentType(MediaType.APPLICATION_JSON).content(" ".repeat(65537)))
                .andExpect(status().isPayloadTooLarge());
        assertThat(count("recommendation_runs")).isZero();
    }

    @Test void creationRequiresOriginCsrfAndSessionAndReadsArePrivateNoStore() throws Exception {
        mvc.perform(get(base())).andExpect(status().isUnauthorized());
        mvc.perform(post(base()).header("Origin",ORIGIN).header("Idempotency-Key","a").contentType(MediaType.APPLICATION_JSON).content(json(request())))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(base()).cookie(cookie(owner)).header("Origin",ORIGIN).header("Idempotency-Key","a").contentType(MediaType.APPLICATION_JSON).content(json(request())))
                .andExpect(status().isForbidden());
        mvc.perform(post(base()).cookie(cookie(owner)).header("Origin","https://evil.invalid").header("X-CSRF-Token",owner.session().csrfToken())
                .header("Idempotency-Key","a").contentType(MediaType.APPLICATION_JSON).content(json(request())))
                .andExpect(status().isForbidden());
        mvc.perform(auth(post(base()),owner).header("Idempotency-Key","a").contentType(MediaType.APPLICATION_JSON).content(json(request())))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.created").value(true)).andExpect(jsonPath("$.run.status").value("queued"))
                .andExpect(header().string("Cache-Control","no-store"));
        mvc.perform(get(base()).cookie(cookie(owner))).andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
    }

    @Test void everyDetailEventStreamCancelAndDeleteIsOwnerBound() throws Exception {
        String id=create("private").id(); IssuedSession other=register("run_other");
        for(String suffix:List.of("","/events","/stream")) mvc.perform(get(base()+"/"+id+suffix).accept(suffix.equals("/stream") ? MediaType.TEXT_EVENT_STREAM : MediaType.APPLICATION_JSON).cookie(cookie(other))).andExpect(status().isNotFound());
        mvc.perform(auth(post(base()+"/"+id+"/cancel"),other)).andExpect(status().isNotFound());
        mvc.perform(auth(delete(base()+"/"+id),other)).andExpect(status().isNotFound());
        mvc.perform(get(base()).cookie(cookie(other))).andExpect(jsonPath("$.total").value(0));
        String response=mvc.perform(get(base()+"/"+id).cookie(cookie(owner))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("accountId","csrfToken",owner.cookieToken(),owner.session().user().username());
    }

    @Test void twoConcurrentSameKeyCreatesHaveOneAcceptedEventAndOneRun() throws Exception {
        var results=concurrently(()->runs.create(account(),request(),"same-key"),()->runs.create(account(),request(),"same-key"));
        assertThat(results).extracting(Created::created).containsExactlyInAnyOrder(true,false);
        assertThat(results.getFirst().run().id()).isEqualTo(results.getLast().run().id());
        assertThat(count("recommendation_runs")).isEqualTo(1); assertThat(count("recommendation_run_events")).isEqualTo(1);
    }

    @Test void accountCapacityIsSerializedAcrossConcurrentDistinctCreates() throws Exception {
        create("first");
        var outcomes=concurrently(()->createOrCode("second"),()->createOrCode("third"));
        assertThat(outcomes).containsExactlyInAnyOrder("created","RUN_ACCOUNT_BUSY");
        assertThat(count("recommendation_runs")).isEqualTo(2);
    }

    @Test void globalQueueCapacityIsTwentyAndIdempotentReplayStillSucceedsAtCapacity() {
        Detail first=null;
        for(int i=0;i<10;i++) {
            IssuedSession user=i==0?owner:register("queue_reader_"+i);
            var created=runs.create(user.session().user().id(),request(),"queue-one"); if(i==0) first=created.run();
            runs.create(user.session().user().id(),request(),"queue-two");
        }
        var another=register("queue_full_reader");
        assertCode(()->runs.create(another.session().user().id(),request(),"extra"),"RUN_QUEUE_FULL");
        assertThat(runs.create(account(),request(),"queue-one").run().id()).isEqualTo(first.id());
        assertThat(count("recommendation_runs")).isEqualTo(20);
    }

    @Test void historyCapacityRequiresDeletionAndDeletingAlsoRemovesEventsAndKeyBinding() {
        Detail first=null;
        for(int i=0;i<100;i++) { Detail run=create("history-"+i); if(i==0) first=run; runs.cancel(account(),run.id()); }
        assertCode(()->create("over-history"),"RUN_HISTORY_LIMIT");
        runs.delete(account(),first.id()); assertThat(count("recommendation_runs")).isEqualTo(99);
        assertThat(count("recommendation_run_events")).isEqualTo(198);
        assertThat(create("history-0").status()).isEqualTo("queued");
    }

    @Test void listIsBoundedAndNeverContainsLargeResultOrExclusionSnapshot() throws Exception {
        Detail created=create("list"); Claim claim=runs.claim("worker-one");
        runs.succeed(created.id(),claim.workerId(),mapper.createObjectNode().put("synthetic","large".repeat(10000)));
        runs.release(created.id(),claim.workerId());
        String list=mvc.perform(get(base()).cookie(cookie(owner)).param("limit","1").param("offset","0"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andReturn().getResponse().getContentAsString();
        assertThat(list).doesNotContain("result","effectiveExcludeWorkIds","synthetic");
        for(String limit:List.of("0","51","x")) mvc.perform(get(base()).cookie(cookie(owner)).param("limit",limit)).andExpect(status().isBadRequest());
        mvc.perform(get(base()).cookie(cookie(owner)).param("offset","101")).andExpect(status().isBadRequest());
    }

    @Test void twoInstancesCannotClaimMoreThanTwoAndUnexpiredOtherClaimsArePreserved() throws Exception {
        create("first"); create("second"); var other=register("claim_other"); runs.create(other.session().user().id(),request(),"third");
        var claimed=concurrently(()->runs.claim("worker-one"),()->runs.claim("worker-two"));
        assertThat(claimed).allSatisfy(value->assertThat(value).isNotNull());
        assertThat(claimed.getFirst().id()).isNotEqualTo(claimed.getLast().id());
        assertThat(runs.claim("worker-three")).isNull(); runs.recoverExpired();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recommendation_runs WHERE status='running'",Integer.class)).isEqualTo(2);
    }

    @Test void expiredClaimsBecomeInterruptedOnceAndQueuedRunRemainsClaimable() {
        Detail first=create("first"); create("second"); Claim old=runs.claim("old-instance");
        jdbc.update("UPDATE recommendation_runs SET claim_deadline=? WHERE id=?",OffsetDateTime.now().minusSeconds(1),old.id());
        runs.recoverExpired(); runs.recoverExpired();
        assertThat(runs.owned(account(),first.id()).status()).isEqualTo("interrupted");
        assertThat(runs.events(account(),first.id(),0).items()).extracting(Event::type).containsExactly("accepted","started","terminal");
        assertThat(runs.succeed(old.id(),old.workerId(),mapper.createObjectNode())).isFalse();
        assertThat(runs.trace(old.id(),old.workerId(),trace(1))).isFalse();
        assertThat(runs.claim("new-instance")).isNotNull();
    }

    @Test void queuedCancellationPreventsClaimAndActiveDeletionIsRejected() {
        Detail first=create("queued"); assertCode(()->runs.delete(account(),first.id()),"RUN_ACTIVE");
        Detail cancelled=runs.cancel(account(),first.id());
        assertThat(cancelled.status()).isEqualTo("cancelled"); assertThat(runs.cancel(account(),first.id())).isEqualTo(cancelled);
        assertThat(runs.claim("worker")).isNull(); runs.delete(account(),first.id());
        assertThat(count("recommendation_run_events")).isZero();
    }

    @Test void cancellationRetainsClaimUntilActualCleanupAndLateFramesCannotResurrect() {
        Detail first=create("cancel"); Claim claim=runs.claim("worker");
        assertThat(runs.trace(first.id(),"worker",trace(1))).isTrue();
        runs.cancel(account(),first.id()); assertCode(()->runs.delete(account(),first.id()),"RUN_ACTIVE");
        assertThat(runs.trace(first.id(),"worker",trace(2))).isFalse();
        assertThat(runs.succeed(first.id(),"worker",mapper.createObjectNode())).isFalse();
        assertThat(runs.fail(first.id(),"worker","late","late")).isFalse();
        assertThat(runs.events(account(),first.id(),0).items()).extracting(Event::type).containsExactly("accepted","started","trace","terminal");
        runs.release(first.id(),claim.workerId()); runs.delete(account(),first.id()); assertThat(count("recommendation_runs")).isZero();
    }

    @Test void completionCancellationRaceCommitsExactlyOneTerminalAndMatchingResult() throws Exception {
        Detail first=create("race"); Claim claim=runs.claim("worker");
        concurrently(()->runs.succeed(first.id(),claim.workerId(),mapper.createObjectNode().put("synthetic","result")),()->runs.cancel(account(),first.id()));
        Detail finalState=runs.owned(account(),first.id());
        assertThat(finalState.status()).isIn("succeeded","cancelled");
        assertThat(finalState.result()!=null).isEqualTo("succeeded".equals(finalState.status()));
        assertThat(runs.events(account(),first.id(),0).items()).filteredOn(event->event.type().equals("terminal")).hasSize(1);
    }

    @Test void gracefulInterruptionOnlyTouchesOwnedRunningClaimsAndNeverRewritesCompletedHistory() {
        Detail first=create("first"); Detail second=create("second"); Claim a=runs.claim("instance-a"), b=runs.claim("instance-b");
        runs.interruptOwned("instance-a");
        assertThat(runs.owned(account(),a.id()).status()).isEqualTo("interrupted");
        assertThat(runs.owned(account(),b.id()).status()).isEqualTo("running");
        runs.succeed(b.id(),b.workerId(),mapper.createObjectNode()); runs.interruptOwned("instance-b");
        assertThat(runs.owned(account(),b.id()).status()).isEqualTo("succeeded");
        assertThat(Set.of(first.id(),second.id())).containsExactlyInAnyOrder(a.id(),b.id());
    }

    @Test void eventCursorReturnsOnlyCommittedSuffixAndRejectsAheadValues() throws Exception {
        Detail first=create("events"); Claim claim=runs.claim("worker"); runs.trace(first.id(),claim.workerId(),trace(1));
        var suffix=runs.events(account(),first.id(),1);
        assertThat(suffix.items()).extracting(Event::sequence).containsExactly(2,3);
        assertThat(suffix.lastSequence()).isEqualTo(3); assertThat(suffix.status()).isEqualTo("running");
        assertCode(()->runs.events(account(),first.id(),4),"INVALID_REQUEST"); assertCode(()->runs.events(account(),first.id(),-1),"INVALID_REQUEST");
        mvc.perform(get(base()+"/"+first.id()+"/stream").accept(MediaType.TEXT_EVENT_STREAM).cookie(cookie(owner)).param("after","1").header("Last-Event-ID","2")).andExpect(status().isBadRequest());
        for(String after:List.of("-1","41","1.0","01","x")) mvc.perform(get(base()+"/"+first.id()+"/stream").accept(MediaType.TEXT_EVENT_STREAM).cookie(cookie(owner)).param("after",after)).andExpect(status().isBadRequest());
    }

    @Test void sseReplaysCommittedSuffixThenClosesAtTerminalWithoutReexecuting() throws Exception {
        Detail first=create("sse"); runs.cancel(account(),first.id());
        MvcResult pending=mvc.perform(get(base()+"/"+first.id()+"/stream").accept(MediaType.TEXT_EVENT_STREAM).cookie(cookie(owner)).header("Last-Event-ID","1"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
        pending.getAsyncResult(3000);
        String stream=mvc.perform(asyncDispatch(pending)).andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse().getContentAsString();
        assertThat(stream).contains("id:2","event:run","\"type\":\"terminal\"","retry:1000").doesNotContain("id:1\n");
        MvcResult exhausted=mvc.perform(get(base()+"/"+first.id()+"/stream").accept(MediaType.TEXT_EVENT_STREAM).cookie(cookie(owner)).param("after","2")).andReturn();
        exhausted.getAsyncResult(3000);
        assertThat(mvc.perform(asyncDispatch(exhausted)).andReturn().getResponse().getContentAsString()).doesNotContain("event:run");
        assertThat(CALLS.get()).isZero();
    }

    @Test void revokedSessionClosesSubscriptionAndDoesNotCancelTheDurableRun() throws Exception {
        Detail first=create("revoke");
        MvcResult pending=mvc.perform(get(base()+"/"+first.id()+"/stream").accept(MediaType.TEXT_EVENT_STREAM).cookie(cookie(owner))).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
        accounts.logout(accounts.resolve(owner.cookieToken()));
        pending.getAsyncResult(3000);
        mvc.perform(asyncDispatch(pending)).andExpect(status().isOk());
        assertThat(runs.owned(account(),first.id()).status()).isEqualTo("queued");
    }

    @Test void subscriberLimitRejectsSeventeenthAndRevocationReleasesEverySlot() throws Exception {
        Detail run=create("subscription-capacity"); var connections=new ArrayList<MvcResult>();
        try {
            for(int i=0;i<16;i++) connections.add(mvc.perform(get(base()+"/"+run.id()+"/stream").accept(MediaType.TEXT_EVENT_STREAM).cookie(cookie(owner)))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn());
            mvc.perform(get(base()+"/"+run.id()+"/stream").accept(MediaType.TEXT_EVENT_STREAM).cookie(cookie(owner)))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.error.code").value("RUN_STREAM_LIMIT"));
        } finally {
            accounts.logout(accounts.resolve(owner.cookieToken()));
            for(MvcResult connection:connections) { connection.getAsyncResult(3000); mvc.perform(asyncDispatch(connection)).andExpect(status().isOk()); }
        }
        var next=register("subscription_next"); Detail nextRun=runs.create(next.session().user().id(),request(),"next").run(); runs.cancel(next.session().user().id(),nextRun.id());
        MvcResult admitted=mvc.perform(get(base()+"/"+nextRun.id()+"/stream").accept(MediaType.TEXT_EVENT_STREAM).cookie(cookie(next)))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
        admitted.getAsyncResult(3000); mvc.perform(asyncDispatch(admitted)).andExpect(status().isOk());
    }

    @Test void actualNdjsonTransportStreamsTraceBeforeResultAndForwardsNoPrivateCredentials() throws Exception {
        shelves.put(account(),"run-work-one",new ShelfChange("read",0L));
        Detail first=create("stream"); Claim claim=runs.claim("worker");
        AtomicBoolean observedBeforeTerminal=new AtomicBoolean();
        JsonNode response=client.execute(claim,event->{
            observedBeforeTerminal.set(runs.owned(account(),first.id()).result()==null);
            assertThat(runs.trace(first.id(),claim.workerId(),event)).isTrue();
        },()->runs.running(first.id(),claim.workerId()));
        assertThat(observedBeforeTerminal).isTrue(); assertThat(response.path("trace")).hasSize(1);
        assertThat(CAPTURED.get().path("excludeWorkIds")).hasSize(1);
        assertThat(CAPTURED.get().toString()).doesNotContain("accountId","csrfToken","excludeRead",owner.cookieToken());
        assertThat(HEADERS.get().keySet().stream().map(String::toLowerCase)).doesNotContain("cookie","x-csrf-token","x-admin-token");
        assertThat(runs.succeed(first.id(),claim.workerId(),response)).isTrue();
        assertThat(runs.owned(account(),first.id()).result()).isEqualTo(response);
    }

    @Test void allFiveStrategiesUseExistingResultTelemetryValidation() throws Exception {
        for(String strategy:List.of("baseline","bm25","hybrid","rerank","agent")) {
            var input=new RecommendationRequest("40k","40k",null,false,3,List.of(),false,strategy);
            Detail first=runs.create(account(),input,"strategy-"+strategy).run(); Claim claim=runs.claim("worker");
            JsonNode result=execute(claim); assertThat(result.path("strategy").asText()).isEqualTo(strategy);
            runs.succeed(first.id(),claim.workerId(),result); runs.release(first.id(),claim.workerId());
        }
        assertThat(CALLS.get()).isEqualTo(5);
    }

    @Test void malformedTruncatedOversizedAndOutOfOrderFramesFailWithoutFalseSuccess() throws Exception {
        for(String mode:List.of("malformed","duplicate-key","unknown-frame","wrong-sequence","mismatched-trace","truncated","late-frame","oversized-trace","oversized-line","unknown-error","wrong-type","invalid-utf8","many-traces")) {
            MODE.set(mode); Detail first=create("fault-"+mode); Claim claim=runs.claim("worker");
            assertCode(()->executeUnchecked(claim),"AGENT_RESPONSE_INVALID");
            runs.fail(first.id(),claim.workerId(),"AGENT_RESPONSE_INVALID","Synthetic protocol fault"); runs.release(first.id(),claim.workerId());
            assertThat(runs.owned(account(),first.id()).result()).isNull();
        }
    }

    @Test void remoteErrorsAreSanitizedAndStalledBodiesRespectCompleteResponseDeadline() {
        var shortDeadlineClient=new RecommendationStreamClient(mapper,bridge,"http://127.0.0.1:"+STUB.getAddress().getPort(),700);
        try {
            for(String mode:List.of("remote-error","stall","busy")) {
                MODE.set(mode); Detail first=create(mode); Claim claim=runs.claim("worker");
                String expected=mode.equals("remote-error")?"WORKFLOW_FAILED":mode.equals("stall")?"AGENT_TIMEOUT":"AGENT_UNAVAILABLE";
                RecommendationStreamClient transport=mode.equals("stall")?shortDeadlineClient:client;
                assertThatThrownBy(()->execute(transport,claim)).isInstanceOf(ApiException.class).satisfies(error->{
                    assertThat(((ApiException)error).code()).isEqualTo(expected);
                    assertThat(error.getMessage()).doesNotContain("secret-private-diagnostic");
                });
                runs.fail(first.id(),claim.workerId(),expected,"Synthetic fault was observed"); runs.release(first.id(),claim.workerId());
            }
        } finally { shortDeadlineClient.close(); }
    }

    @Test void maliciousUpstreamCannotChangeExplicitConstraintsQueryOrCitationMembership() throws Exception {
        MODE.set("custom");
        for(String fault:List.of("valid","valid-chinese","category","chinese","forged-chinese","exclusion","entity","query","unknown-evidence","empty-evidence","duplicate-evidence","missing-telemetry")) {
            var input=new RecommendationRequest("40k","40k",fault.equals("entity")?"another-entity":"run-entity",fault.contains("chinese"),3,
                    fault.equals("exclusion")?List.of("run-work-one"):List.of(),false,"baseline");
            var body=mapper.createObjectNode().put("query","40k").put("strategy","baseline");
            var value=(com.fasterxml.jackson.databind.node.ObjectNode)response(body,trace(1));
            var item=value.withArray("items").addObject();
            var work=(com.fasterxml.jackson.databind.node.ObjectNode)mapper.valueToTree(catalogue.byIds(List.of("run-work-one")).get("run-work-one"));
            item.set("work",work); item.put("reason","Synthetic evidence-bound result"); item.putArray("evidenceIds").add("run-source");
            switch(fault) {
                case "category" -> work.put("category","aos");
                case "forged-chinese" -> work.put("verifiedChinese",true);
                case "valid-chinese" -> { work.put("verifiedChinese",true); work.putArray("editions").addObject().put("language","zh-CN").put("verification","verified").putArray("sourceIds").add("run-source"); }
                case "query" -> value.put("query","changed query");
                case "unknown-evidence" -> item.putArray("evidenceIds").add("invented-source");
                case "empty-evidence" -> item.putArray("evidenceIds");
                case "duplicate-evidence" -> item.putArray("evidenceIds").add("run-source").add("run-source");
                case "missing-telemetry" -> value.remove("execution");
                default -> { }
            }
            CUSTOM_RESULT.set(value); Detail run=runs.create(account(),input,"constraint-"+fault).run(); Claim claim=runs.claim("worker");
            if(fault.startsWith("valid")) {
                JsonNode result=execute(claim); assertThat(result.path("items")).hasSize(1); runs.succeed(run.id(),claim.workerId(),result);
            } else { assertCode(()->executeUnchecked(claim),"AGENT_RESPONSE_INVALID"); runs.fail(run.id(),claim.workerId(),"AGENT_RESPONSE_INVALID","Synthetic invalid upstream fixture"); }
            runs.release(run.id(),claim.workerId());
        }
    }

    @Test void streamCancellationAbortsTheReaderAndPreservesCancelledTerminal() throws Exception {
        MODE.set("stall"); Detail first=create("cancel-http"); Claim claim=runs.claim("worker");
        try(var executor=Executors.newSingleThreadExecutor()) {
            Future<JsonNode> pending=executor.submit(()->execute(claim));
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
            while(CALLS.get()==0 && System.nanoTime()<deadline) Thread.sleep(10);
            runs.cancel(account(),first.id());
            assertThatThrownBy(()->pending.get(2,TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                    .satisfies(error->assertThat(error.getCause()).isInstanceOf(CancellationException.class));
            runs.release(first.id(),claim.workerId());
            assertThat(runs.owned(account(),first.id()).status()).isEqualTo("cancelled");
        }
    }

    @Test void workerActuallyClaimsExecutesAndCommitsWithoutUnboundedBackgroundTasks() throws Exception {
        AgentStartupGate startup=org.mockito.Mockito.mock(AgentStartupGate.class);
        org.mockito.Mockito.when(startup.readyToClaim()).thenReturn(true);
        Detail first=create("worker"); var worker=new RecommendationRunWorker(runs,client,startup,false);
        try {
            worker.tick(); long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(!RecommendationRunService.TERMINAL.contains(runs.owned(account(),first.id()).status()) && System.nanoTime()<deadline) Thread.sleep(20);
            assertThat(runs.owned(account(),first.id()).status()).isEqualTo("succeeded");
            assertThat(runs.events(account(),first.id(),0).items()).extracting(Event::type).containsExactly("accepted","started","trace","terminal");
        } finally { worker.stop(); }
    }

    @Test void realStartupGateKeepsQueuedEventsUntouchedRecoversExpiredAndExecutesOnceAfterReady() throws Exception {
        Detail expired=create("expired-before-agent");
        Claim orphan=runs.claim("previous-process"); assertThat(orphan.id()).isEqualTo(expired.id());
        jdbc.update("UPDATE recommendation_runs SET claim_deadline=? WHERE id=?",OffsetDateTime.now().minusSeconds(1),orphan.id());
        Detail queued=create("waiting-for-agent"); READY_MODE.set("unavailable");
        var startup=new AgentStartupGate(mapper,buildVersion,"http://127.0.0.1:"+STUB.getAddress().getPort(),true) {
            @Override boolean readyToClaim() {
                assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                return super.readyToClaim();
            }
        };
        var worker=new RecommendationRunWorker(runs,client,startup,false);
        try {
            worker.tick(); worker.tick();
            assertThat(runs.owned(account(),expired.id()).status()).isEqualTo("interrupted");
            assertThat(runs.owned(account(),queued.id()).status()).isEqualTo("queued");
            assertThat(runs.events(account(),queued.id(),0).items()).extracting(Event::type).containsExactly("accepted");
            assertThat(READY_CALLS.get()).isEqualTo(1); assertThat(CALLS.get()).isZero();
            READY_MODE.set("ok"); Thread.sleep(AgentStartupGate.RETRY_MS+30); worker.tick();
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(!RecommendationRunService.TERMINAL.contains(runs.owned(account(),queued.id()).status()) && System.nanoTime()<deadline) Thread.sleep(20);
            assertThat(runs.owned(account(),queued.id()).status()).isEqualTo("succeeded");
            assertThat(runs.events(account(),queued.id(),0).items()).extracting(Event::type).containsExactly("accepted","started","trace","terminal");
            READY_MODE.set("unavailable"); worker.tick(); worker.tick();
            assertThat(READY_CALLS.get()).isEqualTo(2); assertThat(CALLS.get()).isEqualTo(1);
            assertThat(startup.status()).isEqualTo("passed");
        } finally { worker.stop(); startup.close(); }
    }

    private String createOrCode(String key) { try { create(key); return "created"; } catch(ApiException e) { return e.code(); } }
    private Detail create(String key) { return runs.create(account(),request(),key).run(); }
    private static RecommendationRequest request() { return new RecommendationRequest("40k","40k",null,null,null,null,null); }
    private String account() { return owner.session().user().id(); }
    private IssuedSession register(String name) { return accounts.register(new Registration(name,"synthetic-run-passphrase-42",name),null); }
    private static Cookie cookie(IssuedSession identity) { return new Cookie(AccountSecurity.COOKIE_NAME,identity.cookieToken()); }
    private static MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder builder,IssuedSession user) { return builder.cookie(cookie(user)).header("Origin",ORIGIN).header("X-CSRF-Token",user.session().csrfToken()); }
    private static String base() { return "/api/v1/me/recommendation-runs"; }
    private String json(Object value) throws Exception { return mapper.writeValueAsString(value); }
    private int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class); }
    private static void assertCode(Runnable action,String code) { assertThatThrownBy(action::run).isInstanceOf(ApiException.class).satisfies(error->assertThat(((ApiException)error).code()).isEqualTo(code)); }
    private JsonNode execute(Claim claim) throws Exception { return execute(client,claim); }
    private JsonNode execute(RecommendationStreamClient transport,Claim claim) throws Exception { return transport.execute(claim,event->{ if(!runs.trace(claim.id(),claim.workerId(),event)) throw new CancellationException(); },()->runs.running(claim.id(),claim.workerId())); }
    private JsonNode executeUnchecked(Claim claim) { try { return execute(claim); } catch(RuntimeException e) { throw e; } catch(Exception e) { throw new RuntimeException(e); } }
    private static JsonNode trace(int sequence) { return STUB_MAPPER.valueToTree(Map.of("sequence",sequence,"action","synthetic_fixture","status","completed","detail","Synthetic protocol fixture 完成","elapsedMs",1)); }
    private static JsonNode response(JsonNode body,JsonNode trace) {
        String strategy=body.path("strategy").asText();
        var value=STUB_MAPPER.createObjectNode().put("runId",UUID.randomUUID().toString()).put("mode",strategy.equals("baseline")?"catalogue_workflow":strategy.equals("agent")?"adaptive_catalogue":"hybrid_retrieval")
                .put("query",body.path("query").asText()).put("strategy",strategy).put("elapsedMs",10).put("toolCalls",1);
        value.set("constraints",STUB_MAPPER.createObjectNode()); value.set("items",STUB_MAPPER.createArrayNode());
        value.set("steps",STUB_MAPPER.createArrayNode()); value.set("warnings",STUB_MAPPER.createArrayNode());
        value.set("execution",STUB_MAPPER.valueToTree(Map.of("planner",strategy.equals("agent")?"policy":"fixed","modelCalls",0,"retrievals",List.of("synthetic"),
                "stopReason","no_match","corpusRevision","a".repeat(64),"candidateCount",0,"vectorUsed",false,"reranker","none")));
        value.set("trace",STUB_MAPPER.createArrayNode().add(trace)); return value;
    }
    private static String frame(String type,String key,JsonNode value) throws IOException { return STUB_MAPPER.writeValueAsString(Map.of("type",type,key,value))+"\n"; }
    private static HttpServer startStub() {
        try { HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0); server.setExecutor(PEERS); server.createContext("/",RecommendationRunIntegrationTest::respond); server.start(); return server; }
        catch(IOException e) { throw new ExceptionInInitializerError(e); }
    }
    private static void respond(HttpExchange exchange) throws IOException {
        try(exchange) {
            if("/ready".equals(exchange.getRequestURI().getPath())) {
                READY_CALLS.incrementAndGet(); boolean ready=READY_MODE.get().equals("ok");
                exchange.getResponseHeaders().set("Content-Type","application/json");
                byte[] response=STUB_MAPPER.writeValueAsBytes(Map.of("status",ready?"ok":"unavailable","service","agent",
                        "version",READY_VERSION.get(),"checks",Map.of("catalogue",ready?"up":"down")));
                exchange.sendResponseHeaders(ready?200:503,response.length); exchange.getResponseBody().write(response); return;
            }
            CALLS.incrementAndGet(); JsonNode body=STUB_MAPPER.readTree(exchange.getRequestBody().readAllBytes()); CAPTURED.set(body); HEADERS.set(new HashMap<>(exchange.getRequestHeaders()));
            String mode=MODE.get();
            exchange.getResponseHeaders().set("Content-Type",mode.equals("wrong-type")?"application/json":"application/x-ndjson");
            exchange.sendResponseHeaders(mode.equals("busy")?429:200,0);
            if(mode.equals("stall")) { exchange.getResponseBody().write(frame("trace","trace",trace(1)).getBytes(StandardCharsets.UTF_8)); exchange.getResponseBody().flush(); try { Thread.sleep(2500); } catch(InterruptedException e) { Thread.currentThread().interrupt(); } return; }
            JsonNode trace=trace(1), result=response(body,trace);
            String content=frame("trace","trace",trace)+frame("result","result",result);
            switch(mode) {
                case "custom" -> content=frame("trace","trace",trace)+frame("result","result",CUSTOM_RESULT.get());
                case "malformed" -> content="{broken\n";
                case "duplicate-key" -> content="{\"type\":\"trace\",\"type\":\"result\",\"trace\":{}}\n";
                case "unknown-frame" -> content="{\"type\":\"internal-thought\",\"data\":\"must not persist\"}\n";
                case "wrong-sequence" -> content=frame("trace","trace",trace(2));
                case "mismatched-trace" -> content=frame("trace","trace",trace)+frame("result","result",response(body,trace(2)));
                case "truncated" -> content=frame("trace","trace",trace);
                case "late-frame" -> content+=frame("trace","trace",trace(2));
                case "oversized-trace" -> content="{\"type\":\"trace\",\"trace\":{\"sequence\":1,\"padding\":\""+"x".repeat(9000)+"\"}}\n";
                case "oversized-line" -> content="x".repeat(2*1024*1024+1)+"\n";
                case "unknown-error" -> content="{\"type\":\"error\",\"error\":{\"code\":\"UNKNOWN\",\"message\":\"ignored\"}}\n";
                case "remote-error" -> content="{\"type\":\"error\",\"error\":{\"code\":\"WORKFLOW_FAILED\",\"message\":\"secret-private-diagnostic\"}}\n";
                case "many-traces" -> { var lines=new StringBuilder(); for(int i=1;i<=33;i++) lines.append(frame("trace","trace",trace(i))); content=lines.toString(); }
                case "invalid-utf8" -> { exchange.getResponseBody().write(new byte[]{(byte)0xff,10}); return; }
                default -> { }
            }
            byte[] bytes=content.getBytes(StandardCharsets.UTF_8);
            // Split a multi-byte trace across network chunks. Huge fault bodies use bigger chunks to avoid artificial timeout.
            int chunk=bytes.length>10000?8192:3;
            for(int i=0;i<bytes.length;i+=chunk) exchange.getResponseBody().write(bytes,i,Math.min(chunk,bytes.length-i));
        } catch(IOException ignored) { /* Expected for cancelled or deliberately rejected streams. */ }
    }
    private static <T> List<T> concurrently(Callable<T> left,Callable<T> right) throws Exception {
        try(var executor=Executors.newFixedThreadPool(2)) {
            CountDownLatch ready=new CountDownLatch(2),go=new CountDownLatch(1);
            Future<T> a=executor.submit(()->{ready.countDown(); go.await(); return left.call();});
            Future<T> b=executor.submit(()->{ready.countDown(); go.await(); return right.call();});
            assertThat(ready.await(3,TimeUnit.SECONDS)).isTrue(); go.countDown(); return List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS));
        }
    }
    private static Models.Dataset fixture() {
        var source=new Models.Source("run-source","Synthetic run evidence","https://example.com/run-source","publisher","2026-10-22",new Models.Permissions(true,false,false,false),"Synthetic protocol fixture");
        var entity=new Models.Entity("run-entity","测试人物","Synthetic Hero","character",List.of(),List.of("40k"));
        var works=List.of("run-work-one","run-work-two").stream().map(id->new Models.Work(id,"Synthetic "+id,null,"none","40k","Synthetic author",null,null,"novel",2020,
                "Synthetic bibliographic fixture.","bibliographic",List.of(),false,false,List.of(source.id()),List.of(new Models.Relation(entity.id(),"protagonist",List.of(source.id()),"source_checked")),List.<Models.Edition>of())).toList();
        return new Models.Dataset(1,"synthetic-runs",List.of(source),List.of(entity),works);
    }
}
