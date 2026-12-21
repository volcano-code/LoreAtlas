package com.loreatlas.catalog;

import static com.loreatlas.catalog.TranslationJobService.*;
import static com.loreatlas.catalog.TranslationClient.*;
import static org.assertj.core.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties={"LOREATLAS_TRANSLATION_URL=http://127.0.0.1:18098",
        "loreatlas.translation.worker-enabled=false", "loreatlas.purge.delay=3600000"})
@ActiveProfiles("test")
@ContextConfiguration(initializers=CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
abstract class TranslationFixture {
    @Autowired JdbcTemplate db;
    @Autowired AccountService accounts;
    @Autowired DocumentImportService imports;
    @Autowired DocumentGrantService grants;
    @Autowired TranslationJobService service;
    @Autowired TranslationDispatch dispatch;
    @Autowired TranslationRecoveryService recovery;
    @Autowired UsageLedger ledger;
    static String id(){return UUID.randomUUID().toString();}
    String actor;
    @DynamicPropertySource static void keys(DynamicPropertyRegistry registry) {
        String key=Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
        String token=id();
        registry.add("LOREATLAS_DOCUMENT_KEY",()->key);
        registry.add("LOREATLAS_TRANSLATION_SECRET",()->token);
    }
    @BeforeEach void setup(){
        db.update("DELETE FROM accounts");
        actor=accounts.register(new AccountModels.Registration("test_translator",id(),"Fixture"),null).session().user().id();
    }
    String upload(String content,boolean allowed) {
        byte[] bytes=content.getBytes(StandardCharsets.UTF_8);
        String hash=AccountService.digest(content);
        var req=new DocumentImportService.Request("Synthetic","txt",bytes.length,hash,true,
                null,null,null,null,null,allowed);
        String file=imports.create(actor,req).uploadId();
        imports.put(actor,file,0,hash,bytes);
        return imports.complete(actor,file).revisionId();
    }
    Plan book(String rev){return new Plan(rev,"book",null,null,null,null,null,null);}
    Job start(Plan plan) throws Exception {
        return service.start(actor,new Start(service.quote(actor,plan).quoteId(),true,id()));
    }
    Job one() throws Exception {return start(book(upload("Synthetic archive",true)));}
    Job control(Job job,String action) {
        return service.control(actor,job.jobId(),new Control(action,job.version()));
    }
    TranslationDispatch.Work work() {
        var work=dispatch.prepare(dispatch.claim());
        assertThat(dispatch.ready(work)).isTrue();
        return work;
    }
    void complete(TranslationDispatch.Work work){
        var targets=work.batch().segments().stream().collect(Collectors.toMap(Part::id,p->"档案"+p.id()));
        dispatch.receive(work,new Reply(Outcome.OK,new BudgetService.Usage(15,10,1),targets));
    }
}

class TranslationJobTest extends TranslationFixture {
    @Test void explicitRightsAndConsentAreRequiredAgainAtDispatchAndReturn() throws Exception {
        String content="Synthetic archive";
        var readOnly=upload(content,false);
        assertThat(service.capabilities(actor,readOnly).canTranslate()).isFalse();
        assertThatThrownBy(()->service.quote(actor,book(readOnly))).isInstanceOf(ApiException.class);
        assertThatThrownBy(()->upload(content,true)).isInstanceOf(ApiException.class);
        assertThat(service.capabilities(actor,readOnly).canTranslate()).isFalse();
        var revision=upload(content+" second edition",true);
        assertThat(revision).isNotEqualTo(readOnly);
        var quote=service.quote(actor,book(revision));
        assertThatThrownBy(()->service.start(actor,new Start(quote.quoteId(),false,id()))).isInstanceOf(ApiException.class);
        var job=service.start(actor,new Start(quote.quoteId(),true,id()));
        var work=work();
        assertThatThrownBy(()->service.segments(id(),job.jobId(),0,1)).isInstanceOf(ApiException.class);
        grants.revoke(db.queryForObject("SELECT id FROM document_grants WHERE revision_id=?",String.class,revision));
        assertThatThrownBy(()->dispatch.ready(work)).isInstanceOf(ApiException.class);
        complete(work);
        assertThat(ledger.entry(work.batch().requestId()).state()).isEqualTo("settled");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM translation_segments WHERE target_text IS NOT NULL",Integer.class)).isZero();
        assertThatThrownBy(()->service.events(actor,job.jobId(),0)).isInstanceOf(ApiException.class);
        assertThat(service.list(actor).get("items")).isEmpty();
    }

    @Test void simultaneousClaimsAndDuplicateStartsOnlyRunOnce() throws Exception {
        var rev=upload("Chapter One\nFirst record\nNext record",true);
        var quote=service.quote(actor,new Plan(rev,"selection",0,0,0,null,null,null));
        var request=new Start(quote.quoteId(),true,id());
        try (var pool=Executors.newFixedThreadPool(2)){
            var left=pool.submit(()->service.start(actor,request));
            var right=pool.submit(()->service.start(actor,request));
            var job=left.get();
            assertThat(right.get().jobId()).isEqualTo(job.jobId());
            var claims=pool.invokeAll(List.<Callable<TranslationDispatch.Claim>>of(dispatch::claim,dispatch::claim));
            var winners=new ArrayList<TranslationDispatch.Claim>();
            for(var claim:claims) if(claim.get()!=null) winners.add(claim.get());
            assertThat(winners).hasSize(1);
            var work=dispatch.prepare(winners.getFirst());
            assertThatThrownBy(()->control(job,"pause")).isInstanceOf(ApiException.class);
            control(service.get(actor,job.jobId()),"cancel");
            assertThat(dispatch.ready(work)).isFalse();
            complete(work);
            assertThat(service.get(actor,job.jobId()).status()).isEqualTo("cancelled");
            assertThat(service.get(actor,job.jobId()).completed()).isZero();
            assertThat(dispatch.claim()).isNull();
        }
    }

    @Test void largeResultsSurvivePauseResumeCompactionAndReplay() throws Exception {
        var rev=upload("Synthetic entry.\n".repeat(280),true);
        var first=start(book(rev));
        assertThat(first.total()).isGreaterThanOrEqualTo(280);
        var active=work();
        var paused=control(service.get(actor,first.jobId()),"pause");
        complete(active);
        assertThat(dispatch.claim()).isNull();
        assertThatThrownBy(()->control(paused,"resume")).isInstanceOf(ApiException.class);
        var latest=service.get(actor,first.jobId());
        assertThat(latest.status()).isEqualTo("paused");
        int count=latest.completed();
        control(latest,"resume");
        while(count<first.total()) {
            var batch=work();
            var values=batch.batch().segments().stream().collect(Collectors.toMap(Part::id,p->"测试".repeat(1500)));
            dispatch.receive(batch,new Reply(Outcome.OK,new BudgetService.Usage(800,100,0),values));
            count+=values.size();
        }
        var done=service.get(actor,first.jobId());
        assertThat(done.status()).isEqualTo("succeeded");
        assertThat(done.version()).isGreaterThan(128);
        var events=service.events(actor,done.jobId(),0);
        assertThat(events).containsOnlyOnce("event: progress").contains("succeeded").doesNotContain("Synthetic","测试");
        assertThat(service.events(actor,done.jobId(),done.version())).startsWith(": up to date");
        assertThat(service.events(actor,done.jobId(),done.version()-1)).containsOnlyOnce("event: progress");
        long bytes=0;
        for(int n=0;n<count;n+=50) {
            var rows=(List<?>)service.segments(actor,done.jobId(),n,50).get("items");
            for(Object row:rows) bytes+=((String)((Map<?,?>)row).get("target")).getBytes(StandardCharsets.UTF_8).length;
        }
        assertThat(bytes).isGreaterThan(2*1024*1024);
        var cached=start(book(rev));
        while(true){
            var claim=dispatch.claim();
            if(claim==null) break;
            assertThat(dispatch.prepare(claim)).isNull();
        }
        assertThat(service.get(actor,cached.jobId()).cacheHits()).isEqualTo(count);
        assertThat(service.get(actor,cached.jobId()).usage().inputTokens()).isZero();
    }
}
