package com.loreatlas.catalog;

import static com.loreatlas.catalog.Models.*;
import static com.loreatlas.catalog.ReviewModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@Import(SqlCountingConfiguration.class)
@ContextConfiguration(initializers=CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class ReviewIntegrationTest {
    private static final String ADMIN = "test-only-administrator-token-32-characters";
    private static final String ORIGIN = "http://localhost:3000";
    private static final String WORK = "review-work-one";
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired CatalogueService catalogue;
    @Autowired ReviewService reviews;
    @Autowired AccountService accounts;
    AccountModels.IssuedSession owner;

    @BeforeEach void reset() {
        jdbc.update("DELETE FROM catalogue_changes"); jdbc.update("DELETE FROM correction_proposals");
        jdbc.update("DELETE FROM accounts"); jdbc.update("DELETE FROM auth_rate_buckets");
        jdbc.update("DELETE FROM works"); jdbc.update("DELETE FROM entities"); jdbc.update("DELETE FROM sources");
        jdbc.update("DELETE FROM import_jobs"); jdbc.update("DELETE FROM catalogue_metadata");
        catalogue.importDataset(fixture(), null);
        owner = register("review_reader");
    }

    @Test void contextIsStableAndIncludesOnlyCurrentEditableValuesAndLinkedSources() throws Exception {
        Context first = reviews.context(WORK);
        assertThat(reviews.context(WORK)).isEqualTo(first);
        assertThat(first.baseRevision()).matches("[a-f0-9]{64}");
        assertThat(first.values().size()).isEqualTo(6);
        assertThat(first.sources()).extracting(Source::id).containsExactly("review-source-one");
        mvc.perform(get("/api/v1/works/" + WORK + "/review-context"))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.values.title").value("Synthetic review title"));
    }

    @Test void submissionPersistsSnapshotButDoesNotChangeCatalogueOrPublishPrivateData() throws Exception {
        var original = catalogue.detail(WORK);
        var payload = input(Map.of("title", "Synthetic corrected title", "author", "Test Author"));
        var response = mvc.perform(submitRequest(payload, "create-one", owner)).andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.status").value("pending"))
                .andExpect(jsonPath("$.changes.author").doesNotExist())
                .andExpect(jsonPath("$.reviewedAt").isEmpty()).andReturn();
        JsonNode proposal = mapper.readTree(response.getResponse().getContentAsString());
        assertThat(proposal.path("previousValues").path("title").asText()).isEqualTo(original.get("title"));
        assertThat(proposal.path("evidence").get(0).path("source").path("permissions").path("fullText").asBoolean()).isFalse();
        assertThat(catalogue.detail(WORK)).isEqualTo(original);
        assertThat(reviews.history(WORK, 20, 0).get("total")).isEqualTo(0L);
        assertThat(proposal.has("accountId")).isFalse(); assertThat(proposal.has("username")).isFalse();
    }

    @Test void approvalAppliesAllAllowedFieldsAndPublishesOnlyReviewedHistory() throws Exception {
        JsonNode original = mapper.valueToTree(catalogue.detail(WORK));
        ObjectNode fields = mapper.createObjectNode().put("title", "Corrected fixture title").put("author", "Corrected fixture author")
                .putNull("series").put("year", 2021).put("intro", "An original bibliographic correction for this synthetic fixture.");
        fields.putArray("aliases").add("新测试别名").add("fixture correction");
        Correction proposal = submit(input(fields), "approve-one");
        mvc.perform(reviewRequest(proposal.id(), "approve", "Manually checked the synthetic source fixture."))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("approved"));
        JsonNode updated = mapper.valueToTree(catalogue.detail(WORK));
        for (String preserved : List.of("id", "chineseTitle", "chineseTitleStatus", "category", "sequence", "kind", "introStatus",
                "verifiedChinese", "siteReadable", "sourceIds", "entities", "editions", "sources"))
            assertThat(updated.get(preserved)).as(preserved).isEqualTo(original.get(preserved));
        assertThat(updated.path("title").asText()).isEqualTo("Corrected fixture title");
        assertThat(updated.path("series").isNull()).isTrue();
        assertThat(catalogue.search("新测试别名", "40k", null, false, 20, 0).get("total")).isEqualTo(1L);
        var history = mvc.perform(get("/api/v1/works/" + WORK + "/history"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value(proposal.id()))
                .andExpect(jsonPath("$.items[0].reason").doesNotExist())
                .andExpect(jsonPath("$.items[0].reviewNote").doesNotExist())
                .andExpect(jsonPath("$.items[0].accountId").doesNotExist()).andReturn();
        assertThat(history.getResponse().getContentAsString()).doesNotContain("private-reader-reason", "Manually checked", "review_reader");
    }

    @Test void rejectionIsFinalIdempotentAndDoesNotChangeCatalogue() throws Exception {
        var original = catalogue.detail(WORK);
        Correction proposal = submit(input(Map.of("year", 2021)), "reject-one");
        Decision decision = new Decision("reject", "The provided evidence does not support this correction.");
        var first = reviews.review(proposal.id(), decision);
        assertThat(first.status()).isEqualTo("rejected");
        assertThat(reviews.review(proposal.id(), decision)).isEqualTo(first);
        assertCode(() -> reviews.review(proposal.id(), new Decision("approve", decision.note())), "CORRECTION_REVIEWED");
        assertCode(() -> reviews.review(proposal.id(), new Decision("reject", "Different note")), "CORRECTION_REVIEWED");
        assertThat(catalogue.detail(WORK)).isEqualTo(original);
        assertThat(reviews.history(WORK, 20, 0).get("total")).isEqualTo(0L);
    }

    @Test void submissionIdempotencyIsScopedByOwnerAndSurvivesApproval() throws Exception {
        Submission input = input(Map.of("title", "Synthetic correction", "year", 2021));
        Correction proposal = submit(input, "replay-key");
        ObjectNode reordered = mapper.createObjectNode().put("year", 2021).put("title", "Synthetic correction");
        assertThat(submit(new Submission(WORK,input.baseRevision(),reordered,input.reason(),input.evidence()), "replay-key").id()).isEqualTo(proposal.id());
        AccountModels.IssuedSession second = register("another_reader");
        assertThat(reviews.submit(second.session().user().id(), input, "replay-key").id()).isNotEqualTo(proposal.id());
        reviews.review(proposal.id(), new Decision("approve", "Verified synthetic source"));
        assertThat(submit(input, "replay-key").status()).isEqualTo("approved");
        Submission altered = new Submission(WORK,input.baseRevision(),input.changes(),"Changed request",input.evidence());
        assertCode(() -> submit(altered, "replay-key"), "IDEMPOTENCY_CONFLICT");
    }

    @Test void readerSessionOriginAndCsrfAndSeparateAdminCredentialAreEnforced() throws Exception {
        Submission input = input(Map.of("year", 2021));
        String payload = mapper.writeValueAsString(input);
        mvc.perform(get("/api/v1/me/corrections")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/me/corrections").header("Origin", ORIGIN).header("Idempotency-Key", "missing-session")
                .contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/me/corrections").cookie(cookie(owner)).header("Origin", ORIGIN).header("Idempotency-Key", "missing-csrf")
                .contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isForbidden());
        mvc.perform(submitRequest(input, "bad-origin", owner).header("Origin", "https://untrusted.example"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/admin/corrections").cookie(cookie(owner))).andExpect(status().isUnauthorized());
        Correction proposal = submit(input, "protected-review");
        mvc.perform(post("/api/v1/admin/corrections/" + proposal.id() + "/review").cookie(cookie(owner))
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"approve\",\"note\":\"test\"}"))
                .andExpect(status().isUnauthorized());
        assertCode(() -> new AdminSecurity("").authorize(ADMIN), "ADMIN_DISABLED");
        assertThat(reviews.owned(owner.session().user().id(), proposal.id()).status()).isEqualTo("pending");
    }

    @Test void ownershipHidesOtherReadersProposalsAndLists() throws Exception {
        Correction proposal = submit(input(Map.of("year", 2021)), "owner-only");
        var second = register("second_reader");
        mvc.perform(get("/api/v1/me/corrections/" + proposal.id()).cookie(cookie(second)))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("CORRECTION_NOT_FOUND"));
        mvc.perform(get("/api/v1/me/corrections").cookie(cookie(second))).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/v1/me/corrections").cookie(cookie(owner))).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
    }

    @Test void fieldWhitelistTypesAndNoopRequestsAreStrict() throws Exception {
        for (String invalid : List.of("{\"siteReadable\":true}", "{\"permissions\":{\"fullText\":true}}", "{\"category\":\"30k\"}",
                "{\"verifiedChinese\":true}", "{\"editions\":[]}", "{\"title\":123}", "{\"year\":\"2021\"}", "{\"year\":2021.0}",
                "{\"year\":2101}", "{\"year\":1899}", "{\"title\":null}", "{\"intro\":\" \"}", "{\"aliases\":[\"x\",\"x\"]}",
                "{\"aliases\":[null]}", "{\"title\":\"Synthetic review title\"}", "{\"aliases\":[\"existing alias\"]}", "{}")) {
            var input = input(mapper.readTree(invalid));
            mvc.perform(submitRequest(input, UUID.randomUUID().toString(), owner)).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
        }
        for (String field : List.of("title", "author", "series", "intro")) {
            var fields = mapper.createObjectNode().put(field, "x".repeat(field.equals("intro") ? 1201 : 301));
            mvc.perform(submitRequest(input(fields), UUID.randomUUID().toString(), owner)).andExpect(status().isUnprocessableEntity());
        }
        assertThat(count("correction_proposals")).isZero();
    }

    @Test void topLevelFieldsEvidenceAndIdempotencyHeaderAreValidated() throws Exception {
        ObjectNode base = mapper.valueToTree(input(Map.of("year", 2021)));
        for (ObjectNode payload : List.of(base.deepCopy().put("accountId", "attempted-owner-injection"), base.deepCopy().put("reason", " "),
                base.deepCopy().put("baseRevision", "bad"), base.deepCopy().put("workId", "bad/id"), base.deepCopy().put("reason", 123))) {
            mvc.perform(submitRequest(payload, UUID.randomUUID().toString(), owner)).andExpect(status().isUnprocessableEntity());
        }
        for (String evidence : List.of("[]", "[{\"sourceId\":\"review-source-two\",\"locator\":\"page\",\"note\":\"test\"}]",
                "[{\"sourceId\":\"review-source-one\",\"locator\":\"\",\"note\":\"test\"}]",
                "[{\"sourceId\":\"review-source-one\",\"locator\":\"page\",\"note\":\"test\",\"url\":\"http://127.0.0.1\"}]",
                "[null]")) {
            ObjectNode payload = base.deepCopy(); payload.set("evidence", mapper.readTree(evidence));
            mvc.perform(submitRequest(payload, UUID.randomUUID().toString(), owner)).andExpect(status().isUnprocessableEntity());
        }
        ObjectNode duplicates = base.deepCopy(); duplicates.withArray("evidence").add(duplicates.withArray("evidence").get(0).deepCopy());
        mvc.perform(submitRequest(duplicates, "duplicate-source", owner)).andExpect(status().isUnprocessableEntity());
        mvc.perform(submitRequest(base, null, owner)).andExpect(status().isUnprocessableEntity());
        mvc.perform(submitRequest(base, "bad key", owner)).andExpect(status().isUnprocessableEntity());
        assertThat(count("correction_proposals")).isZero();
    }

    @Test void workChangeInvalidatesSubmissionAndApprovalWithoutOverwritingNewData() throws Exception {
        Submission input = input(Map.of("year", 2021));
        Correction pending = submit(input, "before-import");
        ObjectNode changed = mapper.valueToTree(fixture());
        ((ObjectNode) changed.withArray("works").get(0)).put("title", "Imported new title");
        catalogue.importDataset(mapper.treeToValue(changed, Dataset.class), null);
        assertCode(() -> submit(input, "after-import"), "CORRECTION_STALE");
        assertCode(() -> reviews.review(pending.id(), new Decision("approve", "Attempt stale approval")), "CORRECTION_STALE");
        assertThat(reviews.inspect(pending.id()).get("stale")).isEqualTo(true);
        assertThat(catalogue.detail(WORK).get("title")).isEqualTo("Imported new title");
        assertThat(count("catalogue_changes")).isZero();
        assertThat(reviews.review(pending.id(), new Decision("reject", "Outdated proposal")).status()).isEqualTo("rejected");
    }

    @Test void sourceOnlyEditInvalidatesPendingReviewAndPreservesSubmittedEvidence() throws Exception {
        Correction proposal = submit(input(Map.of("year", 2021)), "source-stale");
        ObjectNode changed = mapper.valueToTree(fixture());
        ((ObjectNode) changed.withArray("sources").get(0)).put("notes", "A later synthetic source revision");
        var imported = catalogue.importDataset(mapper.treeToValue(changed, Dataset.class), null);
        assertThat(imported.updated()).isZero();
        assertCode(() -> reviews.review(proposal.id(), new Decision("approve", "Attempt stale evidence approval")), "CORRECTION_STALE");
        assertThat(reviews.owned(owner.session().user().id(), proposal.id()).evidence()).isEqualTo(proposal.evidence());
        assertThat(proposal.evidence().getFirst().source().notes()).doesNotContain("later");
    }

    @Test void pendingLimitAndPaginationAreEnforcedAtomically() {
        var input = input(Map.of("year", 2021));
        Correction first = submit(input, "pending-0");
        for (int i = 1; i < 20; i++) submit(input, "pending-" + i);
        assertCode(() -> submit(input, "pending-excess"), "CORRECTION_LIMIT");
        assertThat(submit(input, "pending-0").id()).isEqualTo(first.id());
        var page = reviews.list(owner.session().user().id(), "pending", 7, 14);
        assertThat(page.get("total")).isEqualTo(20L);
        assertThat((List<?>) page.get("items")).hasSize(6);
        reviews.review(first.id(), new Decision("reject", "Insufficient evidence"));
        assertThat(submit(input, "pending-now-allowed").status()).isEqualTo("pending");
        assertThat(reviews.list(owner.session().user().id(), "rejected", 20, 0).get("total")).isEqualTo(1L);
    }

    @Test void concurrentIdenticalReviewCreatesOneChangeAndReturnsOneDecision() throws Exception {
        var proposal = submit(input(Map.of("year", 2021)), "concurrent-one");
        var decision = new Decision("approve", "Verified synthetic evidence");
        try (var pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
            Callable<Correction> task = () -> { ready.countDown(); start.await(); return reviews.review(proposal.id(), decision); };
            Future<Correction> first = pool.submit(task), second = pool.submit(task);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue(); start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS)).isEqualTo(second.get(10, TimeUnit.SECONDS));
        }
        assertThat(count("catalogue_changes")).isEqualTo(1);
    }

    @Test void concurrentCompetingProposalsCannotOverwriteEachOther() throws Exception {
        var first = submit(input(Map.of("year", 2021)), "compete-one");
        var second = submit(input(Map.of("year", 2022)), "compete-two");
        try (var pool = Executors.newFixedThreadPool(2)) {
            CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
            var futures = List.of(first, second).stream().map(proposal -> pool.submit(() -> {
                ready.countDown(); start.await();
                try { return reviews.review(proposal.id(), new Decision("approve", "Fixture checked")).status(); }
                catch (ApiException e) { return e.code(); }
            })).toList();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue(); start.countDown();
            assertThat(List.of(futures.get(0).get(10, TimeUnit.SECONDS), futures.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("approved", "CORRECTION_STALE");
        }
        assertThat(count("catalogue_changes")).isEqualTo(1);
    }

    @Test void failedAuditInsertRollsBackCatalogueAndReviewDecisionTogether() {
        var original = catalogue.detail(WORK);
        var proposal = submit(input(Map.of("year", 2021)), "rollback-one");
        jdbc.execute("ALTER TABLE catalogue_changes ADD CONSTRAINT review_test_failure CHECK (work_id <> 'review-work-one')");
        try {
            assertThatThrownBy(() -> reviews.review(proposal.id(), new Decision("approve", "Verified fixture")))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
            assertThat(catalogue.detail(WORK)).isEqualTo(original);
            assertThat(reviews.owned(owner.session().user().id(), proposal.id()).status()).isEqualTo("pending");
            assertThat(count("catalogue_changes")).isZero();
        } finally { jdbc.execute("ALTER TABLE catalogue_changes DROP CONSTRAINT review_test_failure"); }
    }

    @Test void historyRemainsAnImmutableSnapshotAfterLaterImportsAndSourceEdits() throws Exception {
        var approved = reviews.review(submit(input(Map.of("year", 2021)), "history-one").id(), new Decision("approve", "Checked fixture"));
        var originalHistory = reviews.history(WORK, 20, 0);
        ObjectNode changed = mapper.valueToTree(fixture());
        ((ObjectNode) changed.withArray("sources").get(0)).put("notes", "Later source state");
        ((ObjectNode) changed.withArray("works").get(0)).put("year", 2025);
        catalogue.importDataset(mapper.treeToValue(changed, Dataset.class), "later-admin-import");
        assertThat(catalogue.detail(WORK).get("year")).isEqualTo(2025);
        assertThat(reviews.history(WORK, 20, 0)).isEqualTo(originalHistory);
        assertThat(reviews.owned(owner.session().user().id(), approved.id())).isEqualTo(approved);
    }

    @Test void publicAndPrivatePaginationAndReviewPayloadBoundsAreValidated() throws Exception {
        for (String query : List.of("limit=0", "limit=51", "limit=no", "offset=-1", "offset=10001")) {
            mvc.perform(get("/api/v1/works/" + WORK + "/history?" + query)).andExpect(status().isUnprocessableEntity());
            mvc.perform(get("/api/v1/admin/corrections?" + query).header("X-Admin-Token", ADMIN)).andExpect(status().isUnprocessableEntity());
        }
        mvc.perform(get("/api/v1/me/corrections?status=all").cookie(cookie(owner))).andExpect(status().isUnprocessableEntity());
        mvc.perform(get("/api/v1/works/missing/history")).andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/works/missing/review-context")).andExpect(status().isNotFound());
        var proposal = submit(input(Map.of("year", 2021)), "review-invalid");
        for (String payload : List.of("{\"decision\":\"maybe\",\"note\":\"reason\"}", "{\"decision\":\"approve\",\"note\":\" \"}",
                "{\"decision\":\"approve\",\"note\":42}", "{\"decision\":\"approve\",\"note\":\"test\",\"status\":\"approved\"}")) {
            mvc.perform(post("/api/v1/admin/corrections/" + proposal.id() + "/review").header("X-Admin-Token", ADMIN)
                    .contentType(MediaType.APPLICATION_JSON).content(payload)).andExpect(status().isUnprocessableEntity());
        }
        mvc.perform(reviewRequest(proposal.id(), "approve", "x".repeat(2001))).andExpect(status().isUnprocessableEntity());
    }

    @Test void requestBodyLimitsRejectOversizedAndUntrustedLengthBodies() throws Exception {
        mvc.perform(submitRequest(input(Map.of("intro", "x".repeat(33 * 1024))), "oversized", owner))
                .andExpect(status().isPayloadTooLarge());
        var proposal = submit(input(Map.of("year", 2021)), "review-large");
        mvc.perform(reviewRequest(proposal.id(), "approve", "x".repeat(17 * 1024)))
                .andExpect(status().isPayloadTooLarge());
        MockHttpServletRequest raw = new MockHttpServletRequest("POST", "/api/v1/me/corrections");
        raw.setContent(new byte[33 * 1024]);
        var unknownLength = new HttpServletRequestWrapper(raw) {
            @Override public long getContentLengthLong() { return -1; }
            @Override public int getContentLength() { return -1; }
        };
        var response = new MockHttpServletResponse();
        new RequestFilter(mapper).doFilter(unknownLength, response, (request, downstream) -> fail("Oversized body reached the controller"));
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(count("catalogue_changes")).isZero();
    }

    private AccountModels.IssuedSession register(String username) {
        return accounts.register(new AccountModels.Registration(username, "test-only-review-passphrase", null), null);
    }
    private Submission input(Object fields) {
        return new Submission(WORK, reviews.context(WORK).baseRevision(), mapper.valueToTree(fields), "private-reader-reason",
                List.of(new EvidenceInput("review-source-one", "Synthetic metadata heading", "Original explanation of this test fixture correction.")));
    }
    private Correction submit(Submission input, String key) { return reviews.submit(owner.session().user().id(), input, key); }
    private MockHttpServletRequestBuilder submitRequest(Object input, String key, AccountModels.IssuedSession user) throws Exception {
        var request = post("/api/v1/me/corrections").header("Origin", ORIGIN).header("X-CSRF-Token", user.session().csrfToken())
                .cookie(cookie(user)).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(input));
        if (key != null) request.header("Idempotency-Key", key); return request;
    }
    private MockHttpServletRequestBuilder reviewRequest(String id, String decision, String note) throws Exception {
        return post("/api/v1/admin/corrections/" + id + "/review").header("X-Admin-Token", ADMIN)
                .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(new Decision(decision,note)));
    }
    private static Cookie cookie(AccountModels.IssuedSession session) { return new Cookie(AccountSecurity.COOKIE_NAME, session.cookieToken()); }
    private int count(String table) { return Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)); }
    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable task, String code) {
        assertThatThrownBy(task).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
    }
    private Dataset fixture() {
        var source = new Source("review-source-one", "Synthetic review test source", "https://example.com/review-test", "publisher", "2026-10-20",
                new Permissions(true,false,false,false), "Synthetic fixture, not a publication claim");
        var other = new Source("review-source-two", "Unrelated synthetic source", "https://example.com/unrelated-test", "official", "2026-10-20",
                new Permissions(true,false,false,false), "Unrelated fixture");
        var entity = new Entity("review-entity", "测试人物", "Test character", "character", List.of(), List.of("40k"));
        var edition = new Edition("review-edition", "en", "Synthetic review title", "Test publisher", null, null, "verified", List.of(source.id()), "external", source.url());
        var work = new Work(WORK, "Synthetic review title", "测试工作译名", "working", "40k", "Test Author", "Test Series", 1.0, "novel", 2020,
                "Synthetic bibliographic fixture.", "bibliographic", List.of("existing alias"), false, false, List.of(source.id()),
                List.of(new Relation(entity.id(),"protagonist",List.of(source.id()),"source_checked")), List.of(edition));
        return new Dataset(1,"review-test-v1",List.of(source,other),List.of(entity),List.of(work));
    }
}
