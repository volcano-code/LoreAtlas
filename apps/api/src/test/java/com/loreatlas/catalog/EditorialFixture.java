package com.loreatlas.catalog;

import static com.loreatlas.catalog.DocumentGrantService.*;
import static com.loreatlas.catalog.DocumentGrantService.Use.*;

import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.test.web.servlet.MockMvc;
import jakarta.servlet.http.Cookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties="loreatlas.purge.delay=3600000")
@AutoConfigureMockMvc(print=MockMvcPrint.NONE)
@ActiveProfiles("test")
@ContextConfiguration(initializers = CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
abstract class EditorialFixture {
    @Autowired MockMvc mvc;
    AccountModels.IssuedSession owner;
    Cookie cookie() { return new Cookie(AccountSecurity.COOKIE_NAME,owner.cookieToken()); }
    @Autowired JdbcTemplate db;
    @Autowired AccountService accounts;
    @Autowired DocumentGrantService grants;
    @Autowired TranslationAccess access;
    @Autowired TranslationRevisionService edits;
    @Autowired AlignmentService alignment;
    @Autowired TranslationExportService exports;
    @Autowired PersonalGlossaryService imports;
    @Autowired GlossaryService glossaries;
    @Autowired GlossaryImpactService impact;

    String actor, job, revision, grant;
    String glossary = "warhammer-1";
    static String id() { return UUID.randomUUID().toString(); }

    @DynamicPropertySource static void secret(DynamicPropertyRegistry config) {
        String key=Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
        config.add("LOREATLAS_DOCUMENT_KEY",()->key);
    }

    @BeforeEach void data() {
        db.update("DELETE FROM accounts");
        owner=accounts.register(new AccountModels.Registration("test_editor",id(),"Fixture"),null);
        actor=owner.session().user().id();
        var expiry=OffsetDateTime.now().plusDays(1);
        String digest=AccountService.digest(job=id());
        var registered=grants.register(null,null,actor,digest,List.of(new Grant(Scope.OWNER,null,
                Set.of(HOST,READ,TRANSLATE,EXPORT),"test-fixture",null,expiry)));
        revision=registered.revisionId();
        grant=registered.grantIds().getFirst();
        db.update("UPDATE document_revisions SET glossary_universe='30k' WHERE id=?",revision);
        db.update("""
                INSERT INTO document_uploads(id,owner_account_id,encrypted_title,format,byte_length,content_sha256,
                    evidence_ref,grant_expires_at,created_at,revision_id,encrypted_manifest,allow_translate)
                VALUES(?,?,?,'txt',1,?,'test-fixture',?,CURRENT_TIMESTAMP,?,?,TRUE)
                """,id(),actor,new byte[32],digest,expiry,revision,new byte[32]);
        db.update("""
                INSERT INTO translation_jobs(id,account_id,revision_id,quote_id,request_key,scope,glossary_version,
                    model,tariff_version,estimated_tokens,status,completed,total)
                VALUES(?,?,?,?,?,'chapter',?,'fixture','test',100,'succeeded',4,4)
                """,job,actor,revision,id(),id(),glossary);
        for (int i=0;i<4;i++) {
            String source=i==3 ? "Other 87 {user}" : "Horus "+i;
            String target=i==3 ? "其他 87 {user}" : "荷鲁斯 "+i;
            db.update("""
                    INSERT INTO translation_segments(job_id,ordinal,chapter,block_index,source_text,target_text,term_ids)
                    VALUES(?,?,0,?,?,?,?)
                    """,job,i,i,access.encrypt(source,job+":"+i+":source"),access.encrypt(target,job+":"+i+":target"),
                    i==3?"[]":"[\"horus-lupercal-30k\"]");
        }
    }

    void change(int ordinal,long version,String action,String text) {
        edits.revise(actor,job,ordinal,new TranslationRevisionService.Edit(action,version,text,null,null));
    }
}
