package com.loreatlas.catalog;

import static com.loreatlas.catalog.Models.*;
import static com.loreatlas.catalog.AccountModels.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Import(SqlCountingConfiguration.class)
@ContextConfiguration(initializers = CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class AccountIntegrationTest {
    private static final String ORIGIN = "http://localhost:3000";
    // Synthetic test fixture, never a credential for a deployed user.
    private static final String PASSWORD = "test-only-passphrase-42";
    private static final ObjectMapper STUB_MAPPER = new ObjectMapper();
    private static final AtomicReference<String> STUB_MODE = new AtomicReference<>("ok");
    private static final AtomicReference<JsonNode> CAPTURED_BODY = new AtomicReference<>();
    private static final AtomicReference<Map<String,List<String>>> CAPTURED_HEADERS = new AtomicReference<>();
    private static final AtomicReference<String> CUSTOM_RESPONSE = new AtomicReference<>();
    private static final AtomicInteger CALLS = new AtomicInteger();
    private static final ExecutorService STUB_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final HttpServer STUB = startStub();

    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("account.agent-url", () -> "http://127.0.0.1:" + STUB.getAddress().getPort());
        registry.add("account.agent-timeout-ms", () -> 1000);
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired CatalogueService catalogue;
    @Autowired AccountService accounts;
    @Autowired AccountSecurity security;
    @Autowired AuthRateLimiter limiter;
    @Autowired PasswordHasher passwords;
    @Autowired BookshelfService shelves;

    @BeforeEach void reset() {
        jdbc.update("DELETE FROM catalogue_changes"); jdbc.update("DELETE FROM correction_proposals");
        jdbc.update("DELETE FROM accounts");
        jdbc.update("DELETE FROM auth_rate_buckets");
        jdbc.update("DELETE FROM works"); jdbc.update("DELETE FROM entities"); jdbc.update("DELETE FROM sources");
        jdbc.update("DELETE FROM import_jobs"); jdbc.update("DELETE FROM catalogue_metadata");
        catalogue.importDataset(fixture(0, 4), null);
        STUB_MODE.set("ok"); CALLS.set(0); CAPTURED_BODY.set(null); CAPTURED_HEADERS.set(null); CUSTOM_RESPONSE.set(null);
    }

    @AfterAll static void stopStub() { STUB.stop(0); STUB_EXECUTOR.shutdownNow(); }

    @Test void registrationPersistsSaltedPasswordHashedCookieAndAbsoluteSession() throws Exception {
        MvcResult result = mvc.perform(post("/api/v1/auth/register").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("username", "  Alice_42  ", "password", PASSWORD, "displayName", "读者甲"))))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.user.username").value("alice_42")).andExpect(jsonPath("$.user.displayName").value("读者甲"))
                .andReturn();
        Identity user = identity(result);
        String cookie = result.getResponse().getHeader("Set-Cookie");
        assertThat(cookie).contains("HttpOnly", "SameSite=Lax", "Path=/api/v1", "Max-Age=604800").doesNotContain("Domain=", "Secure");
        assertThat(user.cookie().getValue()).matches("[A-Za-z0-9_-]{43}");
        assertThat(user.csrf()).matches("[A-Za-z0-9_-]{43}").isNotEqualTo(user.cookie().getValue());
        String hash = jdbc.queryForObject("SELECT password_hash FROM accounts WHERE id=?", String.class, user.id());
        assertThat(hash).startsWith("pbkdf2-sha256$600000$").doesNotContain(PASSWORD);
        String storedToken = jdbc.queryForObject("SELECT token_hash FROM account_sessions WHERE account_id=?", String.class, user.id());
        assertThat(storedToken).isEqualTo(AccountService.digest(user.cookie().getValue())).isNotEqualTo(user.cookie().getValue());
        Duration lifetime = jdbc.queryForObject("SELECT created_at,expires_at FROM account_sessions WHERE account_id=?",
                (rs, n) -> Duration.between(rs.getObject("created_at", OffsetDateTime.class), rs.getObject("expires_at", OffsetDateTime.class)), user.id());
        assertThat(lifetime).isEqualTo(Duration.ofDays(7));
        // A completely new service object resolves the same bearer token from the DB, with no in-memory session state.
        var reopened = new AccountService(jdbc, passwords).resolve(user.cookie().getValue());
        assertThat(reopened.user().id()).isEqualTo(user.id());
        mvc.perform(get("/api/v1/auth/session").cookie(user.cookie())).andExpect(status().isOk()).andExpect(jsonPath("$.user.id").value(user.id()));
    }

    @Test void passwordWhitespaceIsSignificantAndUnknownLoginUsesGenericFailure() throws Exception {
        String spaced = "  significant password  ";
        register("whitespace", spaced);
        MvcResult wrong = mvc.perform(loginRequest("whitespace", spaced.strip())).andExpect(status().isUnauthorized()).andReturn();
        MvcResult absent = mvc.perform(loginRequest("not_registered", spaced.strip())).andExpect(status().isUnauthorized()).andReturn();
        assertThat(mapper.readTree(wrong.getResponse().getContentAsString()).path("error"))
                .isEqualTo(mapper.readTree(absent.getResponse().getContentAsString()).path("error"));
        mvc.perform(loginRequest("WHITESPACE", spaced)).andExpect(status().isOk());
        String firstHash = jdbc.queryForObject("SELECT password_hash FROM accounts WHERE username='whitespace'", String.class);
        register("second_reader", spaced);
        String secondHash = jdbc.queryForObject("SELECT password_hash FROM accounts WHERE username='second_reader'", String.class);
        assertThat(firstHash).isNotEqualTo(secondHash);
    }

    @Test void authValidationRejectsExtraFieldsWrongMediaAndOversizedBodies() throws Exception {
        for (String username : List.of("ab", "x".repeat(33), "bad-name", "中文用户"))
            mvc.perform(loginRequest(username, PASSWORD)).andExpect(status().isBadRequest());
        for (String password : List.of("short", "x".repeat(129)))
            mvc.perform(loginRequest("valid_reader", password)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/auth/register").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("username", "valid_reader", "password", PASSWORD, "displayName", "x".repeat(41)))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/auth/register").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("username", "valid_reader", "password", PASSWORD, "userId", "forged"))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/auth/login").header("Origin", ORIGIN).contentType(MediaType.TEXT_PLAIN)
                .content("username=valid_reader&password=not-a-real-credential"))
                .andExpect(status().isUnsupportedMediaType()).andExpect(jsonPath("$.error.code").value("UNSUPPORTED_MEDIA_TYPE"));
        mvc.perform(post("/api/v1/auth/login").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content("x".repeat(8193)))
                .andExpect(status().isPayloadTooLarge());
        register("valid_reader");
        mvc.perform(post("/api/v1/auth/register").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("username", "VALID_READER", "password", PASSWORD))))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("USERNAME_TAKEN"));
    }

    @Test void allMutationsRequireExactOriginAndAuthenticatedRequestsRequireCsrf() throws Exception {
        for (String origin : List.of("https://evil.invalid", ORIGIN + ".evil.invalid", ORIGIN + "/", "null"))
            mvc.perform(post("/api/v1/auth/login").header("Origin", origin).contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("username", "reader", "password", PASSWORD)))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("username", "reader", "password", PASSWORD))))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("ORIGIN_FORBIDDEN"));
        Identity user = register("reader");
        mvc.perform(put("/api/v1/me/shelf/work-000").cookie(user.cookie()).header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"read\",\"expectedVersion\":0}"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.error.code").value("CSRF_INVALID"));
        mvc.perform(put("/api/v1/me/shelf/work-000").cookie(user.cookie()).header("Origin", ORIGIN).header("X-CSRF-Token", "x".repeat(43))
                .contentType(MediaType.APPLICATION_JSON).content("{\"status\":\"read\",\"expectedVersion\":0}"))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/auth/logout").cookie(user.cookie()).header("Origin", ORIGIN)).andExpect(status().isForbidden());
        mvc.perform(loginRequest("reader", PASSWORD).cookie(user.cookie())).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/me/recommendations").cookie(user.cookie()).header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"40k\"}"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/me/shelf").header("X-CSRF-Token", user.csrf())).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/auth/session").cookie(user.cookie()).header("Origin", "https://evil.invalid"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bookshelf_items", Integer.class)).isZero();
    }

    @Test void loginRotatesLogoutRevokesAndExpiredSessionCannotBeReplayed() throws Exception {
        Identity original = register("reader");
        Identity rotated = identity(mvc.perform(loginRequest("reader", PASSWORD).cookie(original.cookie()).header("X-CSRF-Token", original.csrf()))
                .andExpect(status().isOk()).andReturn());
        assertThat(rotated.cookie().getValue()).isNotEqualTo(original.cookie().getValue());
        mvc.perform(get("/api/v1/auth/session").cookie(original.cookie())).andExpect(jsonPath("$.user").isEmpty());
        mvc.perform(get("/api/v1/me/shelf").cookie(original.cookie())).andExpect(status().isUnauthorized());
        MvcResult logout = mvc.perform(authorize(post("/api/v1/auth/logout"), rotated)).andExpect(status().isNoContent()).andReturn();
        assertThat(logout.getResponse().getHeader("Set-Cookie")).contains("Max-Age=0", "HttpOnly", "SameSite=Lax", "Path=/api/v1");
        mvc.perform(get("/api/v1/me/shelf").cookie(rotated.cookie())).andExpect(status().isUnauthorized());
        Identity expiring = identity(mvc.perform(loginRequest("reader", PASSWORD)).andExpect(status().isOk()).andReturn());
        jdbc.update("UPDATE account_sessions SET created_at=?,expires_at=? WHERE token_hash=?", OffsetDateTime.now().minusDays(8),
                OffsetDateTime.now().minusSeconds(1), AccountService.digest(expiring.cookie().getValue()));
        mvc.perform(get("/api/v1/auth/session").cookie(expiring.cookie())).andExpect(status().isOk()).andExpect(jsonPath("$.user").isEmpty());
        mvc.perform(get("/api/v1/me/shelf").cookie(expiring.cookie())).andExpect(status().isUnauthorized());
    }

    @Test void invalidAndDuplicateCookiesCannotAuthenticateAndSecureFlagIsConfigurable() throws Exception {
        Identity user = register("reader");
        mvc.perform(get("/api/v1/me/shelf").cookie(new Cookie(AccountSecurity.COOKIE_NAME, AccountService.digest(user.cookie().getValue()))))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/me/shelf").cookie(user.cookie(), new Cookie(AccountSecurity.COOKIE_NAME, "x".repeat(43))))
                .andExpect(status().isUnauthorized());
        var request = new MockHttpServletRequest(); request.addHeader("Origin", ORIGIN);
        var secureController = new AuthController(accounts, security, limiter, true);
        var response = secureController.register(new Registration("secure_reader", PASSWORD, null), request);
        assertThat(response.getHeaders().getFirst("Set-Cookie")).contains("; Secure", "; HttpOnly").doesNotContain("Domain=");
    }

    @Test void failedLoginsCommitRateCountersEvenWhenAuthenticationTransactionRollsBack() throws Exception {
        for (int attempt = 0; attempt < 10; attempt++)
            mvc.perform(loginRequest("missing_reader", PASSWORD)).andExpect(status().isUnauthorized());
        mvc.perform(loginRequest("missing_reader", PASSWORD)).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.error.code").value("AUTH_RATE_LIMITED")).andExpect(header().string("Cache-Control", "no-store"));
        assertThat(jdbc.queryForObject("SELECT attempts FROM auth_rate_buckets WHERE bucket_key=?", Integer.class,
                "user:" + AccountService.digest("missing_reader"))).isEqualTo(10);
        // Counters survive a new limiter instance; they are not process-local cache entries.
        assertThatThrownBy(() -> new AuthRateLimiter(jdbc).consume("missing_reader", "127.0.0.1"))
                .isInstanceOf(ApiException.class).extracting(e -> ((ApiException)e).status()).isEqualTo(429);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM accounts", Integer.class)).isZero();
    }

    @Test void concurrentRegistrationKeepsOneCanonicalUsername() throws Exception {
        List<Integer> results = concurrently(() -> mvc.perform(post("/api/v1/auth/register").header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("username", "same_reader", "password", PASSWORD))))
                .andReturn().getResponse().getStatus(),
                () -> mvc.perform(post("/api/v1/auth/register").header("Origin", ORIGIN)
                .contentType(MediaType.APPLICATION_JSON).content(json(Map.of("username", "SAME_READER", "password", PASSWORD))))
                .andReturn().getResponse().getStatus());
        assertThat(results).containsExactlyInAnyOrder(201, 409);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM accounts", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_sessions", Integer.class)).isEqualTo(1);
    }

    @Test void shelvesArePrivateAndOwnershipNeverComesFromTheBody() throws Exception {
        Identity alice = register("alice"); Identity bob = register("bob");
        putItem(alice, "work-000", "read", 0);
        mvc.perform(get("/api/v1/me/shelf").cookie(bob.cookie())).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(authorize(put("/api/v1/me/shelf/work-000"), bob).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"want\",\"expectedVersion\":1}"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
        mvc.perform(authorize(delete("/api/v1/me/shelf/work-000").param("expectedVersion", "1"), bob)).andExpect(status().isNoContent());
        mvc.perform(authorize(put("/api/v1/me/shelf/work-000"), bob).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("status", "want", "expectedVersion", 0, "accountId", alice.id()))))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/me/shelf").cookie(alice.cookie())).andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].status").value("read"));
        putItem(bob, "work-000", "want", 0);
        mvc.perform(get("/api/v1/me/shelf").cookie(bob.cookie())).andExpect(jsonPath("$.items[0].status").value("want"));
    }

    @Test void shelfValidationRejectsUnknownWorksMalformedVersionsAndUnknownStatuses() throws Exception {
        Identity user = register("reader");
        for (String body : List.of("{\"status\":\"unknown\",\"expectedVersion\":0}", "{\"status\":\"read\"}",
                "{\"status\":\"read\",\"expectedVersion\":-1}", "{\"status\":\"read\",\"expectedVersion\":0.5}",
                "{\"status\":\"read\",\"expectedVersion\":\"0\"}"))
            mvc.perform(authorize(put("/api/v1/me/shelf/work-000"), user).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        mvc.perform(authorize(put("/api/v1/me/shelf/unknown"), user).contentType(MediaType.APPLICATION_JSON)
                .content("{\"status\":\"read\",\"expectedVersion\":0}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("WORK_NOT_FOUND"));
        mvc.perform(authorize(delete("/api/v1/me/shelf/work-000"), user)).andExpect(status().isBadRequest());
        mvc.perform(authorize(delete("/api/v1/me/shelf/work-000").param("expectedVersion", "0"), user)).andExpect(status().isBadRequest());
        mvc.perform(authorize(delete("/api/v1/me/shelf/unknown").param("expectedVersion", "1"), user)).andExpect(status().isNotFound());
    }

    @Test void concurrentUpdatesUseCompareAndSwapAndReturnOneConflict() throws Exception {
        Identity user = register("reader");
        long version = putItem(user, "work-000", "want", 0).path("version").asLong();
        var results = concurrently(() -> updateStatus(user, "work-000", "read", version),
                () -> updateStatus(user, "work-000", "reading", version));
        assertThat(results).containsExactlyInAnyOrder(200, 409);
        assertThat(jdbc.queryForObject("SELECT version FROM bookshelf_items WHERE account_id=?", Long.class, user.id())).isGreaterThan(version);
    }

    @Test void deleteAndRecreateCannotReuseAStaleVersion() throws Exception {
        Identity user = register("reader");
        long original = putItem(user, "work-000", "read", 0).path("version").asLong();
        mvc.perform(authorize(delete("/api/v1/me/shelf/work-000").param("expectedVersion", String.valueOf(original)), user)).andExpect(status().isNoContent());
        mvc.perform(authorize(delete("/api/v1/me/shelf/work-000").param("expectedVersion", String.valueOf(original)), user)).andExpect(status().isNoContent());
        long recreated = putItem(user, "work-000", "want", 0).path("version").asLong();
        assertThat(recreated).isGreaterThan(original);
        assertThat(updateStatus(user, "work-000", "read", original)).isEqualTo(409);
        mvc.perform(authorize(delete("/api/v1/me/shelf/work-000").param("expectedVersion", String.valueOf(original)), user))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("VERSION_CONFLICT"));
        mvc.perform(get("/api/v1/me/shelf").cookie(user.cookie())).andExpect(jsonPath("$.items[0].status").value("want"));
    }

    @Test void importPreservesServerStatusIsRepeatableAndRejectsWholeInvalidBatch() throws Exception {
        Identity user = register("reader");
        long version = putItem(user, "work-000", "read", 0).path("version").asLong();
        String batch = json(new ShelfImport(List.of(new ImportItem("work-000", "want"), new ImportItem("work-001", "reading"))));
        mvc.perform(authorize(post("/api/v1/me/shelf/import"), user).contentType(MediaType.APPLICATION_JSON).content(batch))
                .andExpect(status().isOk()).andExpect(jsonPath("$.created").value(1)).andExpect(jsonPath("$.preserved").value(1)).andExpect(jsonPath("$.total").value(2));
        mvc.perform(authorize(post("/api/v1/me/shelf/import"), user).contentType(MediaType.APPLICATION_JSON).content(batch))
                .andExpect(status().isOk()).andExpect(jsonPath("$.created").value(0)).andExpect(jsonPath("$.preserved").value(2));
        assertThat(jdbc.queryForObject("SELECT status FROM bookshelf_items WHERE account_id=? AND work_id='work-000'", String.class, user.id())).isEqualTo("read");
        assertThat(jdbc.queryForObject("SELECT version FROM bookshelf_items WHERE account_id=? AND work_id='work-000'", Long.class, user.id())).isEqualTo(version);
        mvc.perform(authorize(post("/api/v1/me/shelf/import"), user).contentType(MediaType.APPLICATION_JSON)
                .content(json(new ShelfImport(List.of(new ImportItem("work-002", "want"), new ImportItem("absent-work", "read"))))))
                .andExpect(status().isNotFound());
        mvc.perform(authorize(post("/api/v1/me/shelf/import"), user).contentType(MediaType.APPLICATION_JSON)
                .content(json(new ShelfImport(List.of(new ImportItem("work-002", "want"), new ImportItem("work-002", "read"))))))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/me/shelf").cookie(user.cookie())).andExpect(jsonPath("$.total").value(2));
    }

    @Test void concurrentImportsEnforceCapacityInsideTheAccountLock() throws Exception {
        catalogue.importDataset(fixture(0, 500), null);
        catalogue.importDataset(fixture(500, 2), null);
        Identity user = register("reader");
        shelves.importItems(user.id(), new ShelfImport(IntStream.range(0, 499).mapToObj(i -> new ImportItem(workId(i), "want")).toList()));
        var results = concurrently(() -> importStatus(user, List.of(new ImportItem("work-499", "read"))),
                () -> importStatus(user, List.of(new ImportItem("work-500", "reading"))));
        assertThat(results).containsExactlyInAnyOrder(200, 422);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bookshelf_items WHERE account_id=?", Integer.class, user.id())).isEqualTo(500);
        mvc.perform(authorize(post("/api/v1/me/shelf/import"), user).contentType(MediaType.APPLICATION_JSON)
                .content(json(new ShelfImport(List.of(new ImportItem("work-000", "read"), new ImportItem("work-501", "read"))))))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.error.code").value("SHELF_CAPACITY_EXCEEDED"));
        assertThat(jdbc.queryForObject("SELECT status FROM bookshelf_items WHERE account_id=? AND work_id='work-000'", String.class, user.id())).isEqualTo("want");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bookshelf_items WHERE account_id=? AND work_id='work-501'", Integer.class, user.id())).isZero();
    }

    @Test void aHundredShelfItemsAreHydratedWithinABoundedQueryBudget() throws Exception {
        catalogue.importDataset(fixture(0, 100), null);
        Identity user = register("reader");
        shelves.importItems(user.id(), new ShelfImport(IntStream.range(0, 100).mapToObj(i -> new ImportItem(workId(i), "want")).toList()));
        SqlCountingConfiguration.EXECUTIONS.set(0);
        mvc.perform(get("/api/v1/me/shelf").cookie(user.cookie())).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(100)).andExpect(jsonPath("$.items[0].work.entities[0].name").value("测试人物"))
                .andExpect(jsonPath("$.items[0].work.editions.length()").value(1));
        assertThat(SqlCountingConfiguration.EXECUTIONS.get()).as("Session lookup + shelf rows + seven catalogue queries").isBetween(1, 10);
        var reopened = new BookshelfService(jdbc, catalogue);
        assertThat(reopened.list(user.id()).get("total")).isEqualTo(100);
    }

    @Test void recommendationProxyUsesCurrentAccountAndNeverForwardsIdentityOrCredentials() throws Exception {
        Identity alice = register("alice"); Identity bob = register("bob");
        putItem(alice, "work-000", "read", 0); putItem(bob, "work-001", "read", 0);
        mvc.perform(authorize(post("/api/v1/me/recommendations"), alice).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"40k\",\"category\":\"40k\",\"entityId\":\"entity-test\",\"excludeWorkIds\":[\"work-002\",\"work-000\"]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.mode").value("catalogue_workflow"));
        JsonNode sent = CAPTURED_BODY.get();
        assertThat(sent.path("excludeWorkIds")).hasSize(2);
        assertThat(sent.path("excludeWorkIds").toString()).contains("work-000", "work-002").doesNotContain("work-001");
        assertThat(sent.path("entityId").asText()).isEqualTo("entity-test");
        assertThat(sent.path("strategy").asText()).isEqualTo("baseline");
        assertThat(sent.toString()).doesNotContain(alice.id(), bob.id(), alice.cookie().getValue(), alice.csrf(), "excludeRead", "accountId", "userId");
        assertThat(CAPTURED_HEADERS.get().keySet()).noneMatch(name -> Set.of("cookie", "authorization", "x-csrf-token").contains(name.toLowerCase(Locale.ROOT)));
        mvc.perform(authorize(post("/api/v1/me/recommendations"), alice).contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\":\"40k\",\"excludeRead\":false,\"excludeWorkIds\":[\"work-002\"]}"))
                .andExpect(status().isOk());
        assertThat(CAPTURED_BODY.get().path("excludeWorkIds").toString()).isEqualTo("[\"work-002\"]");
    }

    @Test void recommendationExclusionUnionIsBoundedAndUnknownFieldsCannotSelectAnotherAccount() throws Exception {
        Identity user = register("reader");
        putItem(user, "work-000", "read", 0);
        List<String> ids = IntStream.range(0, 500).mapToObj(i -> "excluded-" + i).toList();
        mvc.perform(authorize(post("/api/v1/me/recommendations"), user).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("query", "40k", "excludeWorkIds", ids))))
                .andExpect(status().isUnprocessableEntity()).andExpect(jsonPath("$.error.code").value("EXCLUSION_CAPACITY_EXCEEDED"));
        assertThat(CALLS.get()).isZero();
        var exactly500 = new ArrayList<>(ids.subList(0, 499)); exactly500.add("work-000");
        mvc.perform(authorize(post("/api/v1/me/recommendations"), user).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("query", "40k", "excludeWorkIds", exactly500))))
                .andExpect(status().isOk());
        assertThat(CAPTURED_BODY.get().path("excludeWorkIds")).hasSize(500);
        for (Map<String,Object> body : List.<Map<String,Object>>of(Map.of("query", "40k", "userId", "forged"),
                Map.of("query", "40k", "agentUrl", "http://169.254.169.254"), Map.of("query", "40k", "limit", 6),
                Map.of("query", "40k", "excludeWorkIds", List.of("bad/id"))))
            mvc.perform(authorize(post("/api/v1/me/recommendations"), user).contentType(MediaType.APPLICATION_JSON).content(json(body)))
                    .andExpect(status().isBadRequest());
    }

    @Test void providerErrorsAreVisibleSanitizedAndRedirectsAreNotFollowed() throws Exception {
        Identity user = register("reader");
        STUB_MODE.set("unavailable");
        MvcResult unavailable = mvc.perform(recommend(user)).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("AGENT_UNAVAILABLE")).andReturn();
        assertThat(unavailable.getResponse().getContentAsString()).doesNotContain("provider-private-detail", user.cookie().getValue());
        STUB_MODE.set("invalid-json");
        mvc.perform(recommend(user)).andExpect(status().isBadGateway()).andExpect(jsonPath("$.error.code").value("AGENT_RESPONSE_INVALID"));
        STUB_MODE.set("redirect"); CALLS.set(0);
        mvc.perform(recommend(user)).andExpect(status().isBadGateway());
        assertThat(CALLS.get()).isEqualTo(1);
    }

    @Test void providerBodyIsBoundedEvenForChunkedResponses() throws Exception {
        Identity user = register("reader"); STUB_MODE.set("oversized");
        mvc.perform(recommend(user)).andExpect(status().isBadGateway()).andExpect(jsonPath("$.error.code").value("AGENT_RESPONSE_INVALID"));
    }

    @Test void providerDeadlineIncludesStalledResponseBody() throws Exception {
        Identity user = register("reader"); STUB_MODE.set("stalled-body");
        long start = System.nanoTime();
        mvc.perform(recommend(user)).andExpect(status().isGatewayTimeout()).andExpect(jsonPath("$.error.code").value("AGENT_TIMEOUT"));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(3500));
    }

    @Test void providerCannotReturnAnExcludedReadWork() throws Exception {
        Identity user = register("reader"); putItem(user, "work-000", "read", 0);
        ObjectNode result = goodResponse(STUB_MAPPER.createObjectNode());
        ObjectNode item = result.withArray("items").addObject(); item.set("work", mapper.valueToTree(catalogue.byIds(List.of("work-000")).get("work-000")));
        item.put("reason", "Synthetic provider response"); item.putArray("evidenceIds").add("source-test");
        CUSTOM_RESPONSE.set(result.toString()); STUB_MODE.set("custom");
        mvc.perform(recommend(user)).andExpect(status().isBadGateway()).andExpect(jsonPath("$.error.code").value("AGENT_RESPONSE_INVALID"));
    }

    @Test void everyStrategyIsForwardedWithoutIdentityAndMatchingTelemetryIsAccepted() throws Exception {
        Identity user = register("strategy_reader");
        STUB_MODE.set("custom");
        for (String strategy : List.of("baseline", "bm25", "hybrid", "rerank", "agent")) {
            ObjectNode response = telemetryResponse(strategy);
            if (strategy.equals("baseline")) {
                ObjectNode item = response.withArray("items").addObject();
                item.set("work", mapper.valueToTree(catalogue.byIds(List.of("work-000")).get("work-000")));
                item.put("reason", "Synthetic baseline fixture"); item.putArray("evidenceIds").add("source-test");
                // Pydantic emits an optional, absent ranking block as JSON null.
                item.putNull("retrieval");
            }
            CUSTOM_RESPONSE.set(response.toString());
            mvc.perform(strategyRequest(user, strategy)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.strategy").value(strategy));
            JsonNode sent = CAPTURED_BODY.get();
            assertThat(sent.path("strategy").asText()).isEqualTo(strategy);
            assertThat(sent.size()).isEqualTo(7);
            assertThat(sent.toString()).doesNotContain(user.id(), user.csrf(), user.cookie().getValue(), "excludeRead");
        }
    }

    @Test void invalidStrategiesAreRejectedBeforeCallingTheProvider() throws Exception {
        Identity user = register("strategy_reader");
        for (Object strategy : List.of("", "RERANK", "vector", "http://example.com", true, 2, Map.of("action", "agent"))) {
            mvc.perform(authorize(post("/api/v1/me/recommendations"), user).contentType(MediaType.APPLICATION_JSON)
                    .content(json(Map.of("query", "40k", "strategy", strategy)))).andExpect(status().isBadRequest());
        }
        assertThat(CALLS.get()).isZero();
    }

    @Test void nonBaselineResponsesCannotDowngradeOrClaimAMismatchedPlanner() throws Exception {
        Identity user = register("strategy_reader"); STUB_MODE.set("custom");
        ObjectNode missing = goodResponse(STUB_MAPPER.createObjectNode());
        ObjectNode wrongMode = telemetryResponse("rerank"); wrongMode.put("mode", "catalogue_workflow");
        ObjectNode wrongStrategy = telemetryResponse("hybrid");
        ObjectNode wrongPlanner = telemetryResponse("rerank"); ((ObjectNode)wrongPlanner.path("execution")).put("planner", "llm");
        ObjectNode fakeCalls = telemetryResponse("rerank"); ((ObjectNode)fakeCalls.path("execution")).put("modelCalls", 1);
        ObjectNode partial = telemetryResponse("rerank"); partial.remove("trace");
        for (ObjectNode response : List.of(missing, wrongMode, wrongStrategy, wrongPlanner, fakeCalls, partial)) {
            CUSTOM_RESPONSE.set(response.toString());
            mvc.perform(strategyRequest(user, "rerank")).andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.error.code").value("AGENT_RESPONSE_INVALID"));
        }
        ObjectNode policy = telemetryResponse("agent"); ((ObjectNode)policy.path("execution")).put("modelCalls", 1);
        CUSTOM_RESPONSE.set(policy.toString());
        mvc.perform(strategyRequest(user, "agent")).andExpect(status().isBadGateway());
        ObjectNode llm = telemetryResponse("agent");
        ((ObjectNode)llm.path("execution")).put("planner", "llm").put("modelCalls", 3).put("stopReason", "budget");
        CUSTOM_RESPONSE.set(llm.toString());
        mvc.perform(strategyRequest(user, "agent")).andExpect(status().isOk());
    }

    @Test void executionTraceAndRankingScoresRejectOverflowNonFiniteAndInvalidTelemetry() throws Exception {
        Identity user = register("strategy_reader"); STUB_MODE.set("custom");
        ObjectNode valid = telemetryResponse("rerank");
        ObjectNode item = valid.withArray("items").addObject();
        item.set("work", mapper.valueToTree(catalogue.byIds(List.of("work-000")).get("work-000")));
        item.put("reason", "Synthetic ranking fixture"); item.putArray("evidenceIds").add("source-test");
        ObjectNode scores = item.putObject("retrieval"); scores.putArray("channels").add("bm25");
        scores.put("bm25Score", 1.2).put("rrfScore", 0.02).put("featureScore", 2.0);
        CUSTOM_RESPONSE.set(valid.toString());
        mvc.perform(strategyRequest(user, "rerank")).andExpect(status().isOk());
        var invalid = new ArrayList<ObjectNode>();
        ObjectNode huge = valid.deepCopy(); huge.put("toolCalls", 4_294_967_296L); invalid.add(huge);
        ObjectNode models = valid.deepCopy(); ((ObjectNode)models.path("execution")).put("modelCalls", 4); invalid.add(models);
        ObjectNode candidates = valid.deepCopy(); ((ObjectNode)candidates.path("execution")).put("candidateCount", 501); invalid.add(candidates);
        ObjectNode vector = valid.deepCopy(); ((ObjectNode)vector.path("execution")).put("vectorUsed", true); invalid.add(vector);
        ObjectNode revision = valid.deepCopy(); ((ObjectNode)revision.path("execution")).put("corpusRevision", "not-a-revision"); invalid.add(revision);
        ObjectNode trace = valid.deepCopy(); ((ObjectNode)trace.path("trace").get(0)).put("sequence", 0); invalid.add(trace);
        ObjectNode elapsed = valid.deepCopy(); ((ObjectNode)elapsed.path("trace").get(0)).put("elapsedMs", -1); invalid.add(elapsed);
        ObjectNode negative = valid.deepCopy(); ((ObjectNode)negative.path("items").get(0).path("retrieval")).put("bm25Score", -1); invalid.add(negative);
        ObjectNode infinite = valid.deepCopy(); ((ObjectNode)infinite.path("items").get(0).path("retrieval")).put("rrfScore", Double.POSITIVE_INFINITY); invalid.add(infinite);
        for (ObjectNode response : invalid) {
            CUSTOM_RESPONSE.set(response.toString());
            mvc.perform(strategyRequest(user, "rerank")).andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.error.code").value("AGENT_RESPONSE_INVALID"));
        }
        CUSTOM_RESPONSE.set(valid.toString().replace("\"bm25Score\":1.2", "\"bm25Score\":1e9999"));
        mvc.perform(strategyRequest(user, "rerank")).andExpect(status().isBadGateway());
    }

    @Test void guestCatalogueStillWorksAndAnonymousSessionDoesNotCreateAnAccount() throws Exception {
        mvc.perform(get("/api/v1/auth/session")).andExpect(status().isOk()).andExpect(jsonPath("$.user").isEmpty())
                .andExpect(jsonPath("$.csrfToken").isEmpty()).andExpect(jsonPath("$.expiresAt").isEmpty());
        mvc.perform(get("/api/v1/works").param("category", "40k")).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(4));
        mvc.perform(get("/api/v1/me/shelf")).andExpect(status().isUnauthorized()).andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(post("/api/v1/me/recommendations").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"40k\"}"))
                .andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM accounts", Integer.class)).isZero();
        assertThat(CALLS.get()).isZero();
    }

    private Identity register(String username) throws Exception { return register(username, PASSWORD); }
    private Identity register(String username, String password) throws Exception {
        return identity(mvc.perform(post("/api/v1/auth/register").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("username", username, "password", password)))).andExpect(status().isCreated()).andReturn());
    }
    private Identity identity(MvcResult result) throws Exception {
        JsonNode body = mapper.readTree(result.getResponse().getContentAsString());
        String cookie = Objects.requireNonNull(result.getResponse().getHeader("Set-Cookie")).split(";", 2)[0].split("=", 2)[1];
        return new Identity(body.path("user").path("id").asText(), new Cookie(AccountSecurity.COOKIE_NAME, cookie), body.path("csrfToken").asText());
    }
    private MockHttpServletRequestBuilder loginRequest(String username, String password) throws Exception {
        return post("/api/v1/auth/login").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("username", username, "password", password)));
    }
    private MockHttpServletRequestBuilder authorize(MockHttpServletRequestBuilder builder, Identity user) {
        return builder.cookie(user.cookie()).header("Origin", ORIGIN).header("X-CSRF-Token", user.csrf());
    }
    private MockHttpServletRequestBuilder recommend(Identity user) {
        return authorize(post("/api/v1/me/recommendations"), user).contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"40k\",\"category\":\"40k\"}");
    }
    private MockHttpServletRequestBuilder strategyRequest(Identity user, String strategy) throws Exception {
        return authorize(post("/api/v1/me/recommendations"), user).contentType(MediaType.APPLICATION_JSON)
                .content(json(Map.of("query", "40k", "category", "40k", "strategy", strategy)));
    }
    private JsonNode putItem(Identity user, String workId, String status, long version) throws Exception {
        MvcResult result = mvc.perform(authorize(put("/api/v1/me/shelf/" + workId), user).contentType(MediaType.APPLICATION_JSON)
                .content(json(new ShelfChange(status, version)))).andExpect(status().isOk()).andReturn();
        return mapper.readTree(result.getResponse().getContentAsString());
    }
    private int updateStatus(Identity user, String workId, String status, long version) throws Exception {
        return mvc.perform(authorize(put("/api/v1/me/shelf/" + workId), user).contentType(MediaType.APPLICATION_JSON)
                .content(json(new ShelfChange(status, version)))).andReturn().getResponse().getStatus();
    }
    private int importStatus(Identity user, List<ImportItem> items) throws Exception {
        return mvc.perform(authorize(post("/api/v1/me/shelf/import"), user).contentType(MediaType.APPLICATION_JSON)
                .content(json(new ShelfImport(items)))).andReturn().getResponse().getStatus();
    }
    private String json(Object value) throws Exception { return mapper.writeValueAsString(value); }
    private record Identity(String id, Cookie cookie, String csrf) { @Override public String toString() { return "Identity[redacted]"; } }

    private <T> List<T> concurrently(Callable<T> first, Callable<T> second) throws Exception {
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            CountDownLatch ready = new CountDownLatch(2), start = new CountDownLatch(1);
            Future<T> left = executor.submit(() -> { ready.countDown(); start.await(); return first.call(); });
            Future<T> right = executor.submit(() -> { ready.countDown(); start.await(); return second.call(); });
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue(); start.countDown();
            return List.of(left.get(20, TimeUnit.SECONDS), right.get(20, TimeUnit.SECONDS));
        }
    }

    private static String workId(int index) { return "work-" + String.format(Locale.ROOT, "%03d", index); }
    private Dataset fixture(int start, int count) {
        Source source = new Source("source-test", "Synthetic account integration fixture", "https://example.com/account-fixture", "publisher", "2026-10-21",
                new Permissions(true, false, false, false), "Synthetic data, not a publication claim");
        Entity entity = new Entity("entity-test", "测试人物", "Test Hero", "character", List.of("测试别名"), List.of("40k"));
        List<Work> works = IntStream.range(start, start + count).mapToObj(index -> {
            String id = workId(index);
            Edition edition = new Edition("edition-" + index, "en", "Synthetic work " + index, "Test publisher", null, null,
                    "verified", List.of(source.id()), "external", source.url());
            return new Work(id, "Synthetic work " + index, "测试书目 " + index, "working", "40k", "Test author", "Synthetic test series", (double)index,
                    "novel", 2020, "Synthetic bibliographic fixture for account integration tests.", "bibliographic", List.of("测试作品 " + index),
                    false, false, List.of(source.id()), List.of(new Relation(entity.id(), "protagonist", List.of(source.id()), "source_checked")), List.of(edition));
        }).toList();
        return new Dataset(1, "account-fixture-" + start + "-" + count, List.of(source), List.of(entity), works);
    }

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(STUB_EXECUTOR); server.createContext("/", AccountIntegrationTest::respond); server.start(); return server;
        } catch (IOException e) { throw new ExceptionInInitializerError(e); }
    }
    private static void respond(HttpExchange exchange) throws IOException {
        try (exchange) {
            CALLS.incrementAndGet();
            JsonNode body = STUB_MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            CAPTURED_BODY.set(body); CAPTURED_HEADERS.set(new HashMap<>(exchange.getRequestHeaders()));
            String mode = STUB_MODE.get();
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            if (mode.equals("redirect")) {
                exchange.getResponseHeaders().set("Location", "http://127.0.0.1:" + STUB.getAddress().getPort() + "/redirected");
                exchange.sendResponseHeaders(302, -1); return;
            }
            if (mode.equals("stalled-body")) {
                exchange.sendResponseHeaders(200, 0); exchange.getResponseBody().write(' '); exchange.getResponseBody().flush();
                try { new CountDownLatch(1).await(2500, TimeUnit.MILLISECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return;
            }
            byte[] bytes = switch (mode) {
                case "unavailable" -> "provider-private-detail".getBytes(StandardCharsets.UTF_8);
                case "invalid-json" -> "{broken".getBytes(StandardCharsets.UTF_8);
                case "oversized" -> " ".repeat(2 * 1024 * 1024 + 1).getBytes(StandardCharsets.UTF_8);
                case "custom" -> CUSTOM_RESPONSE.get().getBytes(StandardCharsets.UTF_8);
                default -> STUB_MAPPER.writeValueAsBytes(goodResponse(body));
            };
            exchange.sendResponseHeaders(mode.equals("unavailable") ? 503 : 200, mode.equals("oversized") ? 0 : bytes.length);
            exchange.getResponseBody().write(bytes);
        } catch (IOException expectedDisconnect) {
            // Deliberately cancelled oversized/stalled responses can close before the test peer finishes.
        }
    }
    private static ObjectNode goodResponse(JsonNode body) {
        ObjectNode result = STUB_MAPPER.createObjectNode(); result.put("runId", UUID.randomUUID().toString());
        result.put("mode", "catalogue_workflow"); result.put("query", body.path("query").asText("40k"));
        result.set("constraints", body.isObject() ? body.deepCopy() : STUB_MAPPER.createObjectNode());
        result.putArray("items"); result.putArray("steps"); result.putArray("warnings"); result.put("elapsedMs", 1); result.put("toolCalls", 0);
        return result;
    }
    private static ObjectNode telemetryResponse(String strategy) {
        ObjectNode result = goodResponse(STUB_MAPPER.createObjectNode());
        result.put("strategy", strategy);
        result.put("mode", strategy.equals("baseline") ? "catalogue_workflow" : strategy.equals("agent") ? "adaptive_catalogue" : "hybrid_retrieval");
        ObjectNode execution = result.putObject("execution");
        execution.put("planner", strategy.equals("agent") ? "policy" : "fixed");
        execution.put("modelCalls", 0); execution.putArray("retrievals").add(strategy.equals("agent") ? "bm25" : strategy);
        execution.put("stopReason", "completed").put("corpusRevision", "a".repeat(64)).put("candidateCount", 1)
                .put("vectorUsed", false).put("reranker", strategy.equals("rerank") ? "feature" : "none");
        result.putArray("trace").addObject().put("sequence", 1).put("action", "finish").put("status", "completed")
                .put("detail", "Fixture completed").put("elapsedMs", 1);
        return result;
    }
}
