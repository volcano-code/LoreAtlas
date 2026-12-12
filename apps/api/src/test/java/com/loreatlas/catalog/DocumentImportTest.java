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
import java.time.OffsetDateTime;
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
class DocumentImportTest {
    static final String BASE = "/api/v1/imports", TITLE = "Synthetic private title";
    static final int PART = 1024 * 1024;
    static final byte[] BODY = "Synthetic private document\n第二行".getBytes(UTF_8);
    static final String ADMIN = "test-only-administrator-token-32-characters";
    @Autowired AccountService accounts;
    @Autowired DocumentGrantService grants;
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

    @Test void outOfOrderPartsResumeWithoutPublishingPartialContent() throws Exception {
        byte[] first = "Example\n".repeat(PART/8).getBytes(UTF_8);
        byte[] data = Arrays.copyOf(first, PART + BODY.length);
        System.arraycopy(BODY, 0, data, PART, BODY.length);
        String id = start(data);
        var pending = ok(as(owner, upload(id, 1, BODY)));
        assertThat(pending.get("received").toString()).isEqualTo("[1]");
        assertThat(pending.get("revisionId").isNull()).isTrue();
        assertThat(pending.path("available").asBoolean()).isFalse();
        assertThat(pending.get("workId").isNull()).isTrue();
        assertThat(pending.get("grantExpiresAt").isNull()).isTrue();
        assertThat(ok(as(owner, create(body(data))))).isEqualTo(pending);
        assertThat(ok(as(owner, upload(id, 1, BODY)))).isEqualTo(pending);
        as(owner, post(complete(id))).andExpect(status().isConflict());
        as(owner, get(part(id, 1))).andExpect(status().isNotFound());
        ok(as(owner, upload(id, 0, first)));
        var published = ok(as(owner, post(complete(id))));
        assertThat(published.get("revisionId").isTextual()).isTrue();
        assertThat(published.path("available").asBoolean()).isTrue();
        assertThat(published.get("expiresAt").isNull()).isTrue();
        assertThat(ok(as(owner, post(complete(id))))).isEqualTo(published);
        assertThat(ok(as(owner, get(BASE))).get("items").get(0)).isEqualTo(published);
        as(owner, get(part(id, 1))).andExpect(status().isOk()).andExpect(content().bytes(BODY))
                .andExpect(header().string("X-Part-SHA256", hash(BODY)));
    }

    @Test void privateGetCanPinTheExpectedSessionEvenWhenAnotherTabChangesTheCookie() throws Exception {
        var switched = user("switched");
        String id = start(BODY);
        ok(as(owner, upload(id, 0, BODY)));
        ok(as(owner, post(complete(id))));
        for (String path : List.of(BASE, part(id, 0))) {
            mvc.perform(get(path).cookie(new Cookie(AccountSecurity.COOKIE_NAME, switched.cookieToken()))
                    .header("X-CSRF-Token", owner.session().csrfToken())).andExpect(status().isForbidden());
            mvc.perform(get(path).header("X-CSRF-Token", owner.session().csrfToken())).andExpect(status().isUnauthorized());
            mvc.perform(get(path).cookie(new Cookie(AccountSecurity.COOKIE_NAME, owner.cookieToken()))
                    .header("X-CSRF-Token", owner.session().csrfToken())).andExpect(status().isOk());
        }
    }

    @Test void authenticationOwnershipAndCsrfApplyToEveryMutation() throws Exception {
        var other = user("outsider");
        mvc.perform(get(BASE)).andExpect(status().isUnauthorized());
        mvc.perform(create(body(BODY)).header("Origin", "http://localhost:3000")).andExpect(status().isUnauthorized());
        mvc.perform(create(body(BODY)).cookie(new Cookie(AccountSecurity.COOKIE_NAME, owner.cookieToken()))
                .header("Origin", "http://localhost:3000")).andExpect(status().isForbidden());
        String id = start(BODY);
        as(other, upload(id, 0, BODY)).andExpect(status().isNotFound());
        as(other, post(complete(id))).andExpect(status().isNotFound());
        as(other, delete(BASE+"/"+id)).andExpect(status().isNotFound());
        ok(as(owner, upload(id, 0, BODY)));
        ok(as(owner, post(complete(id))));
        as(other, get(part(id, 0))).andExpect(status().isNotFound());
        mvc.perform(get(part(id, 0))).andExpect(status().isNotFound());
        assertThat(ok(as(other, get(BASE))).get("items")).isEmpty();
        assertThat(ok(as(other, create(body(BODY)))).path("uploadId").asText()).isNotEqualTo(id);
    }

    @Test void rejectsBadDigestsReplacementsAndLimitsWithoutPublishing() throws Exception {
        as(owner, create(body(BODY).put("consent", false))).andExpect(status().isBadRequest());
        as(owner, create(body(BODY).put("byteLength", 5*PART+1))).andExpect(status().isPayloadTooLarge());
        as(owner, create(body(BODY).put("format","epub").put("byteLength",30*PART+1))).andExpect(status().isPayloadTooLarge());
        as(owner, create(body(BODY).put("format","pdf").put("byteLength",100*PART+1))).andExpect(status().isPayloadTooLarge());
        String id = start(BODY);
        as(owner, create(body(BODY).put("title", "Conflicting"))).andExpect(status().isConflict());
        as(owner, upload(id, -1, BODY)).andExpect(status().isBadRequest());
        as(owner, upload(id, 1, BODY)).andExpect(status().isBadRequest());
        as(owner, upload(id, 0, new byte[PART+1])).andExpect(status().isPayloadTooLarge());
        as(owner, upload(id, 0, new byte[10])).andExpect(status().isBadRequest());
        as(owner, put(part(id,0)).contentType("application/octet-stream").content(BODY)
                .header("X-Part-SHA256", "0".repeat(64))).andExpect(status().isUnprocessableEntity());
        byte[] other = BODY.clone(); other[0]++;
        ok(as(owner, upload(id, 0, other)));
        as(owner, upload(id, 0, BODY)).andExpect(status().isConflict());
        as(owner, post(complete(id))).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("DIGEST_MISMATCH"));
        as(owner, get(part(id, 0))).andExpect(status().isNotFound());
        as(owner, delete(BASE+"/"+id)).andExpect(status().isNoContent());
        assertThat(ok(as(owner, get(BASE))).get("items")).isEmpty();
    }

    @Test void invalidTextLeavesOnlyQuarantinedParts() throws Exception {
        byte[] bytes = {0,1,2};
        String id = start(bytes);
        ok(as(owner, upload(id, 0, bytes)));
        as(owner, post(complete(id))).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error.code").value("INVALID_DOCUMENT"));
        as(owner, get(part(id, 0))).andExpect(status().isNotFound());
        assertThat(ok(as(owner, get(BASE))).at("/items/0/revisionId").isNull()).isTrue();
    }

    @Test void onlyExplicitOctetStreamCanSupplyPartBytes() throws Exception {
        String id = start(BODY);
        as(owner, put(part(id,0)).header("X-Part-SHA256", hash(BODY)).content(BODY))
                .andExpect(status().isUnsupportedMediaType());
        as(owner, upload(id,0,BODY).contentType("multipart/form-data"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.error.code").value("UNSUPPORTED_MEDIA_TYPE"));
        assertThat(ok(as(owner, get(BASE))).at("/items/0/received")).isEmpty();
    }

    @Test void deletionAndRevocationStopPrivateReadsAndStorageIsEncrypted() throws Exception {
        String id = start(BODY);
        ok(as(owner, upload(id, 0, BODY)));
        String revision = ok(as(owner, post(complete(id)))).get("revisionId").asText();
        byte[] title = jdbc.queryForObject("SELECT encrypted_title FROM document_uploads WHERE id=?", byte[].class, id);
        byte[] manifest = jdbc.queryForObject("SELECT encrypted_manifest FROM document_uploads WHERE id=?", byte[].class, id);
        byte[] encrypted = jdbc.queryForObject("SELECT encrypted_bytes FROM document_upload_parts WHERE upload_id=?", byte[].class, id);
        assertThat(new String(title, UTF_8)).doesNotContain(TITLE);
        assertThat(new String(manifest, UTF_8)).doesNotContain("paragraphs");
        assertThat(new String(encrypted, UTF_8)).doesNotContain("Synthetic private");
        assertThat(Arrays.copyOf(title,12)).isNotEqualTo(Arrays.copyOf(encrypted,12));
        assertThat(Arrays.copyOf(manifest,12)).isNotEqualTo(Arrays.copyOf(encrypted,12));
        jdbc.update("UPDATE document_grants SET revoked_at=CURRENT_TIMESTAMP WHERE revision_id=?", revision);
        as(owner, get(part(id, 0))).andExpect(status().isNotFound());
        as(owner, post(complete(id))).andExpect(status().isNotFound());
        JsonNode revoked = ok(as(owner, get(BASE))).at("/items/0");
        assertThat(revoked.path("available").asBoolean()).isFalse();
        assertThat(revoked.path("uploadId").asText()).isEqualTo(id);
        as(owner, delete(BASE+"/"+id)).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_upload_parts WHERE upload_id=?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_revisions WHERE id=?", Integer.class, revision)).isZero();
    }

    @Test void expiryAndCapacityIncludeUnfinishedUploads() throws Exception {
        String id = start(BODY);
        ok(as(owner, upload(id, 0, BODY)));
        jdbc.update("UPDATE document_uploads SET expires_at=? WHERE id=?", OffsetDateTime.now().minusDays(1), id);
        as(owner, post(complete(id))).andExpect(status().isNotFound());
        assertThat(ok(as(owner, get(BASE))).get("items")).isEmpty();
        for (int i=1; i<=3; i++) {
            var request = body(BODY).put("format","pdf").put("sha256",String.valueOf(i).repeat(64)).put("byteLength",100*PART);
            as(owner, create(request)).andExpect(i==3 ? status().isPayloadTooLarge() : status().isOk());
        }
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_upload_parts WHERE upload_id=?", Integer.class, id)).isZero();
    }

    @Test void encryptedPartsCannotBeSubstitutedAcrossOwnersEvenWithTheSameDigest() throws Exception {
        String id = start(BODY);
        var other = user("different");
        String otherId = ok(as(other, create(body(BODY)))).get("uploadId").asText();
        ok(as(owner, upload(id,0,BODY)));
        ok(as(other, upload(otherId,0,BODY)));
        byte[] encrypted = jdbc.queryForObject("SELECT encrypted_bytes FROM document_upload_parts WHERE upload_id=?", byte[].class, otherId);
        jdbc.update("UPDATE document_upload_parts SET encrypted_bytes=? WHERE upload_id=?", encrypted, id);
        as(owner, post(complete(id))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("DOCUMENT_STORAGE_UNAVAILABLE"));
        as(owner, get(part(id,0))).andExpect(status().isNotFound());
    }

    private ResultActions admin(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.header("X-Admin-Token",ADMIN));
    }

    @Test void onlyAdministratorCanPublishAnApprovedEditionAndPublicDeliveryRechecksExport() throws Exception {
        jdbc.update("DELETE FROM works WHERE id='upload-work'");
        jdbc.update("""
                INSERT INTO works(id,title,chinese_title_status,category,author,kind,intro,intro_status,verified_chinese,site_readable,content_hash)
                VALUES('upload-work','Synthetic','none','30k','Fixture','novel','Fixture','bibliographic',false,false,?)
                """, hash(BODY));
        jdbc.update("INSERT INTO editions(id,work_id,language,title,verification,access) VALUES('upload-ed','upload-work','en','Fixture','unverified','unavailable')");
        var request = body(BODY).put("workId","upload-work").put("editionId","upload-ed")
                .put("expiresAt",OffsetDateTime.now().plusDays(1).toString()).put("evidenceRef","synthetic-license");
        admin(create(request)).andExpect(status().isBadRequest());
        request.put("allowExport",true);
        as(owner, create(request)).andExpect(status().isBadRequest());
        String id = ok(admin(create(request))).get("uploadId").asText();
        ok(admin(upload(id,0,BODY)));
        assertThat(ok(mvc.perform(get(BASE).param("workId","upload-work"))).get("items")).isEmpty();
        as(owner, post(complete(id))).andExpect(status().isNotFound());
        jdbc.update("DELETE FROM editions WHERE id='upload-ed'");
        admin(post(complete(id))).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("EDITION_CHANGED"));
        jdbc.update("INSERT INTO editions(id,work_id,language,title,verification,access) VALUES('upload-ed','upload-work','en','Other','unverified','unavailable')");
        admin(post(complete(id))).andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("EDITION_CHANGED"));
        jdbc.update("UPDATE editions SET title='Fixture' WHERE id='upload-ed'");
        var adminResult = ok(admin(post(complete(id))));
        String revision = adminResult.get("revisionId").asText();
        assertThat(adminResult.path("editionId").asText()).isEqualTo("upload-ed");
        assertThat(adminResult.path("workId").asText()).isEqualTo("upload-work");
        assertThat(adminResult.path("evidenceRef").asText()).isEqualTo("synthetic-license");
        assertThat(ok(mvc.perform(get(BASE).param("workId","upload-work"))).at("/items/0/evidenceRef").isNull()).isTrue();
        assertThat(ok(mvc.perform(get(BASE).param("workId","upload-work"))).at("/items/0/revisionId").asText()).isEqualTo(revision);
        mvc.perform(get(part(id,0))).andExpect(status().isOk()).andExpect(content().bytes(BODY));
        jdbc.update("DELETE FROM document_grant_uses WHERE use_name='export' AND grant_id IN (SELECT id FROM document_grants WHERE revision_id=?)",revision);
        mvc.perform(get(part(id,0))).andExpect(status().isNotFound());
        assertThat(ok(mvc.perform(get(BASE).param("workId","upload-work"))).get("items")).isEmpty();
        var inactive = ok(admin(get(BASE))).at("/items/0");
        assertThat(inactive.path("available").asBoolean()).isFalse();
        assertThat(inactive.path("uploadId").asText()).isEqualTo(id);
        admin(delete(BASE+"/"+id)).andExpect(status().isNoContent());
    }

    @Test void absentOrInvalidKeysNeverEnableUploadsOrRevealConfiguration() {
        for (String value : List.of("", "sensitive-malformed!", Base64.getEncoder().encodeToString(new byte[16]))) {
            var storage = new DocumentImportService(jdbc, new DocumentCipher(value), null);
            assertThatThrownBy(() -> storage.list(owner.session().user().id()))
                    .isInstanceOfSatisfying(ApiException.class, error -> {
                        assertThat(error.status()).isEqualTo(503);
                        assertThat(error.code()).isEqualTo("DOCUMENT_STORAGE_DISABLED");
                        assertThat(error.getMessage()).doesNotContain("sensitive");
                    });
        }
    }

    @Test void changingAnUploadsRevisionCannotBorrowSomeoneElsesGrantOrDeleteTheirDocument() throws Exception {
        String id = start(BODY);
        ok(as(owner, upload(id,0,BODY)));
        ok(as(owner, post(complete(id))));
        var other = user("unrelated");
        var grant = new DocumentGrantService.Grant(DocumentGrantService.Scope.OWNER, null,
                Set.of(DocumentGrantService.Use.READ, DocumentGrantService.Use.HOST, DocumentGrantService.Use.EXPORT),
                "synthetic", null, OffsetDateTime.now().plusDays(1));
        String unrelated = grants.register(null,null,other.session().user().id(),hash(BODY),List.of(grant)).revisionId();
        jdbc.update("UPDATE document_uploads SET revision_id=? WHERE id=?", unrelated, id);
        as(owner,get(part(id,0))).andExpect(status().isNotFound());
        as(owner,delete(BASE+"/"+id)).andExpect(status().isServiceUnavailable());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM document_revisions WHERE id=?", Integer.class, unrelated)).isOne();
    }

    @Test void aReplacementGrantForDifferentBytesCannotUnlockAnUpload() throws Exception {
        String id = start(BODY);
        ok(as(owner, upload(id,0,BODY)));
        String revision = ok(as(owner, post(complete(id)))).get("revisionId").asText();
        jdbc.update("UPDATE document_revisions SET content_sha256=? WHERE id=?","1".repeat(64), revision);
        as(owner,get(part(id,0))).andExpect(status().isNotFound());
        assertThat(ok(as(owner,get(BASE))).at("/items/0/available").asBoolean()).isFalse();
    }

    @Test void corruptedManifestDeniesOriginalBytes() throws Exception {
        String id = start(BODY);
        ok(as(owner, upload(id,0,BODY)));
        ok(as(owner, post(complete(id))));
        jdbc.update("UPDATE document_uploads SET encrypted_manifest=? WHERE id=?", new byte[64], id);
        as(owner,get(part(id,0))).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("DOCUMENT_STORAGE_UNAVAILABLE"));
    }
}
