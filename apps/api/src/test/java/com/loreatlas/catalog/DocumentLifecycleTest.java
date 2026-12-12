package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.Cookie;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.MockMvcPrint;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

@SpringBootTest(properties="loreatlas.purge.delay=3600000")
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@ContextConfiguration(initializers = CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class DocumentLifecycleTest {
    static final String BASE = "/api/v1/imports", TITLE = "Synthetic private title";
    static final byte[] BODY = "第一章 书目\nHorus Rising\n第二章 路线\nFalse Gods".getBytes(UTF_8);
    @Autowired DocumentLifecycleService lifecycle;
    @Autowired AccountService accounts;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired MockMvc mvc;
    IssuedSession owner;

    @DynamicPropertySource static void secret(DynamicPropertyRegistry registry) {
        String key = Base64.getEncoder().encodeToString(new SecureRandom().generateSeed(32));
        registry.add("LOREATLAS_DOCUMENT_KEY", () -> key);
    }

    @BeforeEach void setup() {
        jdbc.update("DELETE FROM accounts");
        owner = user("uploader");
    }

    private IssuedSession user(String username) {
        return accounts.register(new Registration(username, UUID.randomUUID().toString(), username), null);
    }

    private ResultActions as(IssuedSession session, MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.cookie(new Cookie(AccountSecurity.COOKIE_NAME, session.cookieToken()))
                .header("Origin", "http://localhost:3000").header("X-CSRF-Token", session.session().csrfToken()));
    }

    private static String hash(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private ObjectNode body(byte[] bytes) throws Exception {
        return mapper.createObjectNode().put("title", TITLE).put("format", "txt")
                .put("byteLength", bytes.length).put("sha256", hash(bytes)).put("consent", true);
    }

    private MockHttpServletRequestBuilder create(JsonNode body) {
        return post(BASE).contentType("application/json").content(body.toString());
    }

    private JsonNode ok(ResultActions action) throws Exception {
        return mapper.readTree(action.andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString(UTF_8));
    }

    private String start(byte[] bytes) throws Exception {
        return ok(as(owner, create(body(bytes)))).get("uploadId").asText();
    }

    private static String part(String id, int index) { return BASE + "/" + id + "/parts/" + index; }
    private static String complete(String id) { return BASE + "/" + id + "/complete"; }

    private static MockHttpServletRequestBuilder upload(String id, int index, byte[] value) throws Exception {
        return put(part(id, index)).contentType("application/octet-stream").header("X-Part-SHA256", hash(value)).content(value);
    }

    static final String DOCS="/api/v1/me/documents";
    private String attach(IssuedSession actor, String field, String value) throws Exception {
        return ok(as(actor, post(DOCS+"/links").contentType("application/json")
                .content(mapper.createObjectNode().put(field,value).put("consent",true).toString())))
                .get("revisionId").asText();
    }
    private String publish(IssuedSession reader) throws Exception {
        String key = ok(as(reader,create(body(BODY)))).get("uploadId").asText();
        ok(as(reader,upload(key,0,BODY)));
        return ok(as(reader,post(complete(key)))).get("revisionId").asText();
    }

    private String chapters(String id) { return "/api/v1/documents/"+id+"/chapters/"; }

    @Test void servesOneChapterWithoutExportAndRechecksExpiry() throws Exception {
        var id = publish(owner);
        var path = chapters(id);
        mvc.perform(get(path+0)).andExpect(status().isNotFound());
        as(user("other"),get(path+0)).andExpect(status().isNotFound());
        jdbc.update("DELETE FROM document_grant_uses WHERE use_name='export' AND grant_id IN (SELECT id FROM document_grants WHERE revision_id=?)",id);
        var first = ok(as(owner,get(path+0)));
        assertThat(first.get("total").asInt()).isEqualTo(2);
        assertThat(first.get("title").asText()).isEqualTo("第一章 书目");
        assertThat(first.at("/paragraphs/0").asText()).isEqualTo("Horus Rising");
        assertThat(first.toString()).doesNotContain("False Gods","sha256","evidence","uploadId");
        as(owner,get(path+2)).andExpect(status().isNotFound());
        jdbc.update("UPDATE document_grants SET expires_at=granted_at+INTERVAL '0.000001' SECOND WHERE revision_id=?",id);
        as(owner,get(path+1)).andExpect(status().isNotFound());
        as(owner,get(path+0)).andExpect(status().isNotFound());
    }

    @Test void referenceRemovalAndLastGrantRevocationDoNotUnlockCopies() throws Exception {
        String id=attach(owner,"matchKey",hash(BODY));
        var receipt=ok(as(owner,delete(DOCS+"/"+id)));
        lifecycle.drain();
        assertThat(ok(as(owner,delete(DOCS+"/"+id)))).isEqualTo(receipt);
        assertThat(attach(owner,"matchKey",hash(BODY))).isNotEqualTo(id);
        var hosted=publish(owner);
        var grant=jdbc.queryForObject("SELECT id FROM document_grants WHERE revision_id=?",String.class,hosted);
        assertThat(grants.revoke(grant)).isTrue();
        as(owner,get(chapters(hosted)+0)).andExpect(status().isNotFound());
        lifecycle.drain();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_uploads WHERE revision_id=?",Integer.class,hosted)).isZero();
    }

    @Autowired DocumentGrantService grants;

    @Test void immediateNewOptInAndReimportNeverReusePurgedIdentities() throws Exception {
        var before=publish(owner);
        ok(as(owner,delete(DOCS+"/"+before)));
        var after=publish(owner);
        assertThat(after).isNotEqualTo(before);
        var previous=attach(owner,"matchKey",hash(BODY));
        ok(as(owner,delete(DOCS+"/"+previous)));
        var fresh=attach(owner,"matchKey",hash(BODY));
        assertThat(fresh).isNotEqualTo(previous);
        lifecycle.drain();
        ok(as(owner,get(chapters(after)+1)));
        assertThat(ok(as(owner,get(DOCS+"/"+fresh+"/state"))).path("version").asInt()).isZero();
    }

    @Test void deletionIsScopedImmediateAndReplayable() throws Exception {
        var other = user("other");
        var a = publish(owner);
        var b = publish(other);
        var path = DOCS+"/"+a;
        attach(owner,"revisionId",a);
        as(other,delete(path)).andExpect(status().isNotFound());
        mvc.perform(delete(path).cookie(new Cookie(AccountSecurity.COOKIE_NAME,owner.cookieToken())))
                .andExpect(status().isForbidden());
        var receipt = ok(as(owner,delete(path)));
        assertThat(receipt.get("purgeId").asText()).isNotBlank();
        as(owner,get(chapters(a)+0)).andExpect(status().isNotFound());
        as(owner,get(path+"/state")).andExpect(status().isNotFound());
        assertThat(ok(as(owner,get(BASE))).get("items")).isEmpty();
        assertThat(ok(as(owner,delete(path)))).isEqualTo(receipt);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_revisions WHERE id=?",Integer.class,a)).isOne();
        lifecycle.drain();
        lifecycle.drain();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_revisions WHERE id=?",Integer.class,a)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_states WHERE revision_id=?",Integer.class,a)).isZero();
        assertThat(ok(as(owner,delete(path)))).isEqualTo(receipt);
        assertThat(ok(as(other,get(chapters(b)+1))).at("/paragraphs/0").asText()).isEqualTo("False Gods");
        as(other,delete(path)).andExpect(status().isNotFound());
    }
}
