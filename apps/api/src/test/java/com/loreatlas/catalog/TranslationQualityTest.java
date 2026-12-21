package com.loreatlas.catalog;

import static org.assertj.core.api.Assertions.*;
import java.util.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import org.junit.jupiter.api.Test;

class TranslationQualityTest extends EditorialFixture {
    @Test void csvPreviewForkAndImpactOnlyCountUnlockedMatches() {
        String csv="original,translation,universe\r\nHorus Lupercal,全新译名,30k\r\n\"Hello, Captain\",你好船长,";
        var dry=imports.csv(actor,new PersonalGlossaryService.Input(glossary,csv,true));
        assertThat(dry.changed()).isEqualTo(1);
        assertThat(dry.added()).isEqualTo(1);
        assertThat(dry.version()).isNull();
        var input=new PersonalGlossaryService.Input(glossary,csv,false);
        String fork=imports.csv(actor,input).version();
        assertThat(imports.csv(actor,input).version()).isEqualTo(fork);
        assertThat(imports.csv(actor,new PersonalGlossaryService.Input(fork,csv,false)).version()).isEqualTo(fork);
        assertThat(imports.versions(actor)).containsExactly(fork);
        assertThatThrownBy(()->glossaries.read(id(),fork)).isInstanceOf(ApiException.class);
        assertThat(imports.csv(actor,new PersonalGlossaryService.Input(glossary,
                csv+"\r\nHorus Lupercal,冲突,30k",false)).conflicts()).contains("Horus Lupercal");
        assertThat(imports.versions(actor)).hasSize(1);
        change(1,0,"lock",null);
        var affected=impact.preview(actor,job,new GlossaryImpactService.Input(fork,List.of()));
        assertThat(affected.ordinals()).containsExactly(0,2);
        assertThat(affected.lockedOrdinals()).containsExactly(1);
        assertThat(impact.preview(actor,job,new GlossaryImpactService.Input(glossary,List.of())).ordinals()).isEmpty();
    }

    @Test void reviewRequiresResolvedErrorsAndDismissalDoesNotSurviveNewText() {
        change(3,0,"edit","其他 88");
        var fields=edits.describe(job,3,"Other 87 {user}","其他 87 {user}",List.of());
        assertThat(fields.get("findings").toString()).contains("number","placeholder");
        assertThatThrownBy(()->change(3,1,"review",null)).isInstanceOf(ApiException.class);
        edits.revise(actor,job,3,new TranslationRevisionService.Edit("dismiss",1L,"核对理由",null,"number"));
        edits.revise(actor,job,3,new TranslationRevisionService.Edit("dismiss",2L,"标记不适用",null,"placeholder"));
        change(3,3,"review",null);
        change(3,4,"edit","其他 89");
        assertThatThrownBy(()->change(3,5,"review",null)).isInstanceOf(ApiException.class);
        assertThat(edits.history(actor,job,3,0,10).items().getFirst().reviewed()).isFalse();
        assertThat(edits.describe(job,0,"Horus 0","测试 0",List.of("horus-lupercal-30k")).get("findings").toString())
                .contains("term");
    }

    @Test void exportChecksCurrentGrantsAndDoesNotExposeOtherAccounts() {
        change(1,0,"note","私有批注");
        assertThat(exports.export(actor,job,"notes").content()).contains("私有批注").doesNotContain("Horus 1");
        assertThat(exports.export(actor,job,"glossary").content()).contains("original,translation,universe");
        db.update("DELETE FROM document_grant_uses WHERE grant_id=? AND use_name='export'",grant);
        assertThatThrownBy(()->exports.export(actor,job,"translation")).isInstanceOf(ApiException.class);
        assertThatThrownBy(()->exports.export(id(),job,"notes")).isInstanceOf(ApiException.class);
        grants.revoke(grant);
        assertThatThrownBy(()->change(1,1,"note","不允许")).isInstanceOf(ApiException.class);
        db.update("DELETE FROM document_revisions WHERE id=?",revision);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM translation_revisions WHERE job_id=?",Integer.class,job))
                .isZero();
    }

    @Test void apiRequiresPinnedCsrfAndChecksExportPermissionAgain() throws Exception {
        String path="/api/v1/me/translations/"+job;
        String segment=path+"/segments/0";
        String json="{\"baseVersion\":0,\"action\":\"edit\",\"text\":\"荷鲁斯 0\"}";
        mvc.perform(get(path+"/export?format=bilingual")).andExpect(status().isUnauthorized());
        mvc.perform(post(segment+"/revise").cookie(cookie()).header("Origin","http://localhost:3000")
                .contentType("application/json").content(json)).andExpect(status().isForbidden());
        mvc.perform(post(segment+"/revise").cookie(cookie()).header("Origin","http://localhost:3000")
                .header("X-CSRF-Token",owner.session().csrfToken()).contentType("application/json").content(json))
                .andExpect(status().isOk()).andExpect(jsonPath("$.version").value(1));
        mvc.perform(get(segment+"/history?offset=1&limit=1").cookie(cookie()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].action").value("machine"));
        mvc.perform(get(path+"/export?format=bilingual").cookie(cookie()))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store"));
        db.update("DELETE FROM document_grant_uses WHERE grant_id=? AND use_name='export'",grant);
        mvc.perform(get(path+"/export?format=bilingual").cookie(cookie())).andExpect(status().isNotFound());
    }

    @Test void privateGlossaryCsvStaysEncryptedAndDoesNotInvokeSpreadsheetFormulas() {
        String csv="original,translation,universe\r\n=example,＋示例,30k";
        String fork=imports.csv(actor,new PersonalGlossaryService.Input(glossary,csv,false)).version();
        var saved=glossaries.read(actor,fork);
        assertThat(PersonalGlossaryService.export(saved)).contains("'=example","'＋示例");
        assertThat(db.queryForObject("SELECT payload FROM glossary_versions WHERE version_id=?",String.class,fork))
                .doesNotContain("example","示例");
        var pref=new GlossaryService.Preference(fork,List.of(saved.terms().getLast().id()));
        var selected=glossaries.prefer(actor,pref);
        assertThat(selected.terms().getLast().translation()).isEqualTo("＋示例");
        assertThat(glossaries.prefer(actor,pref).version()).isEqualTo(selected.version());
        assertThatThrownBy(()->imports.csv(actor,new PersonalGlossaryService.Input(glossary,
                "original,translation,universe\n\"unfinished,译法,",false))).isInstanceOf(ApiException.class);
    }

    @Test void acceptingOneUpdatedNameChangesOnlyItsOwnImpactAndKeepsAnAuditTrail() {
        String csv="original,translation,universe\nHorus Lupercal,新译法,30k";
        String fork=imports.csv(actor,new PersonalGlossaryService.Input(glossary,csv,false)).version();
        edits.candidate(job,0,"新译法 0",fork);
        change(0,1,"accept",null);
        change(0,2,"review",null);
        assertThat(impact.preview(actor,job,new GlossaryImpactService.Input(fork,List.of())).ordinals())
                .containsExactly(1,2);
        assertThat(impact.preview(actor,job,new GlossaryImpactService.Input(fork,List.of("horus-lupercal-30k")))
                .ordinals()).containsExactly(0,1,2);
        assertThat(edits.history(actor,job,0,0,10).items().getFirst().glossaryVersion()).isEqualTo(fork);
        assertThat(exports.export(actor,job,"translation").content()).contains("采纳重译","新译法 0",fork);
    }
}
