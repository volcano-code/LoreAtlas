package com.loreatlas.catalog;

import static com.loreatlas.catalog.Models.*;
import static com.loreatlas.catalog.ReadingModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Import(SqlCountingConfiguration.class)
@ContextConfiguration(initializers=CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class ReadingPlanIntegrationTest {
    private static final String ORIGIN = "http://localhost:3000";
    private static final String FIRST = "route-work-one", SECOND = "route-work-two", THIRD = "route-work-three";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired CatalogueService catalogue;
    @Autowired ReadingPlanService plans;
    @Autowired ReadingRouteCatalogue definitions;
    @Autowired AccountService accounts;
    @Autowired BookshelfService shelves;
    @Autowired PlatformTransactionManager transactions;
    AccountModels.IssuedSession owner;

    @BeforeEach void reset() {
        jdbc.update("DELETE FROM catalogue_changes"); jdbc.update("DELETE FROM correction_proposals");
        jdbc.update("DELETE FROM accounts"); jdbc.update("DELETE FROM auth_rate_buckets");
        jdbc.update("DELETE FROM works"); jdbc.update("DELETE FROM entities"); jdbc.update("DELETE FROM sources");
        jdbc.update("DELETE FROM import_jobs"); jdbc.update("DELETE FROM catalogue_metadata");
        catalogue.importDataset(fixture(), null); owner = register("route_reader");
    }

    @Test void routesListShowsScopeSourcesAndOnlySupportedFilters() throws Exception {
        mvc.perform(get("/api/v1/reading-routes")).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].available").value(true))
                .andExpect(jsonPath("$.items[0].orderBasis").value("editorial"));
        mvc.perform(get("/api/v1/reading-routes").param("category", "aos")).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/v1/reading-routes").param("entity", "missing-entity")).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/v1/reading-routes").param("entity", "route-entity")).andExpect(jsonPath("$.total").value(1));
        mvc.perform(get("/api/v1/reading-routes").param("category", "invalid")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/reading-routes").param("entity", "' OR 1=1 --")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/reading-routes/test-route")).andExpect(status().isOk())
                .andExpect(jsonPath("$.steps[0].position").value(1)).andExpect(jsonPath("$.steps[2].work.id").value(THIRD))
                .andExpect(jsonPath("$.sources[0].permissions.fullText").value(false));
        mvc.perform(get("/api/v1/reading-routes/unknown")).andExpect(status().isNotFound());
    }

    @Test void previewUsesAnExactTargetPrefixAndRetainsCompletedSteps() throws Exception {
        var input = new GuestPreviewRequest("test-route", SECOND, false, List.of(FIRST, FIRST, "unknown-read-work"));
        JsonNode plan = mapper.readTree(mvc.perform(post("/api/v1/reading-plans/preview").contentType(MediaType.APPLICATION_JSON)
                .content(json(input))).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(plan.path("totalSteps").asInt()).isEqualTo(2);
        assertThat(plan.path("completedCount").asInt()).isEqualTo(1);
        assertThat(plan.path("steps").get(0).path("state").asText()).isEqualTo("read");
        assertThat(plan.path("steps").get(1).path("state").asText()).isEqualTo("next");
        assertThat(plan.path("nextWorkId").asText()).isEqualTo(SECOND);
        assertThat(plan.path("targetWorkId").asText()).isEqualTo(SECOND);
        assertThat(plan.path("revision").asText()).matches("[a-f0-9]{64}");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans", Integer.class)).isZero();
    }

    @Test void chineseOnlyBlocksTheCompletePrefixWithoutSilentlyDeletingSteps() {
        PlanPreview blocked = plans.preview(new GuestPreviewRequest("test-route", null, true, List.of()));
        assertThat(blocked.status()).isEqualTo("blocked"); assertThat(blocked.nextWorkId()).isNull();
        assertThat(blocked.steps()).hasSize(3);
        assertThat(blocked.blockers()).extracting(Blocker::workId).containsExactly(SECOND);
        assertThat(blocked.steps()).extracting(PlanStep::state).containsExactly("pending", "unavailable_zh", "pending");
        PlanPreview readUnverified = plans.preview(new GuestPreviewRequest("test-route", null, true, List.of(SECOND)));
        assertThat(readUnverified.status()).isEqualTo("ready"); assertThat(readUnverified.nextWorkId()).isEqualTo(FIRST);
        assertThat(readUnverified.steps()).extracting(PlanStep::state).containsExactly("next", "read", "pending");
        PlanPreview complete = plans.preview(new GuestPreviewRequest("test-route", null, true, List.of(FIRST, SECOND, THIRD)));
        assertThat(complete.status()).isEqualTo("completed"); assertThat(complete.nextWorkId()).isNull();
        assertThat(complete.completedCount()).isEqualTo(3);
        assertThat(plans.preview(new GuestPreviewRequest("test-route", FIRST, true, List.of())).status()).isEqualTo("ready");
    }

    @Test void validationRejectsTargetsOutsideTheRouteAndMalformedIdsWithoutTreatingThemAsSql() throws Exception {
        for (Object body : List.of(Map.of("routeId", "test-route", "targetWorkId", "unrelated-work"),
                Map.of("routeId", "test-route", "completedWorkIds", Collections.nCopies(501, FIRST)),
                Map.of("routeId", "test-route", "completedWorkIds", List.of("' OR 1=1 --")),
                Map.of("routeId", "test-route", "chineseOnly", "true"), Map.of("routeId", "test-route", "extra", "ignored")))
            mvc.perform(post("/api/v1/reading-plans/preview").contentType(MediaType.APPLICATION_JSON).content(json(body)))
                    .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/reading-plans/preview").contentType(MediaType.APPLICATION_JSON)
                .content("{\"routeId\":\"test-route\",\"completedWorkIds\":[null]}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/reading-plans/preview").contentType(MediaType.APPLICATION_JSON).content(" ".repeat(65*1024)))
                .andExpect(status().isPayloadTooLarge());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM works", Integer.class)).isEqualTo(4);
    }

    @Test void accountPreviewUsesServerShelfAndRejectsClientCompletedOverrides() throws Exception {
        shelves.put(accountId(), FIRST, new AccountModels.ShelfChange("read", 0L));
        mvc.perform(auth(post("/api/v1/me/reading-plans/preview"), owner).contentType(MediaType.APPLICATION_JSON)
                .content(json(new AccountPreviewRequest("test-route", SECOND, false))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.completedCount").value(1)).andExpect(jsonPath("$.nextWorkId").value(SECOND));
        mvc.perform(auth(post("/api/v1/me/reading-plans/preview"), owner).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("routeId", "test-route", "completedWorkIds", List.of(FIRST, SECOND, THIRD)))))
                .andExpect(status().isBadRequest());
    }

    @Test void mutationsRequireSessionExactOriginAndCsrfAndPrivateReadsAreNoStore() throws Exception {
        String body = json(saveInput(THIRD, false));
        mvc.perform(get("/api/v1/me/reading-plans")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/me/reading-plans").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/me/reading-plans").cookie(cookie(owner)).header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/me/reading-plans").cookie(cookie(owner)).header("Origin", "https://untrusted.example")
                .header("X-CSRF-Token", owner.session().csrfToken()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden());
        mvc.perform(auth(post("/api/v1/me/reading-plans"), owner).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get("/api/v1/me/reading-plans").cookie(cookie(owner))).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
    }

    @Test void stalePreviewAndBlockedChinesePlanDoNotWrite() throws Exception {
        var old = saveInput(THIRD, false);
        jdbc.update("UPDATE works SET title='Corrected route title' WHERE id=?", SECOND);
        mvc.perform(auth(post("/api/v1/me/reading-plans"), owner).contentType(MediaType.APPLICATION_JSON).content(json(old)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("READING_PLAN_STALE"));
        mvc.perform(auth(post("/api/v1/me/reading-plans"), owner).contentType(MediaType.APPLICATION_JSON).content(json(saveInput(THIRD, true))))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.error.code").value("READING_PLAN_BLOCKED"));
        mvc.perform(auth(post("/api/v1/me/reading-plans"), owner).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("routeId", "test-route", "expectedRevision", "bad"))))
                .andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans", Integer.class)).isZero();
    }

    @Test void savedPlansAreOwnerScopedAndDeduplicatedFromCanonicalInput() throws Exception {
        SaveResult first = plans.save(accountId(), saveInput(THIRD, false));
        SaveResult repeated = plans.save(accountId(), new SaveRequest("test-route", null, null, first.plan().plan().revision()));
        assertThat(first.created()).isTrue(); assertThat(repeated.created()).isFalse();
        assertThat(repeated.plan().id()).isEqualTo(first.plan().id());
        var another = register("other_route_reader");
        mvc.perform(get("/api/v1/me/reading-plans/" + first.plan().id()).cookie(cookie(another)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("READING_PLAN_NOT_FOUND"));
        mvc.perform(auth(delete("/api/v1/me/reading-plans/" + first.plan().id()), another)).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/me/reading-plans").cookie(cookie(another))).andExpect(jsonPath("$.total").value(0));
        String response = mvc.perform(get("/api/v1/me/reading-plans/" + first.plan().id()).cookie(cookie(owner)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("accountId", "username", "csrfToken", owner.cookieToken());
    }

    @Test void replayCannotBypassChineseBlockerAfterAnUnverifiedBookBecomesUnread() {
        var shelf = shelves.put(accountId(), SECOND, new AccountModels.ShelfChange("read", 0L));
        SaveRequest request = saveInput(THIRD, true);
        SavedPlan saved = plans.save(accountId(), request).plan();
        shelves.put(accountId(), SECOND, new AccountModels.ShelfChange("want", shelf.version()));
        assertThat(plans.owned(accountId(), saved.id()).plan().status()).isEqualTo("blocked");
        assertCode(() -> plans.save(accountId(), request), "READING_PLAN_BLOCKED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans", Integer.class)).isEqualTo(1);
    }

    @Test void progressAlwaysComesFromCurrentShelfAndSurvivesAnotherServiceInstance() {
        SavedPlan saved = plans.save(accountId(), saveInput(THIRD, false)).plan();
        var written = shelves.put(accountId(), FIRST, new AccountModels.ShelfChange("read", 0L));
        var reloaded = new ReadingPlanService(jdbc, mapper, catalogue, shelves, definitions).owned(accountId(), saved.id());
        assertThat(reloaded.plan().completedCount()).isEqualTo(1); assertThat(reloaded.plan().nextWorkId()).isEqualTo(SECOND);
        assertThat(reloaded.stale()).isFalse();
        shelves.put(accountId(), FIRST, new AccountModels.ShelfChange("want", written.version()));
        assertThat(plans.owned(accountId(), saved.id()).plan().completedCount()).isZero();
        assertThat(plans.owned(accountId(), saved.id()).plan().nextWorkId()).isEqualTo(FIRST);
        assertThat(jdbc.queryForObject("SELECT snapshot_json FROM reading_plans WHERE id=?", String.class, saved.id()))
                .contains("\"completedCount\":0");
    }

    @Test void savedContentAndSourcesRemainHistoricalWhileCurrentEditsMarkItStale() {
        SavedPlan saved = plans.save(accountId(), saveInput(THIRD, false)).plan();
        String priorTitle = (String)saved.plan().steps().getFirst().work().get("title");
        String priorUrl = saved.plan().sources().getFirst().url();
        jdbc.update("UPDATE works SET title='Updated live title' WHERE id=?", FIRST);
        jdbc.update("UPDATE sources SET url='https://example.com/updated-evidence' WHERE id='route-source'");
        SavedPlan loaded = plans.owned(accountId(), saved.id());
        assertThat(loaded.stale()).isTrue();
        assertThat(loaded.plan().steps().getFirst().work().get("title")).isEqualTo(priorTitle);
        assertThat(loaded.plan().sources().getFirst().url()).isEqualTo(priorUrl);
        assertThat(plans.route("test-route").steps().getFirst().work().get("title")).isEqualTo("Updated live title");
    }

    @Test void revisionTracksOnlyReferencedWorksEntitiesAndSources() {
        String original = plans.route("test-route").revision();
        jdbc.update("UPDATE works SET title='Irrelevant work correction' WHERE id='unrelated-work'");
        jdbc.update("UPDATE entities SET name='Irrelevant entity correction' WHERE id='unrelated-entity'");
        jdbc.update("UPDATE sources SET notes='Irrelevant source correction' WHERE id='unrelated-source'");
        jdbc.update("UPDATE catalogue_metadata SET data_value='unrelated-import-version' WHERE name='datasetVersion'");
        assertThat(plans.route("test-route").revision()).isEqualTo(original);
        jdbc.update("UPDATE entity_aliases SET alias='Changed related alias',alias_normalized='changed related alias' WHERE entity_id='route-entity'");
        String afterEntity = plans.route("test-route").revision(); assertThat(afterEntity).isNotEqualTo(original);
        jdbc.update("UPDATE sources SET notes='Updated relevant evidence' WHERE id='route-source'");
        String afterSource = plans.route("test-route").revision(); assertThat(afterSource).isNotEqualTo(afterEntity);
        jdbc.update("UPDATE works SET intro='Updated relevant original introduction' WHERE id=?", THIRD);
        assertThat(plans.route("test-route").revision()).isNotEqualTo(afterSource);
    }

    @Test void unavailableReferencesRemainVisibleAndCannotProducePartialPlans() throws Exception {
        SavedPlan old = plans.save(accountId(), saveInput(THIRD, false)).plan();
        jdbc.update("DELETE FROM works WHERE id=?", SECOND);
        mvc.perform(get("/api/v1/reading-routes")).andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].available").value(false)).andExpect(jsonPath("$.items[0].revision").isEmpty());
        mvc.perform(get("/api/v1/reading-routes/test-route")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("ROUTE_UNAVAILABLE"));
        mvc.perform(post("/api/v1/reading-plans/preview").contentType(MediaType.APPLICATION_JSON)
                .content(json(new GuestPreviewRequest("test-route", FIRST, false, List.of()))))
                .andExpect(status().isConflict());
        SavedPlan loaded = plans.owned(accountId(), old.id());
        assertThat(loaded.stale()).isTrue(); assertThat(loaded.plan().steps()).hasSize(3);
    }

    @Test void revokedMetadataPermissionAndUnlinkedEvidenceInvalidateTheRoute() {
        jdbc.update("UPDATE sources SET metadata_allowed=FALSE WHERE id='route-source'");
        assertCode(() -> plans.route("test-route"), "ROUTE_UNAVAILABLE");
        jdbc.update("UPDATE sources SET metadata_allowed=TRUE WHERE id='route-source'");
        jdbc.update("DELETE FROM work_sources WHERE work_id=?", FIRST);
        assertCode(() -> plans.route("test-route"), "ROUTE_UNAVAILABLE");
    }

    @Test void mismatchedCategoryOrMissingThemeInvalidatesCurrentBindings() {
        jdbc.update("UPDATE works SET category='aos' WHERE id=?", FIRST);
        assertCode(() -> plans.route("test-route"), "ROUTE_UNAVAILABLE");
        jdbc.update("UPDATE works SET category='40k' WHERE id=?", FIRST);
        jdbc.update("DELETE FROM entity_categories WHERE entity_id='route-entity'");
        assertCode(() -> plans.route("test-route"), "ROUTE_UNAVAILABLE");
    }

    @Test void routeCapacityCountsActualUtf8BytesAndDoesNotReturnATruncatedPlan() throws Exception {
        String large = "测".repeat(90_000); // 270,000 UTF-8 bytes, though fewer than 256K Java chars.
        jdbc.update("UPDATE works SET intro=? WHERE id=?", large, FIRST);
        mvc.perform(get("/api/v1/reading-routes")).andExpect(status().isOk()).andExpect(jsonPath("$.items[0].available").value(false));
        mvc.perform(get("/api/v1/reading-routes/test-route")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.steps").doesNotExist());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans", Integer.class)).isZero();
    }

    @Test void concurrentIdenticalSavesCreateExactlyOnePlan() throws Exception {
        SaveRequest request = saveInput(THIRD, false);
        List<SaveResult> results = concurrently(() -> plans.save(accountId(), request), () -> plans.save(accountId(), request));
        assertThat(results).extracting(SaveResult::created).containsExactlyInAnyOrder(true, false);
        assertThat(results.get(0).plan().id()).isEqualTo(results.get(1).plan().id());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans", Integer.class)).isEqualTo(1);
    }

    @Test void concurrentDistinctSavesRespectLastSlotAndExistingPlanReplaysAtCapacity() throws Exception {
        SavedPlan first = null;
        for (int i=0; i<19; i++) {
            jdbc.update("UPDATE works SET title=? WHERE id=?", "Route revision " + i, FIRST);
            SavedPlan saved = plans.save(accountId(), saveInput(FIRST, false)).plan();
            if (first == null) first = saved;
        }
        jdbc.update("UPDATE works SET title='Last slot revision' WHERE id=?", FIRST);
        SaveRequest second = saveInput(SECOND, false), third = saveInput(THIRD, false);
        List<Integer> statuses = concurrently(() -> saveStatus(second), () -> saveStatus(third));
        assertThat(statuses).containsExactlyInAnyOrder(200, 422);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans WHERE account_id=?", Integer.class, accountId())).isEqualTo(20);
        @SuppressWarnings("unchecked") var items = (List<SavedPlan>)plans.list(accountId()).get("items");
        SavedPlan fresh = items.stream().filter(plan -> !plan.stale()).findFirst().orElseThrow();
        SaveResult replay = plans.save(accountId(), saveInput(fresh.plan().targetWorkId(), false));
        assertThat(replay.created()).isFalse(); assertThat(replay.plan().id()).isEqualTo(fresh.id());
        assertThat(first).isNotNull();
    }

    @Test void listBatchesCatalogueAndProgressReadsAcrossManySavedRevisions() {
        for (int i=0; i<2; i++) {
            jdbc.update("UPDATE works SET title=? WHERE id=?", "Batch revision " + i, FIRST);
            plans.save(accountId(), saveInput(FIRST, false));
        }
        SqlCountingConfiguration.EXECUTIONS.set(0); plans.list(accountId()); int two = SqlCountingConfiguration.EXECUTIONS.get();
        for (int i=2; i<20; i++) {
            jdbc.update("UPDATE works SET title=? WHERE id=?", "Batch revision " + i, FIRST);
            plans.save(accountId(), saveInput(FIRST, false));
        }
        SqlCountingConfiguration.EXECUTIONS.set(0);
        assertThat(plans.list(accountId()).get("total")).isEqualTo(20);
        assertThat(SqlCountingConfiguration.EXECUTIONS.get()).isEqualTo(two);
        assertThat(two).isLessThan(25);
    }

    @Test void deleteIsOwnerScopedProtectedAndAllowsExplicitResave() throws Exception {
        SaveRequest input = saveInput(THIRD, false); SavedPlan prior = plans.save(accountId(), input).plan();
        mvc.perform(delete("/api/v1/me/reading-plans/" + prior.id()).cookie(cookie(owner)).header("Origin", ORIGIN))
                .andExpect(status().isForbidden());
        mvc.perform(auth(delete("/api/v1/me/reading-plans/" + prior.id()), owner)).andExpect(status().isNoContent());
        mvc.perform(get("/api/v1/me/reading-plans/" + prior.id()).cookie(cookie(owner))).andExpect(status().isNotFound());
        assertThat(plans.save(accountId(), input).plan().id()).isNotEqualTo(prior.id());
        mvc.perform(get("/api/v1/me/reading-plans/not-a-uuid").cookie(cookie(owner))).andExpect(status().isNotFound());
    }

    @Test void accountDeletionCascadesPlansButCatalogueDeletionPreservesTheirSnapshots() {
        plans.save(accountId(), saveInput(THIRD, false));
        jdbc.update("DELETE FROM works WHERE id=?", THIRD);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans", Integer.class)).isEqualTo(1);
        jdbc.update("DELETE FROM accounts WHERE id=?", accountId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans", Integer.class)).isZero();
    }

    @Test void postgresRouteReadUsesOneMvccSnapshotAcrossWorksEntitiesAndSources() throws Exception {
        String url;
        try (var connection = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) { url = connection.getMetaData().getURL(); }
        Assumptions.assumeTrue(url.startsWith("jdbc:postgresql:"), "Route cross-table MVCC consistency is verified against production PostgreSQL; H2 differs");
        RouteDetail before = plans.route("test-route");
        var read = new CountDownLatch(1); var resume = new CountDownLatch(1); var observed = new AtomicBoolean();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<RouteDetail> pending = executor.submit(() -> {
                SqlCountingConfiguration.AFTER_EXECUTION.set((sql, connection) -> {
                    if (sql.startsWith("SELECT * FROM works WHERE id IN") && observed.compareAndSet(false, true)) {
                        try {
                            assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
                            assertThat(connection.isReadOnly()).isTrue(); read.countDown();
                            if (!resume.await(8, TimeUnit.SECONDS)) throw new AssertionError("Concurrent route test did not resume");
                        } catch (Exception e) { throw new IllegalStateException(e); }
                    }
                });
                try { return plans.route("test-route"); }
                finally { SqlCountingConfiguration.AFTER_EXECUTION.remove(); }
            });
            try {
                assertThat(read.await(5, TimeUnit.SECONDS)).isTrue();
                new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    jdbc.update("UPDATE works SET title='After route commit' WHERE id=?", FIRST);
                    jdbc.update("UPDATE entities SET name='After route commit' WHERE id='route-entity'");
                    jdbc.update("UPDATE sources SET notes='After route commit' WHERE id='route-source'");
                });
            } finally { resume.countDown(); }
            assertThat(pending.get(10, TimeUnit.SECONDS)).isEqualTo(before);
        }
        assertThat(plans.route("test-route").revision()).isNotEqualTo(before.revision());
    }

    private AccountModels.IssuedSession register(String name) {
        return accounts.register(new AccountModels.Registration(name, "synthetic-route-test-passphrase", null), null);
    }
    private String accountId() { return owner.session().user().id(); }
    private Cookie cookie(AccountModels.IssuedSession identity) { return new Cookie(AccountSecurity.COOKIE_NAME, identity.cookieToken()); }
    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request, AccountModels.IssuedSession identity) {
        return request.cookie(cookie(identity)).header("Origin", ORIGIN).header("X-CSRF-Token", identity.session().csrfToken());
    }
    private SaveRequest saveInput(String target, boolean chinese) { return new SaveRequest("test-route", target, chinese, plans.route("test-route").revision()); }
    private int saveStatus(SaveRequest request) {
        try { plans.save(accountId(), request); return 200; }
        catch (ApiException error) { return error.status(); }
    }
    private String json(Object value) throws Exception { return mapper.writeValueAsString(value); }
    private void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOf(ApiException.class).extracting(e -> ((ApiException)e).code()).isEqualTo(code);
    }
    private <T> List<T> concurrently(Callable<T> first, Callable<T> second) throws Exception {
        var ready = new CountDownLatch(2); var start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> pending = List.of(first, second).stream().map(task -> executor.submit(() -> {
                ready.countDown(); if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("Concurrent tasks did not start"); return task.call();
            })).toList();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue(); start.countDown();
            return List.of(pending.get(0).get(15, TimeUnit.SECONDS), pending.get(1).get(15, TimeUnit.SECONDS));
        }
    }

    private Dataset fixture() {
        var sources = List.of(source("route-source"), source("unrelated-source"));
        var entities = List.of(entity("route-entity"), entity("unrelated-entity"));
        var works = List.of(work(FIRST, true, "route-source", "route-entity"), work(SECOND, false, "route-source", "route-entity"),
                work(THIRD, true, "route-source", "route-entity"), work("unrelated-work", false, "unrelated-source", "unrelated-entity"));
        return new Dataset(1, "synthetic-routes-v1", sources, entities, works);
    }
    private Source source(String id) { return new Source(id, "Synthetic reading source", "https://example.com/" + id, "publisher", "2026-10-22",
            new Permissions(true, false, false, false), "Synthetic test evidence; not a real publication."); }
    private Entity entity(String id) { return new Entity(id, "Synthetic route character", "Synthetic route character", "character", List.of("synthetic-alias"), List.of("40k")); }
    private Work work(String id, boolean chinese, String sourceId, String entityId) {
        return new Work(id, "Synthetic " + id, chinese ? "合成测试译名" : null, chinese ? "official" : "none", "40k", "Synthetic author",
                "Synthetic route series", null, "novel", 2020, "Original synthetic bibliographic introduction.", "bibliographic", List.of(), chinese, false,
                List.of(sourceId), List.of(new Relation(entityId, "protagonist", List.of(sourceId), "source_checked")),
                List.of(new Edition(id + "-edition", chinese ? "zh-CN" : "en", "Synthetic edition", "Synthetic publisher", null, null,
                        "verified", List.of(sourceId), "external", "https://example.com/" + sourceId)));
    }
}
