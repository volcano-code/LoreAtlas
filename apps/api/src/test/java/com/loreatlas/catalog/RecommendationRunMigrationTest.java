package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import static com.loreatlas.catalog.Models.*;
import static com.loreatlas.catalog.ReadingModels.*;
import static com.loreatlas.catalog.ReviewModels.*;
import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

class RecommendationRunMigrationTest {
    @Test void populatedV4ToV5PreservesEveryExistingTableAndEnablesRunsForOldSession() {
        String url=System.getenv().getOrDefault("SPRING_DATASOURCE_URL","");
        Assumptions.assumeTrue(url.startsWith("jdbc:postgresql:"),"V4 to V5 upgrade requires the dedicated PostgreSQL database");
        assertThat(url.matches("jdbc:postgresql://[^/]+/loreatlas_test(?:\\?.*)?")).isTrue();
        String user=System.getenv().getOrDefault("SPRING_DATASOURCE_USERNAME","loreatlas");
        String password=System.getenv().getOrDefault("SPRING_DATASOURCE_PASSWORD","");
        var admin=new JdbcTemplate(new DriverManagerDataSource(url,user,password));
        String schema="m6_upgrade_"+UUID.randomUUID().toString().replace("-","");
        admin.execute("CREATE SCHEMA "+schema);
        try {
            var source=new DriverManagerDataSource(url,user,password); source.setSchema(schema);
            var jdbc=new JdbcTemplate(source); var transactions=new TransactionTemplate(new DataSourceTransactionManager(source));
            var mapper=new ObjectMapper().findAndRegisterModules(); var hasher=new PasswordHasher();
            var accounts=new AccountService(jdbc,hasher); var catalogue=new CatalogueService(jdbc,mapper,new DatasetValidator());
            var shelves=new BookshelfService(jdbc,catalogue); var reviews=new ReviewService(jdbc,catalogue,mapper);
            var plans=new ReadingPlanService(jdbc,mapper,catalogue,shelves,routes());
            Flyway previous=Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).createSchemas(false)
                    .locations("classpath:db/migration").target("4").load();
            assertThat(previous.migrate().migrationsExecuted).isEqualTo(4);
            var identities=Objects.requireNonNull(transactions.execute(status->{
                catalogue.importDataset(dataset(),"synthetic-m6-upgrade");
                String secret="synthetic-upgrade-passphrase-"+UUID.randomUUID();
                var first=accounts.register(new Registration("m6_upgrade_owner",secret,"Synthetic upgrade owner"),null);
                var other=accounts.register(new Registration("m6_upgrade_other",secret,"Synthetic upgrade other"),null);
                shelves.put(first.session().user().id(),"upgrade-one",new ShelfChange("read",0L));
                shelves.put(first.session().user().id(),"upgrade-two",new ShelfChange("reading",0L));
                var context=reviews.context("upgrade-one");
                var correction=reviews.submit(first.session().user().id(),new Submission("upgrade-one",context.baseRevision(),
                        mapper.createObjectNode().put("author","Corrected synthetic author"),"Synthetic private correction.",
                        List.of(new EvidenceInput("upgrade-source","Synthetic locator","Synthetic public justification."))),"synthetic-upgrade-review");
                reviews.review(correction.id(),new Decision("approve","Synthetic reviewer note."));
                var preview=plans.previewForAccount(first.session().user().id(),new AccountPreviewRequest("upgrade-route",null,false));
                plans.save(first.session().user().id(),new SaveRequest("upgrade-route",null,false,preview.revision()));
                return List.of(first,other);
            }));
            var before=snapshot(jdbc,schema); var history=history(jdbc); var session=accounts.resolve(identities.getFirst().cookieToken());
            var shelf=mapper.valueToTree(shelves.list(session.user().id())); var plan=mapper.valueToTree(plans.list(session.user().id()));
            var approved=mapper.valueToTree(reviews.history("upgrade-one",50,0));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_plans",Integer.class)).isEqualTo(1);
            Flyway next=Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema).createSchemas(false)
                    .locations("classpath:db/migration").target("5").load();
            assertThat(next.migrate().migrationsExecuted).isEqualTo(1); assertThat(next.info().current().getVersion().toString()).isEqualTo("5");
            assertPreserved(jdbc,schema,before); assertThat(history(jdbc).equals(history)).isTrue();
            assertThat(Objects.equals(accounts.resolve(identities.getFirst().cookieToken()),session)).as("Existing session remains valid").isTrue();
            assertThat(mapper.valueToTree(shelves.list(session.user().id())).equals(shelf)).isTrue();
            assertThat(mapper.valueToTree(plans.list(session.user().id())).equals(plan)).isTrue();
            assertThat(mapper.valueToTree(reviews.history("upgrade-one",50,0)).equals(approved)).isTrue();
            var bridge=new AccountRecommendations(shelves,mapper,"http://127.0.0.1:18081",15000);
            var runs=new RecommendationRunService(jdbc,mapper,bridge,shelves);
            var created=Objects.requireNonNull(transactions.execute(status->runs.create(session.user().id(),
                    new RecommendationRequest("40k","40k",null,false,3,List.of(),true,"baseline"),"synthetic-old-account-run")));
            assertThat(created.run().effectiveExcludeWorkIds()).containsExactly("upgrade-one");
            assertThat(runs.list(identities.getLast().session().user().id(),20,0).get("total")).isEqualTo(0);
            assertPreserved(jdbc,schema,before);
        } finally { admin.execute("DROP SCHEMA "+schema+" CASCADE"); }
    }
    private static Map<String,List<String>> snapshot(JdbcTemplate jdbc,String schema) {
        var output=new TreeMap<String,List<String>>();
        var tables=jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema=? AND table_type='BASE TABLE' AND table_name<>'flyway_schema_history' ORDER BY table_name",String.class,schema);
        for(String table:tables) {
            if(!table.matches("[a-z_]+")) throw new IllegalStateException("Unexpected synthetic schema table");
            output.put(table,jdbc.queryForList("SELECT row_to_json(t)::text FROM "+table+" t ORDER BY 1",String.class));
        } return output;
    }
    private static void assertPreserved(JdbcTemplate jdbc,String schema,Map<String,List<String>> previous) {
        var current=snapshot(jdbc,schema); var expected=new TreeSet<>(previous.keySet());
        expected.addAll(Set.of("recommendation_dispatch_lock","recommendation_runs","recommendation_run_events"));
        assertThat(current.keySet()).containsExactlyElementsOf(expected);
        previous.forEach((table,rows)->assertThat(Objects.equals(current.get(table),rows)).as("Existing %s rows unchanged",table).isTrue());
    }
    private static List<String> history(JdbcTemplate jdbc) { return jdbc.queryForList("SELECT row_to_json(t)::text FROM flyway_schema_history t WHERE version IN ('1','2','3','4') ORDER BY installed_rank",String.class); }
    private static Dataset dataset() {
        var source=new Source("upgrade-source","Synthetic M6 upgrade source","https://example.com/m6-upgrade","publisher","2026-10-22",new Permissions(true,false,false,false),"Synthetic migration evidence");
        var entity=new Entity("upgrade-entity","测试人物","Synthetic Hero","character",List.of(),List.of("40k"));
        var works=List.of("upgrade-one","upgrade-two").stream().map(id->new Work(id,"Synthetic "+id,null,"none","40k","Synthetic author",null,null,"novel",2020,
                "Synthetic bibliography.","bibliographic",List.of(),false,false,List.of(source.id()),List.of(new Relation(entity.id(),"protagonist",List.of(source.id()),"source_checked")),List.<Edition>of())).toList();
        return new Dataset(1,"synthetic-v4-to-v5",List.of(source),List.of(entity),works);
    }
    private static ReadingRouteCatalogue routes() {
        return new ReadingRouteCatalogue(new RouteFile(1,"synthetic-upgrade",List.of(new RouteDefinition("upgrade-route","Synthetic route","40k",List.of("upgrade-entity"),
                "Synthetic route summary.","editorial","Synthetic ordering.",List.of("upgrade-source"),List.of(
                new RouteStepDefinition("upgrade-one","Synthetic first step.",List.of("upgrade-source")),new RouteStepDefinition("upgrade-two","Synthetic second step.",List.of("upgrade-source")))))));
    }
}
