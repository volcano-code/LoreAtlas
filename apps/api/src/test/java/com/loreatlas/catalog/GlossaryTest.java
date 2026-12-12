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
class GlossaryTest {
    static final String BASE = "/api/v1/imports", TITLE = "Synthetic private title";
    static final byte[] BODY = "第一章 书目\nSons of Horus, Horus Lupercal. HORUS Horusian.\nprivate detail".getBytes(UTF_8);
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

    static final String G="/api/v1/glossaries/", ME="/api/v1/me/glossaries", ADMIN="/api/v1/admin/glossaries";
    static final String TOKEN="test-only-administrator-token-32-characters";

    private String revision() throws Exception {
        jdbc.update("DELETE FROM works WHERE id='test-book'");
        jdbc.update("""
            INSERT INTO works(id,title,chinese_title_status,category,author,kind,intro,intro_status,verified_chinese,site_readable,content_hash)
            VALUES('test-book','Synthetic','none','30k','Fixture','novel','Fixture','bibliographic',false,false,?)
            """,hash(BODY));
        jdbc.update("INSERT INTO editions(id,work_id,language,title,verification,access) VALUES('test-ed','test-book','en','Fixture','unverified','unavailable')");
        var key=ok(as(owner,create(body(BODY).put("workId","test-book").put("editionId","test-ed")))).get("uploadId").asText();
        ok(as(owner,put(BASE+"/"+key+"/parts/0").header("X-Part-SHA256",hash(BODY))
                .contentType("application/octet-stream").content(BODY)));
        return ok(as(owner,post(BASE+"/"+key+"/complete"))).get("revisionId").asText();
    }

    private MockHttpServletRequestBuilder resolve(String id,String version) {
        return post("/api/v1/me/documents/"+id+"/terms").contentType("application/json").content("""
                {"glossaryVersion":"%s","sourceIds":[{"spineIndex":0,"blockId":0}]}
                """.formatted(version));
    }

    @Test void seedMatchesLongestAtWordBoundariesWithoutEchoingContent() throws Exception {
        var terms=ok(mvc.perform(get(G+"warhammer-1"))).path("terms");
        assertThat(terms.size()).isGreaterThanOrEqualTo(24);
        var id=revision();
        var found=ok(as(owner,resolve(id,"warhammer-1")));
        assertThat(found.size()).isEqualTo(3);
        assertThat(found.at("/0/translation").asText()).isEqualTo("荷鲁斯之子");
        assertThat(found.at("/1/translation").asText()).isEqualTo("荷鲁斯");
        assertThat(found.at("/2/translation").asText()).isEqualTo("荷鲁斯");
        assertThat(found.toString()).doesNotContain("private detail","Horusian");
        as(user("stranger"),resolve(id,"warhammer-1")).andExpect(status().isNotFound());
        jdbc.update("UPDATE document_grants SET revoked_at=CURRENT_TIMESTAMP WHERE revision_id=?",id);
        as(owner,resolve(id,"warhammer-1")).andExpect(status().isNotFound());
    }

    private ObjectNode term(String id,String universe,String work) {
        var node=mapper.createObjectNode().put("id",id).put("original","Horus").put("translation","译名"+id)
                .put("universe",universe).put("faction", "test").put("workId",work).put("status","working");
        node.putArray("aliases").add("Horus Lupercal");
        node.putArray("sourceIds").add("test-source");
        return node;
    }

    private MockHttpServletRequestBuilder publish(ObjectNode body) {
        return post(ADMIN).header("X-Admin-Token",TOKEN).contentType("application/json").content(body.toString());
    }

    @Test void scopeConflictPersonalChoiceAndImmutableReleases() throws Exception {
        var id=revision();
        jdbc.update("DELETE FROM glossary_versions WHERE version_id LIKE 'fixture-%'");
        jdbc.update("DELETE FROM sources WHERE id='test-source'");
        jdbc.update("""
            INSERT INTO sources VALUES('test-source','Fixture','https://example.org/test','publisher',
                '2026-12-13',true,false,false,false,'fixture')
            """);
        var release=mapper.createObjectNode().put("version","fixture-one");
        var terms=release.putArray("terms");
        terms.add(term("fallback",null,null)).add(term("wrong","40k",null)).add(term("local","30k",null));
        terms.add(term("book","30k","test-book")).add(term("conflict","30k","test-book"));
        ok(mvc.perform(publish(release)));
        var first=ok(as(owner,resolve(id,"fixture-one")));
        assertThat(first.at("/0/status").asText()).isEqualTo("review_required");
        assertThat(first.at("/0/translation").isNull()).isTrue();
        assertThat(first.at("/0/termIds").toString()).isEqualTo("[\"book\",\"conflict\"]");
        terms.remove(4);
        mvc.perform(publish(release)).andExpect(status().isConflict());
        ok(mvc.perform(publish(release.put("version","fixture-two"))));
        assertThat(ok(as(owner,resolve(id,"fixture-two"))).at("/0/translation").asText()).isEqualTo("译名book");
        var choice=post(ME).contentType("application/json")
                .content("{\"baseVersion\":\"fixture-one\",\"preferredIds\":[\"local\"]}");
        var fork=ok(as(owner,choice)).get("version").asText();
        assertThat(ok(as(owner,resolve(id,fork))).at("/0/translation").asText()).isEqualTo("译名local");
        as(user("reader"),get(G+fork)).andExpect(status().isNotFound());
        mvc.perform(get(G+fork)).andExpect(status().isNotFound());
        terms.remove(3);
        ok(mvc.perform(publish(release.put("version","fixture-three"))));
        assertThat(ok(as(owner,resolve(id,"fixture-three"))).at("/0/translation").asText()).isEqualTo("译名local");
        assertThat(ok(as(owner,resolve(id,"fixture-one")))).isEqualTo(first);
        terms.add(term("invalid","40k","test-book"));
        mvc.perform(publish(release.put("version","fixture-invalid"))).andExpect(status().isBadRequest());
        terms.remove(3);
        ((ObjectNode)terms.get(0)).withArray("sourceIds").add("unknown");
        mvc.perform(publish(release)).andExpect(status().isBadRequest());
    }

    @Test void rejectsUnauthorizedPublicationAndUnboundedOrMixedBlocks() throws Exception {
        mvc.perform(post(ADMIN).contentType("application/json").content("{\"version\":\"x\",\"terms\":[]}"))
                .andExpect(status().isUnauthorized());
        var id=revision();
        for(String blocks:List.of("[]","[{}]","[{\"spineIndex\":0,\"blockId\":9999}]",
                "[{\"spineIndex\":0,\"blockId\":0},{\"spineIndex\":1,\"blockId\":0}]")) {
            as(owner,resolve(id,"warhammer-1").content("{\"glossaryVersion\":\"warhammer-1\",\"sourceIds\":"+blocks+"}"))
                    .andExpect(status().isBadRequest());
        }
        as(owner,resolve(id,"missing")).andExpect(status().isNotFound());
    }
}
