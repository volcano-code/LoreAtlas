package com.loreatlas.catalog;

import static com.loreatlas.catalog.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@Import(SqlCountingConfiguration.class)
@ContextConfiguration(initializers = CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class SnapshotIntegrationTest {
    @Autowired CatalogueService catalogue;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    @Autowired PlatformTransactionManager transactions;

    @BeforeEach void reset() {
        jdbc.update("DELETE FROM catalogue_changes"); jdbc.update("DELETE FROM correction_proposals");
        jdbc.update("DELETE FROM works"); jdbc.update("DELETE FROM entities"); jdbc.update("DELETE FROM sources");
        jdbc.update("DELETE FROM import_jobs"); jdbc.update("DELETE FROM catalogue_metadata");
    }

    @Test void emptyAndPopulatedSnapshotsAreCompleteStablePublicAndContentAddressed() throws Exception {
        mvc.perform(get("/api/v1/catalog/snapshot")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().exists("X-Request-Id")).andExpect(jsonPath("$.complete").value(true))
                .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.works.length()").value(0));
        catalogue.importDataset(fixture(3, 2, 2, "fixture"), null);
        ObjectNode snapshot = catalogue.snapshot();
        assertThat(snapshot).isEqualTo(catalogue.snapshot());
        assertThat(snapshot.path("total").intValue()).isEqualTo(3);
        assertThat(snapshot.path("works")).hasSize(3);
        assertThat(snapshot.path("entities")).hasSize(2);
        assertThat(snapshot.path("sources")).hasSize(2);
        assertThat(snapshot.path("works").get(0).path("entities").get(0).path("name").asText()).isEqualTo("Fixture entity 0");
        assertThat(snapshot.toString()).doesNotContain("accountId", "token", "content_hash", "import_jobs");
        for (JsonNode source : snapshot.path("sources")) {
            assertThat(source.path("permissions").toString()).isEqualTo("{\"embedding\":false,\"fullText\":false,\"llmContext\":false,\"metadata\":true}");
        }
        String revision = snapshot.remove("revision").asText();
        assertThat(revision).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(mapper.writeValueAsString(snapshot).getBytes(StandardCharsets.UTF_8))));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_jobs", Integer.class)).isEqualTo(1);
    }

    @Test void sourceEntityAndWorkOnlyEditsChangeRevisionButImportBookkeepingDoesNot() throws Exception {
        Dataset original = fixture(1, 1, 1, "fixture");
        catalogue.importDataset(original, "first");
        String first = revision();
        catalogue.importDataset(original, "another-identical-import");
        assertThat(revision()).isEqualTo(first);
        ObjectNode edited = mapper.valueToTree(original);
        ((ObjectNode)edited.withArray("sources").get(0)).put("notes", "Updated metadata evidence locator");
        assertThat(catalogue.importDataset(mapper.treeToValue(edited, Dataset.class), null).updated()).isZero();
        String sourceRevision = revision(); assertThat(sourceRevision).isNotEqualTo(first);
        ((ObjectNode)edited.withArray("entities").get(0)).put("name", "Updated fixture entity");
        assertThat(catalogue.importDataset(mapper.treeToValue(edited, Dataset.class), null).updated()).isZero();
        String entityRevision = revision(); assertThat(entityRevision).isNotEqualTo(sourceRevision);
        ((ObjectNode)edited.withArray("works").get(0)).put("title", "Updated fixture work");
        assertThat(catalogue.importDataset(mapper.treeToValue(edited, Dataset.class), null).updated()).isEqualTo(1);
        assertThat(revision()).isNotEqualTo(entityRevision);
        assertThat(catalogue.snapshot().path("total").intValue()).isEqualTo(1);
    }

    @Test void fiveHundredWorksAreReturnedAndTheNextWorkRejectsTheWholeSnapshot() throws Exception {
        catalogue.importDataset(fixture(500, 1, 1, "boundary"), null);
        assertThat(catalogue.snapshot().path("works")).hasSize(500);
        jdbc.update("INSERT INTO works SELECT 'work-overflow',title,chinese_title,chinese_title_status,category,author,series,sequence_number,kind,publication_year,intro,intro_status,verified_chinese,site_readable,content_hash FROM works WHERE id='work-0'");
        capacityError();
    }

    @Test void entityBoundaryNeverSilentlyTruncates() throws Exception {
        catalogue.importDataset(fixture(1, 500, 1, "boundary"), null);
        assertThat(catalogue.snapshot().path("entities")).hasSize(500);
        jdbc.update("INSERT INTO entities SELECT 'entity-overflow',name,english_name,entity_type FROM entities WHERE id='entity-0'");
        capacityError();
    }

    @Test void sourceBoundaryNeverSilentlyTruncates() throws Exception {
        catalogue.importDataset(fixture(1, 1, 2000, "boundary"), null);
        assertThat(catalogue.snapshot().path("sources")).hasSize(2000);
        jdbc.update("INSERT INTO sources SELECT 'source-overflow',title,url,source_type,checked_at,metadata_allowed,embedding_allowed,llm_context_allowed,full_text_allowed,notes FROM sources WHERE id='source-0'");
        capacityError();
    }

    @Test void serializedUtf8ByteLimitAppliesEvenWhenEveryRowCountFits() throws Exception {
        Dataset data = fixture(1, 1, 700, "byte-boundary");
        List<Source> sources = data.sources().stream().map(source -> new Source(source.id(), source.title(), source.url(),
                source.sourceType(), source.checkedAt(), source.permissions(), "测".repeat(2000))).toList();
        // These individually valid records may accumulate across multiple catalogue imports.
        catalogue.importDataset(new Dataset(1, data.datasetVersion(), sources, data.entities(), data.works()), null);
        capacityError();
    }

    @Test void concurrentCommitCannotMixOldWorkWithNewEntityOrSourceAndReadIsRepeatable() throws Exception {
        Assumptions.assumeTrue(Boolean.TRUE.equals(jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Boolean>)
                connection -> "PostgreSQL".equals(connection.getMetaData().getDatabaseProductName()))),
                "Transaction-wide REPEATABLE_READ MVCC is verified against production PostgreSQL; H2 uses different cross-table semantics");
        catalogue.importDataset(fixture(1, 1, 1, "before"), null);
        ObjectNode before = catalogue.snapshot();
        var firstRead = new CountDownLatch(1); var resume = new CountDownLatch(1);
        var observedReadOnly = new AtomicBoolean();
        try (var pool = Executors.newSingleThreadExecutor()) {
            Future<ObjectNode> pending = pool.submit(() -> {
                SqlCountingConfiguration.AFTER_EXECUTION.set((sql, connection) -> {
                    if (!sql.equals("SELECT COUNT(*) FROM works")) return;
                    observedReadOnly.set(TransactionSynchronizationManager.isCurrentTransactionReadOnly());
                    try {
                        assertThat(connection.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_REPEATABLE_READ);
                        firstRead.countDown();
                        if (!resume.await(10, TimeUnit.SECONDS)) throw new AssertionError("Concurrent write did not finish");
                    } catch (Exception e) { throw new AssertionError(e); }
                });
                try { return catalogue.snapshot(); }
                finally { SqlCountingConfiguration.AFTER_EXECUTION.remove(); }
            });
            try {
                assertThat(firstRead.await(5, TimeUnit.SECONDS)).isTrue();
                new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    jdbc.update("UPDATE works SET title='After commit' WHERE id='work-0'");
                    jdbc.update("UPDATE entities SET name='After commit' WHERE id='entity-0'");
                    jdbc.update("UPDATE sources SET notes='After commit' WHERE id='source-0'");
                    jdbc.update("UPDATE catalogue_metadata SET data_value='after' WHERE name='datasetVersion'");
                });
            } finally { resume.countDown(); }
            assertThat(pending.get(10, TimeUnit.SECONDS)).isEqualTo(before);
            assertThat(observedReadOnly.get()).isTrue();
        }
        ObjectNode after = catalogue.snapshot();
        assertThat(after.path("revision")).isNotEqualTo(before.path("revision"));
        assertThat(after.path("datasetVersion").asText()).isEqualTo("after");
        assertThat(after.path("works").get(0).path("title").asText()).isEqualTo("After commit");
        assertThat(after.path("entities").get(0).path("name").asText()).isEqualTo("After commit");
        assertThat(after.path("sources").get(0).path("notes").asText()).isEqualTo("After commit");
    }

    private String revision() { return catalogue.snapshot().path("revision").asText(); }
    private void capacityError() throws Exception {
        mvc.perform(get("/api/v1/catalog/snapshot")).andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error.code").value("SNAPSHOT_CAPACITY_EXCEEDED"))
                .andExpect(jsonPath("$.works").doesNotExist()).andExpect(jsonPath("$.complete").doesNotExist());
    }

    private Dataset fixture(int workCount, int entityCount, int sourceCount, String version) {
        List<Source> sources = IntStream.range(0, sourceCount).mapToObj(i -> new Source("source-" + i,
                "Synthetic snapshot source " + i, "https://example.com/snapshot/" + i, "publisher", "2026-10-21",
                new Permissions(true, false, false, false), "Synthetic fixture; no publication claim")).toList();
        List<Entity> entities = IntStream.range(0, entityCount).mapToObj(i -> new Entity("entity-" + i,
                "Fixture entity " + i, "Fixture entity " + i, "character", List.of("测试实体 " + i), List.of("40k"))).toList();
        List<Work> works = IntStream.range(0, workCount).mapToObj(i -> new Work("work-" + i, "Fixture work " + i,
                null, "none", "40k", "Fixture author", null, null, "novel", 2020,
                "Original synthetic bibliographic fixture.", "bibliographic", List.of("测试书目 " + i), false, false,
                List.of("source-0"), List.of(new Relation("entity-0", "protagonist", List.of("source-0"), "source_checked")),
                List.of(new Edition("edition-" + i, "en", "Fixture work " + i, "Fixture publisher", null, null,
                        "verified", List.of("source-0"), "external", sources.getFirst().url())))).toList();
        return new Dataset(1, version, sources, entities, works);
    }
}
