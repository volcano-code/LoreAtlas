package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import static com.loreatlas.catalog.Models.*;
import static com.loreatlas.catalog.ReadingModels.*;
import static com.loreatlas.catalog.ReviewModels.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** Real PostgreSQL upgrade coverage, independent of Spring's fresh-schema integration fixtures. */
class ReadingPlanMigrationTest {
    @Test void populatedV3UpgradePreservesAccountsSessionsShelvesAndReviewHistory() {
        String url = System.getenv().getOrDefault("SPRING_DATASOURCE_URL", "");
        Assumptions.assumeTrue(url.startsWith("jdbc:postgresql:"),
                "Existing V3 to V4 upgrade is verified against PostgreSQL in an isolated schema; H2 does not run this check");
        assertThat(url.matches("jdbc:postgresql://[^/]+/loreatlas_test(?:\\?.*)?"))
                .as("Upgrade tests may connect only to the dedicated loreatlas_test database").isTrue();

        String username = System.getenv().getOrDefault("SPRING_DATASOURCE_USERNAME", "loreatlas");
        String password = System.getenv().getOrDefault("SPRING_DATASOURCE_PASSWORD", "");
        var base = new DriverManagerDataSource(url, username, password);
        var admin = new JdbcTemplate(base);
        // The identifier is generated here, never supplied by configuration or a request.
        String schema = "m5_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        try {
            var scoped = new DriverManagerDataSource(url, username, password);
            scoped.setSchema(schema);
            var jdbc = new JdbcTemplate(scoped);
            var transactions = new TransactionTemplate(new DataSourceTransactionManager(scoped));
            var mapper = new ObjectMapper().findAndRegisterModules();
            var hasher = new PasswordHasher();
            var accounts = new AccountService(jdbc, hasher);
            var catalogue = new CatalogueService(jdbc, mapper, new DatasetValidator());
            var shelves = new BookshelfService(jdbc, catalogue);
            var reviews = new ReviewService(jdbc, catalogue, mapper);

            Flyway previous = Flyway.configure().dataSource(scoped).schemas(schema).defaultSchema(schema)
                    .createSchemas(false).locations("classpath:db/migration").target("3").load();
            assertThat(previous.migrate().migrationsExecuted).isEqualTo(3);
            assertThat(previous.info().current().getVersion().toString()).isEqualTo("3");
            assertThat(tables(jdbc, schema)).doesNotContain("reading_plans");

            // Only APIs available in M4 populate the fixture. All publications and credentials are synthetic.
            Fixture fixture = Objects.requireNonNull(transactions.execute(status -> {
                catalogue.importDataset(dataset(), "synthetic-upgrade-import");
                String syntheticPassword = "synthetic-upgrade-password-" + UUID.randomUUID();
                IssuedSession owner = accounts.register(new Registration("upgrade_owner", syntheticPassword, "升级测试读者"), null);
                IssuedSession other = accounts.register(new Registration("upgrade_other", syntheticPassword, "另一位测试读者"), null);
                String ownerId = owner.session().user().id();
                var first = shelves.put(ownerId, "upgrade-work-one", new ShelfChange("want", 0L));
                shelves.put(ownerId, "upgrade-work-one", new ShelfChange("read", first.version()));
                shelves.put(ownerId, "upgrade-work-two", new ShelfChange("reading", 0L));
                shelves.put(ownerId, "upgrade-work-three", new ShelfChange("want", 0L));
                shelves.put(other.session().user().id(), "upgrade-work-one", new ShelfChange("want", 0L));
                var approved = submit(reviews, mapper, ownerId, "upgrade-work-one", "title", "Synthetic approved title");
                reviews.review(approved.id(), new Decision("approve", "Synthetic reviewer confirmed the fixture evidence."));
                var rejected = submit(reviews, mapper, ownerId, "upgrade-work-two", "author", "Synthetic proposed author");
                reviews.review(rejected.id(), new Decision("reject", "Synthetic reviewer rejected this fixture change."));
                submit(reviews, mapper, ownerId, "upgrade-work-three", "intro", "Synthetic pending bibliographic correction.");
                return new Fixture(owner, other, syntheticPassword);
            }));

            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM accounts", Integer.class)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_sessions", Integer.class)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM bookshelf_items", Integer.class)).isEqualTo(4);
            assertThat(jdbc.queryForList("SELECT status FROM correction_proposals ORDER BY status", String.class))
                    .containsExactly("approved", "pending", "rejected");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM catalogue_changes", Integer.class)).isEqualTo(1);
            Map<String,List<String>> originalRows = snapshot(jdbc, schema);
            List<String> migrationHistory = oldMigrationHistory(jdbc);
            var ownerBefore = accounts.resolve(fixture.owner().cookieToken());
            var otherBefore = accounts.resolve(fixture.other().cookieToken());
            assertThat(ownerBefore).isNotNull();
            assertThat(otherBefore).isNotNull();
            var shelfBefore = mapper.valueToTree(shelves.list(fixture.owner().session().user().id()));
            var historyBefore = mapper.valueToTree(reviews.history("upgrade-work-one", 50, 0));

            Flyway upgrade = Flyway.configure().dataSource(scoped).schemas(schema).defaultSchema(schema)
                    .createSchemas(false).locations("classpath:db/migration").target("4").load();
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(1);
            assertThat(upgrade.info().current().getVersion().toString()).isEqualTo("4");
            assertThat(oldMigrationHistory(jdbc).equals(migrationHistory))
                    .as("V1-V3 migration records must not be rewritten during upgrade").isTrue();
            assertPreserved(jdbc, schema, originalRows);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans", Integer.class)).isZero();

            // Compare every persisted field without including session hashes or private proposal data in failures.
            assertThat(Objects.equals(accounts.resolve(fixture.owner().cookieToken()), ownerBefore))
                    .as("Existing owner session and CSRF evidence remain valid after upgrade").isTrue();
            assertThat(Objects.equals(accounts.resolve(fixture.other().cookieToken()), otherBefore))
                    .as("Existing second-account session remains valid after upgrade").isTrue();
            assertThat(hasher.matches(fixture.syntheticPassword(), jdbc.queryForObject(
                    "SELECT password_hash FROM accounts WHERE id=?", String.class, ownerBefore.user().id())))
                    .as("The original password still verifies against the preserved account hash").isTrue();
            assertThat(mapper.valueToTree(shelves.list(ownerBefore.user().id())).equals(shelfBefore))
                    .as("Bookshelf statuses, versions and timestamps remain readable after upgrade").isTrue();
            assertThat(mapper.valueToTree(reviews.history("upgrade-work-one", 50, 0)).equals(historyBefore))
                    .as("The approved public correction snapshot remains readable after upgrade").isTrue();

            // The migrated account can immediately use M5 while retaining its M4 reading progress.
            var plans = new ReadingPlanService(jdbc, mapper, catalogue, shelves, routes());
            var preview = plans.previewForAccount(ownerBefore.user().id(), new AccountPreviewRequest("upgrade-route", null, false));
            SaveResult saved = Objects.requireNonNull(transactions.execute(status -> plans.save(ownerBefore.user().id(),
                    new SaveRequest("upgrade-route", null, false, preview.revision()))));
            assertThat(saved.created()).isTrue();
            assertThat(saved.plan().plan().completedCount()).isEqualTo(1);
            assertThat(saved.plan().plan().nextWorkId()).isEqualTo("upgrade-work-two");
            assertThat(plans.owned(ownerBefore.user().id(), saved.plan().id()).stale()).isFalse();
            assertThat(plans.list(otherBefore.user().id()).get("total")).isEqualTo(0);
            assertPreserved(jdbc, schema, originalRows);
        } finally {
            // Never clean public or another test's schema. This schema name cannot contain arbitrary SQL.
            admin.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static List<String> tables(JdbcTemplate jdbc, String schema) {
        return jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema=? "
                + "AND table_type='BASE TABLE' AND table_name<>'flyway_schema_history' ORDER BY table_name", String.class, schema);
    }

    private static Map<String,List<String>> snapshot(JdbcTemplate jdbc, String schema) {
        var result = new TreeMap<String,List<String>>();
        for (String table : tables(jdbc, schema)) {
            if (!table.matches("[a-z_]+")) throw new IllegalStateException("Unexpected fixture table identifier");
            result.put(table, jdbc.queryForList("SELECT row_to_json(t)::text FROM " + table + " t ORDER BY 1", String.class));
        }
        return result;
    }

    private static void assertPreserved(JdbcTemplate jdbc, String schema, Map<String,List<String>> originalRows) {
        var current = snapshot(jdbc, schema);
        var expectedTables = new TreeSet<>(originalRows.keySet());
        expectedTables.add("reading_plans");
        assertThat(current.keySet()).containsExactlyElementsOf(expectedTables);
        originalRows.forEach((table, rows) -> assertThat(Objects.equals(current.get(table), rows))
                .as("Every persisted field in preexisting table %s must be unchanged", table).isTrue());
    }

    private static List<String> oldMigrationHistory(JdbcTemplate jdbc) {
        return jdbc.queryForList("SELECT row_to_json(t)::text FROM flyway_schema_history t "
                + "WHERE version IN ('1','2','3') ORDER BY installed_rank", String.class);
    }

    private static Correction submit(ReviewService reviews, ObjectMapper mapper, String ownerId,
                                     String workId, String field, String value) {
        var context = reviews.context(workId);
        return reviews.submit(ownerId, new Submission(workId, context.baseRevision(),
                mapper.createObjectNode().put(field, value), "Synthetic private fixture correction reason.",
                List.of(new EvidenceInput("upgrade-source", "Synthetic fixture locator", "Synthetic fixture evidence note."))), workId);
    }

    private static Dataset dataset() {
        var source = new Source("upgrade-source", "Synthetic upgrade evidence", "https://example.com/upgrade-evidence",
                "publisher", "2026-10-22", new Permissions(true, false, false, false), "Synthetic migration fixture, not a publication.");
        var entity = new Entity("upgrade-character", "合成升级角色", "Synthetic upgrade character", "character",
                List.of("Synthetic alias"), List.of("40k"));
        return new Dataset(1, "synthetic-v3-upgrade", List.of(source), List.of(entity),
                List.of(work("upgrade-work-one"), work("upgrade-work-two"), work("upgrade-work-three")));
    }

    private static Work work(String id) {
        return new Work(id, "Synthetic " + id, null, "none", "40k", "Synthetic author", "Synthetic series", 1.0,
                "novel", 2020, "Synthetic bibliographic introduction.", "bibliographic", List.of(id + " alias"), false, false,
                List.of("upgrade-source"), List.of(new Relation("upgrade-character", "protagonist", List.of("upgrade-source"), "source_checked")),
                List.of(new Edition(id + "-edition", "en", "Synthetic edition", "Synthetic publisher", null, null,
                        "verified", List.of("upgrade-source"), "external", "https://example.com/upgrade-evidence")));
    }

    private static ReadingRouteCatalogue routes() {
        return new ReadingRouteCatalogue(new RouteFile(1, "synthetic-v4-upgrade", List.of(new RouteDefinition(
                "upgrade-route", "Synthetic upgrade route", "40k", List.of("upgrade-character"), "Synthetic route summary.",
                "editorial", "Synthetic editorial ordering for an upgrade test.", List.of("upgrade-source"), List.of(
                new RouteStepDefinition("upgrade-work-one", "Synthetic first step.", List.of("upgrade-source")),
                new RouteStepDefinition("upgrade-work-two", "Synthetic second step.", List.of("upgrade-source")))))));
    }

    private record Fixture(IssuedSession owner, IssuedSession other, String syntheticPassword) {
        @Override public String toString() { return "Fixture[redacted]"; }
    }
}
