package com.loreatlas.catalog;

import static com.loreatlas.catalog.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@ContextConfiguration(initializers = CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class GraphIntegrationTest {
    @Autowired CatalogueService catalogue;
    @Autowired GraphService graph;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;

    @BeforeEach void reset() {
        jdbc.update("DELETE FROM catalogue_changes"); jdbc.update("DELETE FROM correction_proposals");
        jdbc.update("DELETE FROM works"); jdbc.update("DELETE FROM entities"); jdbc.update("DELETE FROM sources");
        jdbc.update("DELETE FROM import_jobs"); jdbc.update("DELETE FROM catalogue_metadata");
    }

    @Test void graphPublishesOnlyBibliographicRelationsWithTheirOriginalEvidence() throws Exception {
        catalogue.importDataset(fixture(), null);
        JsonNode response = readGraph("root", "30k", "2", "20");
        assertThat(response.path("kind").asText()).isEqualTo("bibliographic");
        assertThat(response.path("schemaVersion").asInt()).isEqualTo(1);
        assertThat(response.path("counts").path("works").asInt()).isEqualTo(1);
        assertThat(response.path("counts").path("entities").asInt()).isEqualTo(2);
        assertThat(response.path("counts").path("relations").asInt()).isEqualTo(2);
        assertThat(response.path("revision").asText()).isEqualTo(catalogue.snapshot().path("revision").asText());
        assertThat(ids(response.path("sources"))).containsExactly("source-0", "source-1");
        assertThat(ids(response.path("nodes"))).containsExactly("entity:faction", "entity:root", "work:book-00");
        JsonNode work = response.path("nodes").get(2);
        assertThat(work.path("name").asText()).isEqualTo("工作译名");
        assertThat(work.path("chineseTitleStatus").asText()).isEqualTo("working");
        assertThat(work.path("verifiedChinese").asBoolean()).isFalse();
        assertThat(work.path("englishName").asText()).isEqualTo("Synthetic book-00");
        assertThat(response.toString()).doesNotContain("password", "accountId", "novelText");
        for (JsonNode source : response.path("sources")) {
            assertThat(source.path("permissions").path("metadata").asBoolean()).isTrue();
            assertThat(source.path("permissions").path("embedding").asBoolean()).isFalse();
            assertThat(source.path("permissions").path("llmContext").asBoolean()).isFalse();
            assertThat(source.path("permissions").path("fullText").asBoolean()).isFalse();
        }
        assertIntegrity(response);
    }

    @Test void depthOneRetainsOnlyRootConnectionsAndDoesNotClaimTruncation() throws Exception {
        catalogue.importDataset(fixture(), null);
        JsonNode response = readGraph("root", "30k", "1", "20");
        assertThat(ids(response.path("nodes"))).containsExactly("entity:root", "work:book-00");
        assertThat(ids(response.path("sources"))).containsExactly("source-0");
        assertThat(response.path("edges")).hasSize(1);
        assertThat(response.path("truncated").asBoolean()).isFalse();
        assertIntegrity(response);
    }

    @Test void categorySelectionCannotCrossWorldsOrDiscoverUnrelatedWorks() throws Exception {
        catalogue.importDataset(fixture(), null);
        for (String category : List.of("30k", "40k")) {
            JsonNode response = readGraph("root", category, "2", "20");
            for (JsonNode node : response.path("nodes"))
                if (node.path("kind").asText().equals("work")) assertThat(node.path("category").asText()).isEqualTo(category);
            assertThat(response.path("counts").path("works").asInt()).isEqualTo(1);
            assertThat(ids(response.path("nodes"))).doesNotContain("entity:unrelated", "work:book-99");
        }
        mvc.perform(get("/api/v1/graph").param("entity", "root").param("category", "aos"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("ENTITY_CATEGORY_MISMATCH"));
        JsonNode unfiltered = mapper.valueToTree(graph.graph("root", null, 2, 20));
        assertThat(unfiltered.path("category").isNull()).isTrue();
        assertThat(unfiltered.path("counts").path("works").asInt()).isEqualTo(2);
        JsonNode emptyCategory = mapper.valueToTree(graph.graph("root", "", 2, 20));
        assertThat(emptyCategory).isEqualTo(unfiltered);
    }

    @Test void unknownAndInvalidRootsNeverFallBackToTheWholeCatalogue() throws Exception {
        catalogue.importDataset(fixture(), null);
        mvc.perform(get("/api/v1/graph").param("entity", "absent"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.error.code").value("ENTITY_NOT_FOUND"))
                .andExpect(jsonPath("$.nodes").doesNotExist());
        mvc.perform(get("/api/v1/graph")).andExpect(status().isBadRequest());
        for (String entity : List.of("", "Root", "' OR 1=1 --", "a".repeat(121)))
            mvc.perform(get("/api/v1/graph").param("entity", entity)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
        for (String category : List.of("other", " "))
            mvc.perform(get("/api/v1/graph").param("entity", "root").param("category", category))
                    .andExpect(status().isBadRequest());
        for (String depth : List.of("0", "3", "-1", "2.0", "oops"))
            mvc.perform(get("/api/v1/graph").param("entity", "root").param("depth", depth))
                    .andExpect(status().isBadRequest());
        for (String limit : List.of("0", "41", "-1", "oops"))
            mvc.perform(get("/api/v1/graph").param("entity", "root").param("limit", limit))
                    .andExpect(status().isBadRequest());
    }

    @Test void knownEntityWithoutBooksReturnsAnExplicitEmptyNeighbourhood() throws Exception {
        catalogue.importDataset(fixture(), null);
        JsonNode response = readGraph("orphan", "40k", "2", "20");
        assertThat(ids(response.path("nodes"))).containsExactly("entity:orphan");
        assertThat(response.path("edges")).isEmpty();
        assertThat(response.path("sources")).isEmpty();
        assertThat(response.path("counts").path("works").asInt()).isZero();
        assertThat(response.path("truncated").asBoolean()).isFalse();
    }

    @Test void workLimitHasStableOrderingAndAnExplicitTruncationFlag() throws Exception {
        catalogue.importDataset(fixture(), null);
        JsonNode response = readGraph("root", "", "2", "1");
        assertThat(response.path("truncated").asBoolean()).isTrue();
        assertThat(response.path("counts").path("works").asInt()).isEqualTo(1);
        assertThat(ids(response.path("nodes"))).contains("work:book-00").doesNotContain("work:book-01");
        assertThat(readGraph("root", "", "2", "1")).isEqualTo(response);
        assertIntegrity(response);
    }

    @Test void entityBoundRetainsAllSelectedRootConnectionsAndHasNoDanglingNodes() throws Exception {
        catalogue.importDataset(wideFixture(3, false), null);
        JsonNode response = readGraph("root", "40k", "2", "40");
        assertThat(response.path("truncated").asBoolean()).isTrue();
        assertThat(response.path("counts").path("entities").asInt()).isEqualTo(80);
        assertThat(response.path("counts").path("works").asInt()).isEqualTo(3);
        long rootEdges = java.util.stream.StreamSupport.stream(response.path("edges").spliterator(), false)
                .filter(edge -> edge.path("source").asText().equals("entity:root")).count();
        assertThat(rootEdges).isEqualTo(3);
        assertIntegrity(response);
    }

    @Test void edgeBoundDoesNotSuppressLaterRootConnectionsOrRepeatEvidence() throws Exception {
        catalogue.importDataset(wideFixture(5, true), null);
        JsonNode response = readGraph("root", "40k", "2", "40");
        assertThat(response.path("truncated").asBoolean()).isTrue();
        assertThat(response.path("counts").path("relations").asInt()).isEqualTo(200);
        assertThat(response.path("counts").path("works").asInt()).isEqualTo(5);
        assertThat(ids(response.path("sources"))).containsExactly("source-0");
        for (int i = 0; i < 5; i++) assertThat(ids(response.path("edges"))).contains("relation:book-" + i + ":root");
        assertIntegrity(response);
    }

    @Test void sourceOnlyEditsInvalidateGraphRevisionWhileKeepingStableTopology() throws Exception {
        catalogue.importDataset(fixture(), null);
        JsonNode before = readGraph("root", "30k", "2", "20");
        jdbc.update("UPDATE sources SET notes='Changed source locator' WHERE id='source-0'");
        JsonNode after = readGraph("root", "30k", "2", "20");
        assertThat(after.path("revision")).isNotEqualTo(before.path("revision"));
        assertThat(after.path("nodes")).isEqualTo(before.path("nodes"));
        assertThat(after.path("edges")).isEqualTo(before.path("edges"));
        assertThat(after.path("sources").get(0).path("notes").asText()).isEqualTo("Changed source locator");
    }

    @Test void revokedMetadataOrMissingEvidenceFailsClosed() throws Exception {
        catalogue.importDataset(fixture(), null);
        jdbc.update("UPDATE sources SET metadata_allowed=FALSE WHERE id='source-1'");
        unavailable();
        // Depth 1 does not expose the source belonging only to the unexpanded entity.
        readGraph("root", "30k", "1", "20");
        jdbc.update("UPDATE sources SET metadata_allowed=TRUE WHERE id='source-1'");
        jdbc.update("DELETE FROM relation_evidence WHERE work_id='book-00' AND entity_id='root'");
        unavailable();
    }

    @Test void graphRejectsEvidenceWithPermissionsBeyondMetadata() throws Exception {
        catalogue.importDataset(fixture(), null);
        String update = "UPDATE sources SET embedding_allowed=?, llm_context_allowed=?, full_text_allowed=? WHERE id='source-0'";
        jdbc.update(update, true, false, false);
        unavailable();
        jdbc.update(update, false, true, false);
        unavailable();
        jdbc.update(update, false, false, true);
        unavailable();
    }

    @Test void evidenceOutsideWorkOrUnsafeSourceCannotBePresentedAsVerified() throws Exception {
        catalogue.importDataset(fixture(), null);
        jdbc.update("UPDATE relation_evidence SET source_id='source-unused' WHERE work_id='book-00' AND entity_id='root'");
        unavailable();
        jdbc.update("UPDATE relation_evidence SET source_id='source-0' WHERE work_id='book-00' AND entity_id='root'");
        jdbc.update("UPDATE sources SET url='https://user:password@example.com/source' WHERE id='source-0'");
        unavailable();
        jdbc.update("UPDATE sources SET url='https://example.com:8443/source' WHERE id='source-0'");
        unavailable();
        jdbc.update("UPDATE sources SET url='https://example.com:443/source' WHERE id='source-0'");
        readGraph("root", "30k", "2", "20");
    }

    @Test void snapshotCapacityFailureIsNotDisguisedAsAGraphLimit() throws Exception {
        catalogue.importDataset(fixture(), null);
        for (int i = 0; i < 500; i++)
            jdbc.update("INSERT INTO entities(id,name,english_name,entity_type) VALUES(?,?,?,'character')",
                    "overflow-" + i, "Synthetic overflow", "Synthetic overflow");
        mvc.perform(get("/api/v1/graph").param("entity", "root").param("limit", "1"))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.error.code").value("SNAPSHOT_CAPACITY_EXCEEDED"))
                .andExpect(jsonPath("$.nodes").doesNotExist());
    }

    @Test void graphReadsLeaveExistingCatalogueAndImportHistoryUnchanged() throws Exception {
        catalogue.importDataset(fixture(), null);
        JsonNode before = catalogue.snapshot();
        Integer imports = jdbc.queryForObject("SELECT COUNT(*) FROM import_jobs", Integer.class);
        readGraph("root", "30k", "2", "20");
        assertThat(catalogue.snapshot()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_jobs", Integer.class)).isEqualTo(imports);
        mvc.perform(get("/api/v1/works/book-00")).andExpect(status().isOk())
                .andExpect(jsonPath("$.siteReadable").value(false)).andExpect(jsonPath("$.verifiedChinese").value(false));
        mvc.perform(get("/api/v1/works").param("category", "30k").param("entity", "root"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1));
    }

    private JsonNode readGraph(String entity, String category, String depth, String limit) throws Exception {
        var result = mvc.perform(get("/api/v1/graph").param("entity", entity).param("category", category)
                        .param("depth", depth).param("limit", limit))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().exists("X-Request-Id")).andReturn();
        return mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private void unavailable() throws Exception {
        mvc.perform(get("/api/v1/graph").param("entity", "root").param("category", "30k"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("GRAPH_UNAVAILABLE"))
                .andExpect(jsonPath("$.nodes").doesNotExist());
    }

    private static List<String> ids(JsonNode values) {
        var result = new ArrayList<String>();
        values.forEach(value -> result.add(value.path("id").asText()));
        return result;
    }

    private static void assertIntegrity(JsonNode response) {
        Set<String> nodeIds = new HashSet<>(ids(response.path("nodes")));
        Set<String> sources = new HashSet<>(ids(response.path("sources")));
        Set<String> usedSources = new HashSet<>();
        Set<String> connected = new HashSet<>();
        assertThat(ids(response.path("nodes"))).doesNotHaveDuplicates().isSorted();
        assertThat(ids(response.path("edges"))).doesNotHaveDuplicates().isSorted();
        for (JsonNode edge : response.path("edges")) {
            assertThat(edge.path("source").asText()).startsWith("entity:");
            assertThat(edge.path("target").asText()).startsWith("work:");
            assertThat(nodeIds).contains(edge.path("source").asText(), edge.path("target").asText());
            connected.add(edge.path("source").asText()); connected.add(edge.path("target").asText());
            assertThat(edge.path("reviewStatus").asText()).isEqualTo("source_checked");
            for (JsonNode evidence : edge.path("evidenceIds")) {
                assertThat(sources).contains(evidence.asText()); usedSources.add(evidence.asText());
            }
        }
        assertThat(usedSources).isEqualTo(sources);
        if (!response.path("edges").isEmpty()) assertThat(connected).isEqualTo(nodeIds);
        assertThat(response.path("nodes").size()).isEqualTo(response.path("counts").path("works").asInt()
                + response.path("counts").path("entities").asInt());
        assertThat(response.path("edges").size()).isEqualTo(response.path("counts").path("relations").asInt());
    }

    private Dataset fixture() {
        List<Source> sources = List.of(source("source-0"), source("source-1"), source("source-unused"));
        List<Entity> entities = List.of(entity("root", "character", List.of("30k", "40k")),
                entity("faction", "faction", List.of("30k", "40k")),
                entity("unrelated", "character", List.of("aos")), entity("orphan", "character", List.of("40k")));
        List<Relation> shared = List.of(new Relation("root", "protagonist", List.of("source-0"), "source_checked"),
                new Relation("faction", "setting", List.of("source-1"), "source_checked"));
        List<Work> works = List.of(work("book-01", "40k", shared, List.of("source-0", "source-1")),
                work("book-00", "30k", shared, List.of("source-0", "source-1")),
                work("book-99", "aos", List.of(new Relation("unrelated", "protagonist", List.of("source-0"), "source_checked")), List.of("source-0")));
        return new Dataset(1, "synthetic-graph-v1", sources, entities, works);
    }

    private Dataset wideFixture(int workCount, boolean shared) {
        var entities = new ArrayList<Entity>();
        entities.add(entity("root", "character", List.of("40k")));
        int otherCount = shared ? 49 : workCount * 49;
        IntStream.range(0, otherCount).forEach(i -> entities.add(entity("other-" + i, "character", List.of("40k"))));
        var works = new ArrayList<Work>();
        for (int i = 0; i < workCount; i++) {
            var relations = new ArrayList<Relation>();
            relations.add(new Relation("root", "protagonist", List.of("source-0"), "source_checked"));
            for (int j = 0; j < 49; j++) relations.add(new Relation("other-" + (shared ? j : i * 49 + j),
                    "major_support", List.of("source-0"), "source_checked"));
            works.add(work("book-" + i, "40k", relations, List.of("source-0")));
        }
        return new Dataset(1, "synthetic-wide-graph", List.of(source("source-0")), entities, works);
    }

    private static Source source(String id) {
        return new Source(id, "Synthetic graph evidence", "https://example.com/graph/" + id, "publisher", "2026-12-11",
                new Permissions(true, false, false, false), "Synthetic test fixture, not a publication claim");
    }

    private static Entity entity(String id, String kind, List<String> categories) {
        return new Entity(id, "合成实体 " + id, "Synthetic " + id, kind, List.of(), categories);
    }

    private static Work work(String id, String category, List<Relation> relations, List<String> sources) {
        return new Work(id, "Synthetic " + id, "工作译名", "working", category, "Synthetic author", null, null,
                "novel", null, "Original synthetic bibliographic test description.", "bibliographic", List.of(),
                false, false, sources, relations, List.of());
    }
}
