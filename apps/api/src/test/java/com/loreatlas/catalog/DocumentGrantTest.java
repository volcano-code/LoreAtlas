package com.loreatlas.catalog;

import static com.loreatlas.catalog.Models.*;
import static com.loreatlas.catalog.DocumentGrantService.*;
import static com.loreatlas.catalog.DocumentGrantService.Use.*;
import static com.loreatlas.catalog.DocumentGrantService.Scope.*;
import static com.loreatlas.catalog.DocumentGrantService.Decision.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.loreatlas.catalog.AccountModels.IssuedSession;
import jakarta.servlet.http.Cookie;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@ContextConfiguration(initializers = CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class DocumentGrantTest {
    private static final String PATH = "/api/v1/works/fixture/access";
    @Autowired DocumentGrantService grants;
    @Autowired CatalogueService catalogue;
    @Autowired AccountService accounts;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

    @BeforeEach void setup() {
        jdbc.update("DELETE FROM accounts");
        jdbc.update("DELETE FROM catalogue_changes");
        jdbc.update("DELETE FROM correction_proposals");
        jdbc.update("DELETE FROM works");
        jdbc.update("DELETE FROM entities");
        jdbc.update("DELETE FROM sources");
        jdbc.update("DELETE FROM import_jobs");
        jdbc.update("DELETE FROM catalogue_metadata");
        catalogue.importDataset(dataset("Fixture", "en", "isbn-1"), null);
    }

    @Test void metadataAndVerifiedChineseEditionDoNotImplyReadAccess() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(content().json("[]"));
        mvc.perform(get("/api/v1/works/fixture")).andExpect(status().isOk())
                .andExpect(jsonPath("$.verifiedChinese").value(true)).andExpect(jsonPath("$.siteReadable").value(false));
        mvc.perform(get("/api/v1/works/unknown/access")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("WORK_NOT_FOUND"));
        mvc.perform(get("/api/v1/works/Bad/access")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
        mvc.perform(post(PATH)).andExpect(status().isMethodNotAllowed());
    }

    @Test void readIsIndependentOfTranslationAndDoesNotChangeTheCatalogue() throws Exception {
        var before = catalogue.snapshot();
        var registration = register(null, grant(PUBLIC, null, READ));
        String revision = registration.revisionId();
        assertThat(grants.allow(null, revision, READ, now())).isEqualTo(ALLOW);
        for (Use use : Use.values()) if (use != READ)
            assertThat(grants.allow(null, revision, use, now())).isEqualTo(DENY);
        assertThat(grants.allow(null, UUID.randomUUID().toString(), READ, now())).isEqualTo(DENY);
        mvc.perform(get(PATH)).andExpect(status().isOk())
                .andExpect(content().json("""
                    [{"workId":"fixture","editionId":"edition","revisionId":"%s","uses":["read"]}]
                    """.formatted(revision), org.springframework.test.json.JsonCompareMode.STRICT));
        assertThat(catalogue.snapshot()).isEqualTo(before);
        assertThat(catalogue.stats()).containsEntry("readableWorks", 0L).containsEntry("verifiedChineseEditions", 1L);
    }

    @Test void privateRevisionRequiresTheOwnerSessionAndCannotBeSharedByAnImport() throws Exception {
        var owner = account("private_owner");
        var other = account("other_reader");
        String id = owner.session().user().id();
        String revision = register(id, grant(OWNER, null, READ, SYNC)).revisionId();
        assertThat(grants.allow(other.session().user().id(), revision, READ, now())).isEqualTo(DENY);
        mvc.perform(get(PATH).param("accountId", id)).andExpect(content().json("[]"));
        mvc.perform(get(PATH).cookie(cookie(other))).andExpect(content().json("[]"));
        mvc.perform(get(PATH).cookie(cookie(owner))).andExpect(jsonPath("$[0].revisionId").value(revision))
                .andExpect(jsonPath("$[0].uses[1]").value("sync"));
        accounts.logout(accounts.resolve(owner.cookieToken()));
        mvc.perform(get(PATH).cookie(cookie(owner))).andExpect(content().json("[]"));
        invalid(() -> register(id, grant(PUBLIC, null, READ)));
        invalid(() -> register(id, grant(ACCOUNT, other.session().user().id(), READ)));
        invalid(() -> register(null, grant(OWNER, null, READ)));
    }

    @Test void selectedAccountsSeeOnlyTheirOwnEffectiveUsesAndNoEvidence() throws Exception {
        var user = account("grantee");
        String id = user.session().user().id();
        var revision = register(null, grant(PUBLIC, null, READ), grant(ACCOUNT, id, READ, TRANSLATE),
                new Grant(ACCOUNT, id, Set.of(SEND_EXTERNAL), "private-evidence", "provider-a", now().plusDays(1)));
        String key = revision.revisionId();
        assertThat(grants.allow(null, key, TRANSLATE, now())).isEqualTo(DENY);
        assertThat(grants.allow(id, key, TRANSLATE, now())).isEqualTo(ALLOW);
        assertThat(grants.allow(id, key, SEND_EXTERNAL, now())).isEqualTo(DENY);
        assertThat(grants.allow(id, key, SEND_EXTERNAL, "provider-b", now())).isEqualTo(DENY);
        assertThat(grants.allow(id, key, SEND_EXTERNAL, "provider-a", now())).isEqualTo(ALLOW);
        assertThat(grants.allow(null, key, SEND_EXTERNAL, "provider-a", now())).isEqualTo(DENY);
        mvc.perform(get(PATH)).andExpect(jsonPath("$[0].uses.length()").value(1));
        mvc.perform(get(PATH).cookie(cookie(user))).andExpect(content().json("""
            [{"workId":"fixture","editionId":"edition","revisionId":"%s","uses":["read","translate","sendExternal"]}]
            """.formatted(key), org.springframework.test.json.JsonCompareMode.STRICT));
        grants.revoke(revision.grantIds().getFirst());
        mvc.perform(get(PATH)).andExpect(content().json("[]"));
        mvc.perform(get(PATH).cookie(cookie(user))).andExpect(jsonPath("$[0].revisionId").value(key));
    }

    @Test void expiredRevokedOrNonReadingGrantsNeverExposeRevisions() throws Exception {
        var end = now().plusHours(1).withNano(0);
        var registration = register(null, new Grant(PUBLIC, null, Set.of(READ), "fixture-test", null, end));
        String revision = registration.revisionId();
        assertThat(grants.allow(null, revision, READ, end.minusSeconds(1))).isEqualTo(ALLOW);
        assertThat(grants.allow(null, revision, READ, end)).isEqualTo(DENY);
        assertThat(grants.allow(null, revision, READ, end.plusSeconds(1))).isEqualTo(DENY);
        assertThat(grants.allow(null, revision, READ, end.minusDays(1))).isEqualTo(DENY);
        assertThat(grants.revoke(registration.grantIds().getFirst())).isTrue();
        assertThat(grants.revoke(registration.grantIds().getFirst())).isFalse();
        assertThat(grants.allow(null, revision, READ, now())).isEqualTo(DENY);
        register(null, grant(PUBLIC, null, CONTEXT, EMBED));
        mvc.perform(get(PATH)).andExpect(content().json("[]"));
    }

    @Test void deletingAnAccountCannotExpandItsGrantsToOtherReaders() throws Exception {
        var user = account("deleting_reader");
        String id = user.session().user().id();
        String owned = register(id, grant(OWNER, null, READ)).revisionId();
        String licensed = register(null, grant(ACCOUNT, id, READ)).revisionId();
        jdbc.update("DELETE FROM accounts WHERE id=?", id);
        assertThat(grants.allow(id, owned, READ, now())).isEqualTo(DENY);
        assertThat(grants.allow(id, licensed, READ, now())).isEqualTo(DENY);
        assertThat(jdbc.queryForList("SELECT id FROM document_revisions", String.class)).containsExactly(licensed);
        mvc.perform(get(PATH).cookie(cookie(user))).andExpect(status().isOk()).andExpect(content().json("[]"));
    }

    @Test void invalidGrantRollsBackTheRevisionAndEarlierGrants() {
        var first = grant(PUBLIC, null, READ);
        invalid(() -> register(null, first, new Grant(PUBLIC, null, Set.of(TRANSLATE), " ", null, now().plusDays(1))));
        invalid(() -> register(null, first, new Grant(PUBLIC, null, Set.of(READ), null, null, now().plusDays(1))));
        invalid(() -> register(null, first, new Grant(PUBLIC, null, Set.of(READ), "fixture", null, now().minusDays(1))));
        invalid(() -> register(null, first, grant(ACCOUNT, UUID.randomUUID().toString(), READ)));
        invalid(() -> register(null, first, grant(PUBLIC, null, SEND_EXTERNAL)));
        invalid(() -> register(null, first, grant(PUBLIC, null)));
        invalid(() -> grants.register("fixture", "unknown", null, "0".repeat(64), List.of(first)));
        invalid(() -> grants.register("fixture", "edition", null, "invalid-hash", List.of(first)));
        for (String table : List.of("document_revisions", "document_grants", "document_grant_uses"))
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class)).isZero();
    }

    @Test void ordinaryReimportsKeepGrantsButMismatchedOrMissingEditionsFailClosed() throws Exception {
        String revision = register(null, grant(PUBLIC, null, READ)).revisionId();
        catalogue.importDataset(dataset("Corrected", "en", "isbn-1"), null);
        assertThat(grants.allow(null, revision, READ, now())).isEqualTo(ALLOW);
        catalogue.importDataset(dataset("Corrected", "en", "isbn-2"), null);
        assertThat(grants.allow(null, revision, READ, now())).isEqualTo(DENY);
        catalogue.importDataset(dataset("Corrected", "zh-CN", "isbn-1"), null);
        assertThat(grants.allow(null, revision, READ, now())).isEqualTo(DENY);
        jdbc.update("DELETE FROM editions WHERE id='edition'");
        mvc.perform(get(PATH)).andExpect(content().json("[]"));
    }

    @Test void missingIsbnCannotTransferRightsToAReplacementEdition() throws Exception {
        catalogue.importDataset(dataset("Initial", "en", null, "Fixture edition", "Publisher A", null), null);
        String revision = register(null, grant(PUBLIC, null, READ)).revisionId();
        catalogue.importDataset(dataset("Corrected", "en", null, "Fixture edition", "Publisher A", null), null);
        assertThat(grants.allow(null, revision, READ, now())).isEqualTo(ALLOW);
        for (var replacement : List.of(
                dataset("Corrected", "en", null, "Fixture edition", "Publisher B", null),
                dataset("Corrected", "en", null, "Replacement title", "Publisher A", null),
                dataset("Corrected", "en", null, "Fixture edition", "Publisher A", "Translator"))) {
            catalogue.importDataset(replacement, null);
            assertThat(grants.allow(null, revision, READ, now())).isEqualTo(DENY);
            mvc.perform(get(PATH)).andExpect(status().isOk()).andExpect(content().json("[]"));
        }
    }

    @Test void databaseRejectsMissingWhitespaceOrMalformedEvidence() {
        var registration = register(null, grant(PUBLIC, null, READ));
        String id = registration.grantIds().getFirst();
        for (String invalid : List.of("", " ", "\t", "\n", "proof\n", "foo\tbar", "x y", "x/y", ".bad", "x\u200B")) {
            invalid(() -> register(null, new Grant(PUBLIC, null, Set.of(READ), invalid, null, now().plusDays(1))));
            assertThatThrownBy(() -> jdbc.update("UPDATE document_grants SET evidence_ref=? WHERE id=?", invalid, id))
                    .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        }
        jdbc.update("UPDATE document_grants SET evidence_ref='Proof.01:private_1-a' WHERE id=?", id);
        assertThat(grants.allow(null, registration.revisionId(), READ, now())).isEqualTo(ALLOW);
    }

    @Test void hiddenRevisionsDoNotConsumeTheVisibleLimitAndOverflowIsExplicit() throws Exception {
        for (int i = 0; i < 100; i++) register(null, grant(PUBLIC, null, READ));
        register(null, grant(PUBLIC, null, HOST));
        var response = mvc.perform(get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(100)).andReturn();
        var ids = mapper.readTree(response.getResponse().getContentAsString()).findValuesAsText("revisionId");
        assertThat(ids).isSorted().doesNotHaveDuplicates();
        register(null, grant(PUBLIC, null, READ));
        mvc.perform(get(PATH)).andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error.code").value("ACCESS_CAPACITY_EXCEEDED"));
    }

    @Test void populatedV5UpgradeAddsNoImplicitAccess(@Autowired Environment env) {
        // The class-level guard has already restricted this database to dedicated tests.
        String schema = "grant_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("CREATE SCHEMA " + schema);
        try {
            var source = new DriverManagerDataSource(env.getRequiredProperty("spring.datasource.url"),
                    env.getRequiredProperty("spring.datasource.username"), env.getRequiredProperty("spring.datasource.password"));
            source.setSchema(schema);
            var isolated = new JdbcTemplate(source);
            var flyway = Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).createSchemas(false);
            assertThat(flyway.target("5").load().migrate().migrationsExecuted).isEqualTo(5);
            var old = new CatalogueService(isolated, mapper, new DatasetValidator());
            old.importDataset(dataset("Unchanged", "en", "isbn-1"), null);
            var before = old.snapshot();
            assertThat(flyway.target("6").load().migrate().migrationsExecuted).isEqualTo(1);
            assertThat(old.snapshot()).isEqualTo(before);
            assertThat(new DocumentGrantService(isolated).access(null, "fixture", now())).isEmpty();
        } finally {
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static void invalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(400));
    }

    private static OffsetDateTime now() { return OffsetDateTime.now(); }

    private static Grant grant(Scope scope, String subject, Use... uses) {
        return new Grant(scope, subject, Set.of(uses), "test-evidence", null, now().plusDays(1));
    }

    private Registration register(String owner, Grant... items) {
        return grants.register("fixture", "edition", owner, AccountService.digest(UUID.randomUUID().toString()), List.of(items));
    }

    private IssuedSession account(String name) {
        return accounts.register(new AccountModels.Registration(name, "synthetic-" + UUID.randomUUID(), name), null);
    }

    private static Cookie cookie(IssuedSession user) {
        return new Cookie(AccountSecurity.COOKIE_NAME, user.cookieToken());
    }

    private static Dataset dataset(String title, String language, String isbn) {
        return dataset(title, language, isbn, "Fixture edition", null, null);
    }

    private static Dataset dataset(String title, String language, String isbn, String editionTitle,
                                   String publisher, String translator) {
        var source = new Source("synthetic", "Synthetic metadata", "https://example.com/fixture", "publisher",
                "2026-12-12", new Permissions(true, false, false, false), "Test data only");
        var edition = new Edition("edition", language, editionTitle, publisher, translator, isbn, "verified",
                List.of(source.id()), "unavailable", null);
        var chinese = new Edition("chinese", "zh-CN", "合成样本", null, null, null, "verified",
                List.of(source.id()), "unavailable", null);
        var work = new Work("fixture", title, "合成样本", "official", "30k", "Synthetic author", null,
                null, "novel", null, "Test fixture", "bibliographic", List.of(), true, false,
                List.of(source.id()), List.of(), List.of(edition, chinese));
        return new Dataset(1, "synthetic", List.of(source), List.of(), List.of(work));
    }
}
