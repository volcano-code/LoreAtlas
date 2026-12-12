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

@SpringBootTest
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
@ActiveProfiles("test")
@ContextConfiguration(initializers = CatalogueIntegrationTest.DedicatedDatabaseGuard.class)
class ReadingStateTest {
    static final String BASE = "/api/v1/imports", TITLE = "Synthetic private title";
    static final byte[] BODY = "Synthetic private document\n第二行".getBytes(UTF_8);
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
    private ObjectNode change(int version) {
        var body=mapper.createObjectNode().put("expectedVersion",version).put("mutationId",UUID.randomUUID().toString());
        body.putObject("anchor").put("spineIndex",0).put("blockId",0).put("graphemeOffset",0);
        body.putArray("changes");
        return body;
    }
    private MockHttpServletRequestBuilder save(String path, ObjectNode mutation) {
        return put(path).contentType("application/json").content(mutation.toString());
    }
    private String hosted() throws Exception {
        String id=start(BODY);
        ok(as(owner,upload(id,0,BODY)));
        return ok(as(owner,post(complete(id)))).get("revisionId").asText();
    }
    @Test void competingDevicesAndDeletedNotes() throws Exception {
        String id=hosted(), path=DOCS+"/"+id+"/state";
        as(owner,get(path)).andExpect(status().isNotFound());
        assertThat(attach(owner,"revisionId",id)).isEqualTo(id);
        assertThat(ok(as(owner,get(path))).get("version").asInt()).isZero();
        String note=UUID.randomUUID().toString();
        var first=change(0);
        first.withArray("changes").addObject().put("id",note).put("kind","note").put("text","private annotation")
                .set("anchor",first.get("anchor"));
        var saved=ok(as(owner,save(path,first)));
        assertThat(saved.at("/annotations/0/text").asText()).isEqualTo("private annotation");
        assertThat(ok(as(owner,save(path,first)))).isEqualTo(saved);
        as(owner,save(path,first.deepCopy().put("expectedVersion",1))).andExpect(status().isConflict());
        for(int v=1;v<5;v++) ok(as(owner,save(path,change(v))));
        var deletion=change(5);
        deletion.withArray("changes").addObject().put("id",note).put("kind","delete");
        ok(as(owner,save(path,deletion)));
        as(owner,save(path,change(5))).andExpect(status().isConflict()).andExpect(jsonPath("$.version").value(6));
        as(owner,save(path,change(6).set("changes",first.get("changes")))).andExpect(status().isConflict());
        assertThat(ok(as(owner,save(path,first))).get("annotations")).isEmpty();
        var invalid=change(6);
        ((ObjectNode)invalid.get("anchor")).put("blockId",77);
        as(owner,save(path,invalid)).andExpect(status().isBadRequest());
        var other=user("second");
        as(other,get(path)).andExpect(status().isNotFound());
        as(other,save(path,change(6))).andExpect(status().isNotFound());
        mvc.perform(save(path,change(6)).cookie(new Cookie(AccountSecurity.COOKIE_NAME,owner.cookieToken())))
                .andExpect(status().isForbidden());
        jdbc.update("UPDATE document_grants SET revoked_at=CURRENT_TIMESTAMP WHERE revision_id=?",id);
        as(owner,get(path)).andExpect(status().isNotFound());
        as(owner,save(path,first)).andExpect(status().isNotFound());
    }

    @Test void removingPrivateFileAlsoRemovesItsStateAndReceipts() throws Exception {
        String uploadId = start(BODY);
        ok(as(owner,upload(uploadId,0,BODY)));
        String id = ok(as(owner,post(complete(uploadId)))).get("revisionId").asText();
        attach(owner,"revisionId",id);
        String path = DOCS+"/"+id+"/state";
        var mutation = change(0);
        mutation.withArray("changes").addObject().put("id",UUID.randomUUID().toString())
                .put("kind","bookmark").set("anchor",mutation.get("anchor"));
        assertThat(ok(as(owner,save(path,mutation))).at("/annotations/0/kind").asText()).isEqualTo("bookmark");
        as(owner,delete(BASE+"/"+uploadId)).andExpect(status().isNoContent());
        as(owner,save(path,mutation)).andExpect(status().isNotFound());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_states WHERE revision_id=?",Integer.class,id)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM reading_mutations WHERE revision_id=?",Integer.class,id)).isZero();
    }

    @Test void privateMatchRequiresOptInAndOnlyStoresPosition() throws Exception {
        var key=hash(BODY);
        as(owner,post(DOCS+"/links").contentType("application/json")
                .content(mapper.createObjectNode().put("matchKey",key).toString())).andExpect(status().isBadRequest());
        String id=attach(owner,"matchKey",key);
        assertThat(attach(owner,"matchKey",key)).isEqualTo(id);
        assertThat(attach(user("otherreader"),"matchKey",key)).isNotEqualTo(id);
        var path=DOCS+"/"+id+"/state";
        var a=change(0);
        ok(as(owner,save(path,a)));
        assertThat(ok(as(owner,get(path))).get("version").asInt()).isEqualTo(1);
        var forbidden=change(1);
        forbidden.withArray("changes").addObject().put("id",UUID.randomUUID().toString()).put("kind","bookmark")
                .set("anchor",a.get("anchor"));
        as(owner,save(path,forbidden)).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_uploads WHERE revision_id=?",Integer.class,id)).isZero();
    }
}
