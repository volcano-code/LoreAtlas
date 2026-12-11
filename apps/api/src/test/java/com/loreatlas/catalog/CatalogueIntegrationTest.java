package com.loreatlas.catalog;

import static com.loreatlas.catalog.Models.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(SqlCountingConfiguration.class)
@ContextConfiguration(initializers=CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class CatalogueIntegrationTest {
    private static final String TOKEN="test-only-administrator-token-32-characters";
    @Autowired MockMvc mvc;
    @Autowired CatalogueService service;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcTemplate jdbc;
    public static class DedicatedDatabaseGuard implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        @Override public void initialize(ConfigurableApplicationContext context) {
            String url=context.getEnvironment().getProperty("spring.datasource.url","");
            if (!url.startsWith("jdbc:h2:mem:") && !url.matches("jdbc:postgresql://[^/]+/loreatlas_test(?:\\?.*)?"))
                throw new IllegalStateException("Integration tests require an in-memory H2 database or the dedicated PostgreSQL database loreatlas_test; refusing to migrate or clear another database");
        }
    }
    @BeforeEach void reset() {
        jdbc.update("DELETE FROM catalogue_changes"); jdbc.update("DELETE FROM correction_proposals");
        jdbc.update("DELETE FROM works"); jdbc.update("DELETE FROM entities"); jdbc.update("DELETE FROM sources");
        jdbc.update("DELETE FROM import_jobs"); jdbc.update("DELETE FROM catalogue_metadata");
    }
    @Test void allCategoriesAreStrictlyIsolatedAndStatsAreDerived() throws Exception {
        service.importDataset(fixture(),null);
        for (String category : List.of("fantasy","aos","30k","40k")) {
            mvc.perform(get("/api/v1/works").param("category",category)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].category").value(category));
        }
        mvc.perform(get("/api/v1/catalog/stats")).andExpect(status().isOk()).andExpect(jsonPath("$.totalWorks").value(4))
                .andExpect(jsonPath("$.verifiedChineseEditions").value(1)).andExpect(jsonPath("$.readableWorks").value(0))
                .andExpect(jsonPath("$.reviewedRelations").value(4));
    }
    @Test void chineseFilterCannotBeSatisfiedByWorkingTranslation() throws Exception {
        service.importDataset(fixture(),null);
        mvc.perform(get("/api/v1/works").param("chineseOnly","true")).andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].id").value("work-30k"));
        mvc.perform(get("/api/v1/works").param("chineseOnly","true").param("category","aos"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }
    @Test void aliasEntityAndCategoryFiltersCombine() throws Exception {
        service.importDataset(fixture(),null);
        mvc.perform(get("/api/v1/works").param("q","共同别名").param("category","aos").param("entity","entity-aos"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].id").value("work-aos"));
        mvc.perform(get("/api/v1/works").param("q","共同别名").param("category","40k").param("entity","entity-aos"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
        mvc.perform(get("/api/v1/entities").param("q","共同别名").param("category","aos"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(1));
    }
    @Test void queryDoesNotInterpretSqlOrLikeWildcards() throws Exception {
        service.importDataset(fixture(),null);
        for (String q : List.of("%","_","' OR 1=1 --","!"))
            mvc.perform(get("/api/v1/works").param("q",q)).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
    }
    @Test void paginationIsStableAndBoundsAreValidated() throws Exception {
        service.importDataset(fixture(),null);
        mvc.perform(get("/api/v1/works").param("limit","2").param("offset","2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(4)).andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].id").value("work-aos"));
        for (String value : List.of("0","101","-1","oops")) mvc.perform(get("/api/v1/works").param("limit",value)).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/works").param("offset","-1")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/works").param("category","other")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/works").param("q","x".repeat(201))).andExpect(status().isBadRequest());
    }
    @Test void detailsExposeEvidenceAndNeverPretendTextIsAvailable() throws Exception {
        service.importDataset(fixture(),null);
        mvc.perform(get("/api/v1/works/work-30k")).andExpect(status().isOk())
                .andExpect(jsonPath("$.sources[0].url").value("https://example.com/test-fixture"))
                .andExpect(jsonPath("$.sources[0].permissions.llmContext").value(false))
                .andExpect(jsonPath("$.entities[0].name").value("测试人物 30k"))
                .andExpect(jsonPath("$.siteReadable").value(false));
        mvc.perform(get("/api/v1/works/does-not-exist")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("WORK_NOT_FOUND")).andExpect(jsonPath("$.requestId").isString());
    }
    @Test void adminRejectsMissingOrIncorrectCredentials() throws Exception {
        String body=mapper.writeValueAsString(fixture());
        mvc.perform(post("/api/v1/admin/imports").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token","wrong").contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/admin/imports")).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM works",Integer.class)).isZero();
    }
    @Test void importReplayReturnsSameJobAndNoDuplicates() throws Exception {
        String body=mapper.writeValueAsString(fixture());
        var first=mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).header("Idempotency-Key","stable-key")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andExpect(jsonPath("$.created").value(4)).andReturn();
        var replay=mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).header("Idempotency-Key","stable-key")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn();
        assertThat(replay.getResponse().getContentAsString()).isEqualTo(first.getResponse().getContentAsString());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM works",Integer.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_jobs",Integer.class)).isEqualTo(1);
    }
    @Test void reusedKeyWithChangedContentIsConflictAndDoesNotWrite() throws Exception {
        service.importDataset(fixture(),"same-key");
        ObjectNode changed=mapper.valueToTree(fixture()); changed.put("datasetVersion","changed");
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).header("Idempotency-Key","same-key")
                .contentType(MediaType.APPLICATION_JSON).content(changed.toString())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
        assertThat(service.stats().get("datasetVersion")).isEqualTo("test-fixture-v1");
    }
    @Test void updateReplacesRelationsAndEditionsWithoutDuplication() throws Exception {
        service.importDataset(fixture(),null);
        ObjectNode changed=mapper.valueToTree(fixture());
        ((ObjectNode)changed.withArray("works").get(0)).put("title","Revised bibliographic title");
        var result=service.importDataset(mapper.treeToValue(changed,Dataset.class),null);
        assertThat(result.updated()).isEqualTo(1); assertThat(result.unchanged()).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM editions",Integer.class)).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM work_entities",Integer.class)).isEqualTo(4);
    }
    @Test void unknownReferenceRejectsEntireBatchBeforeWrites() throws Exception {
        ObjectNode invalid=mapper.valueToTree(fixture());
        ((ObjectNode)invalid.withArray("works").get(3)).putArray("sourceIds").add("unknown-source");
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).contentType(MediaType.APPLICATION_JSON).content(invalid.toString()))
                .andExpect(status().isBadRequest());
        for (String table : List.of("works","sources","entities","import_jobs")) assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM "+table,Integer.class)).isZero();
    }
    @Test void invalidRightsAndForgedChineseStatusAreRejected() throws Exception {
        ObjectNode invalid=mapper.valueToTree(fixture());
        ((ObjectNode)invalid.withArray("sources").get(0).get("permissions")).put("llmContext",true);
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).contentType(MediaType.APPLICATION_JSON).content(invalid.toString())).andExpect(status().isBadRequest());
        invalid=mapper.valueToTree(fixture()); ((ObjectNode)invalid.withArray("works").get(0)).put("verifiedChinese",true);
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).contentType(MediaType.APPLICATION_JSON).content(invalid.toString())).andExpect(status().isBadRequest());
        invalid=mapper.valueToTree(fixture()); ((ObjectNode)invalid.withArray("sources").get(0)).put("url","javascript:alert(1)");
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).contentType(MediaType.APPLICATION_JSON).content(invalid.toString())).andExpect(status().isBadRequest());
    }
    @Test void malformedUnknownFieldsAndOversizedPayloadAreBounded() throws Exception {
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).contentType(MediaType.APPLICATION_JSON).content("{bad"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.requestId").isString());
        ObjectNode invalid=mapper.valueToTree(fixture()); invalid.put("fullNovelText","not accepted");
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).contentType(MediaType.APPLICATION_JSON).content(invalid.toString())).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).contentType(MediaType.APPLICATION_JSON).content("x".repeat(2*1024*1024+1)))
                .andExpect(status().isPayloadTooLarge());
    }
    @Test void concurrentDuplicateImportsHaveOneDurableOutcome() throws Exception {
        try (var pool=Executors.newFixedThreadPool(2)) {
            var ready=new CountDownLatch(2); var start=new CountDownLatch(1);
            Callable<ImportResult> task=()-> {ready.countDown();start.await();return service.importDataset(fixture(),"concurrent-key");};
            var first=pool.submit(task);var second=pool.submit(task);
            assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue();start.countDown();
            assertThat(first.get(10,TimeUnit.SECONDS).jobId()).isEqualTo(second.get(10,TimeUnit.SECONDS).jobId());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_jobs",Integer.class)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM works",Integer.class)).isEqualTo(4);
        }
    }
    @Test void missingAdminConfigurationDisablesAdministration() {
        var controller=new AdminController(service,new AdminSecurity(""));
        assertThatThrownBy(()->controller.imports("anything")).isInstanceOfSatisfying(ApiException.class,e->assertThat(e.status()).isEqualTo(503));
        assertThatThrownBy(()->new AdminController(service,new AdminSecurity("short"))).isInstanceOf(IllegalStateException.class);
    }
    @Test void hundredCandidatePageHasBoundedDatabaseRoundTrips() {
        Dataset base=fixture(); var works=new ArrayList<>(base.works());
        Work template=base.works().getFirst(); Edition templateEdition=template.editions().getFirst();
        for (int i=0;i<96;i++) {
            Edition edition=new Edition("bulk-edition-"+i,templateEdition.language(),templateEdition.title(),templateEdition.publisher(),null,null,
                    templateEdition.verification(),templateEdition.sourceIds(),templateEdition.access(),templateEdition.url());
            works.add(new Work("bulk-work-"+i,"Bulk catalogue title "+i,template.chineseTitle(),template.chineseTitleStatus(),template.category(),template.author(),
                    template.series(),template.sequence(),template.kind(),template.year(),template.intro(),template.introStatus(),template.aliases(),false,false,
                    template.sourceIds(),template.entities(),List.of(edition)));
        }
        service.importDataset(new Dataset(1,"query-budget-fixture",base.sources(),base.entities(),works),null);
        SqlCountingConfiguration.EXECUTIONS.set(0);
        var page=service.search(null,null,null,false,100,0);
        int statements=SqlCountingConfiguration.EXECUTIONS.get();
        assertThat((List<?>)page.get("items")).hasSize(100);
        assertThat(statements).as("Actual JDBC executions for a 100-work candidate page").isBetween(1,10);
        @SuppressWarnings("unchecked") var first=(Map<String,Object>)((List<?>)page.get("items")).getFirst();
        assertThat((List<?>)first.get("entities")).hasSize(1);
        assertThat((List<?>)first.get("editions")).isNotEmpty();
    }
    @Test void partialImportCannotInvalidateExistingEntityCategoryRelations() throws Exception {
        Dataset base=fixture();service.importDataset(base,null);
        Source oldSource=base.sources().getFirst();Entity oldEntity=base.entities().getFirst();
        Source changedSource=new Source(oldSource.id(),"Source edit that must roll back",oldSource.url(),oldSource.sourceType(),oldSource.checkedAt(),oldSource.permissions(),oldSource.notes());
        Entity changedEntity=new Entity(oldEntity.id(),"Entity edit that must roll back",oldEntity.englishName(),oldEntity.type(),oldEntity.aliases(),List.of("aos"));
        Edition edition=new Edition("partial-edition-en","en","Partial import fixture","Test publisher",null,null,"verified",List.of(oldSource.id()),"external",oldSource.url());
        Work additional=new Work("partial-work-aos","Partial import fixture",null,"none","aos","Test Author",null,null,"novel",2020,
                "Synthetic partial-import regression fixture.","bibliographic",List.of(),false,false,List.of(oldSource.id()),
                List.of(new Relation(oldEntity.id(),"protagonist",List.of(oldSource.id()),"source_checked")),List.of(edition));
        Dataset partial=new Dataset(1,"inconsistent-partial",List.of(changedSource),List.of(changedEntity),List.of(additional));
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(partial)))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
        assertThat(service.stats().get("datasetVersion")).isEqualTo(base.datasetVersion());
        assertThat(jdbc.queryForList("SELECT category FROM entity_categories WHERE entity_id=?",String.class,oldEntity.id())).containsExactly("fantasy");
        assertThat(jdbc.queryForObject("SELECT name FROM entities WHERE id=?",String.class,oldEntity.id())).isEqualTo(oldEntity.name());
        assertThat(jdbc.queryForObject("SELECT title FROM sources WHERE id=?",String.class,oldSource.id())).isEqualTo(oldSource.title());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM works",Integer.class)).isEqualTo(4);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_jobs",Integer.class)).isEqualTo(1);
    }
    @Test void bootstrapPreservesAdminRevisionsButExplicitImportCanUpdate() throws Exception {
        Dataset base=fixture();
        assertThat(service.initializeIfEmpty(()->base)).isPresent();
        ObjectNode corrected=mapper.valueToTree(base);corrected.put("datasetVersion","admin-revision");
        ((ObjectNode)corrected.withArray("works").get(0)).put("title","Administrator corrected title");
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).contentType(MediaType.APPLICATION_JSON).content(corrected.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.updated").value(1));
        Dataset newerBundle=new Dataset(1,"new-bundle-with-old-fields",base.sources(),base.entities(),base.works());
        var loaded=new AtomicBoolean();
        assertThat(service.initializeIfEmpty(()->{loaded.set(true);return newerBundle;})).isEmpty();
        assertThat(loaded).isFalse();
        assertThat(service.detail(base.works().getFirst().id()).get("title")).isEqualTo("Administrator corrected title");
        assertThat(service.stats().get("datasetVersion")).isEqualTo("admin-revision");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_jobs",Integer.class)).isEqualTo(2);
        mvc.perform(post("/api/v1/admin/imports").header("X-Admin-Token",TOKEN).contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(newerBundle)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.updated").value(1));
        assertThat(service.detail(base.works().getFirst().id()).get("title")).isEqualTo(base.works().getFirst().title());
        assertThat(service.stats().get("datasetVersion")).isEqualTo(newerBundle.datasetVersion());
    }
    @Test void concurrentBootstrapLoadsOnlyOneBundle() throws Exception {
        var loads=new AtomicInteger();
        try (var pool=Executors.newFixedThreadPool(2)) {
            var ready=new CountDownLatch(2);var start=new CountDownLatch(1);
            Callable<Optional<ImportResult>> task=()-> {
                ready.countDown();start.await();
                return service.initializeIfEmpty(()->{loads.incrementAndGet();return fixture();});
            };
            var first=pool.submit(task);var second=pool.submit(task);
            assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue();start.countDown();
            boolean firstLoaded=first.get(10,TimeUnit.SECONDS).isPresent();
            boolean secondLoaded=second.get(10,TimeUnit.SECONDS).isPresent();
            assertThat(firstLoaded ^ secondLoaded).isTrue();
            assertThat(loads.get()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM works",Integer.class)).isEqualTo(4);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM import_jobs",Integer.class)).isEqualTo(1);
        }
    }
    private Dataset fixture() {
        var source=new Source("source-one","Synthetic integration-test source","https://example.com/test-fixture","publisher","2026-10-20",new Permissions(true,false,false,false),"Synthetic test data, not a real publication claim");
        var entities=new ArrayList<Entity>();var works=new ArrayList<Work>();
        for (String category : List.of("fantasy","aos","30k","40k")) {
            String entityId="entity-"+category;
            entities.add(new Entity(entityId,"测试人物 "+category,"Test Hero "+category,"character",List.of("共同别名"),List.of(category)));
            var editions=new ArrayList<Edition>();
            editions.add(new Edition("edition-"+category+"-en","en","Test title "+category,"Test publisher",null,null,"verified",List.of("source-one"),"external",source.url()));
            boolean chinese=category.equals("30k");
            if (chinese) editions.add(new Edition("edition-30k-zh","zh-CN","测试中文标题","测试出版社","测试译者",null,"verified",List.of("source-one"),"external",source.url()));
            works.add(new Work("work-"+category,"Test title "+category,chinese ? "测试中文标题":"工作译名 "+category,chinese ? "official":"working",category,"Test Author","Test Series",1.0,"novel",2020,
                    "Synthetic bibliographic fixture for integration tests.","bibliographic",List.of("测试作品 "+category),chinese,false,List.of("source-one"),
                    List.of(new Relation(entityId,"protagonist",List.of("source-one"),"source_checked")),editions));
        }
        return new Dataset(1,"test-fixture-v1",List.of(source),entities,works);
    }
}
