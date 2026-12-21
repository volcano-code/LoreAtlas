package com.loreatlas.catalog;

import static com.loreatlas.catalog.TranslationJobService.*;
import static com.loreatlas.catalog.TranslationClient.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Uses real import, grant, quote and dispatch services. Only the model's reply is synthetic. */
class TranslationRetranslationTest extends TranslationFixture {
    @Autowired PersonalGlossaryService personal;
    @Autowired GlossaryImpactService impact;
    @Autowired TranslationRevisionService edits;
    @Autowired TranslationExportService exports;
    @Autowired ObjectMapper mapper;

    private String rename(String base,String name) {
        var request=new PersonalGlossaryService.Input(base,"original,translation,universe\nObserver,"+name+",",false);
        return personal.csv(actor,request).version();
    }

    private void respond(TranslationDispatch.Work work,String name) {
        var targets=new HashMap<String,String>();
        for (var piece:work.pieces()) targets.put(piece.id(),name+" "+(piece.block()+1));
        dispatch.receive(work,new Reply(Outcome.OK,new BudgetService.Usage(100,20,0),targets));
    }

    private JsonNode rows(String job) {
        return mapper.<JsonNode>valueToTree(service.segments(actor,job,0,10)).path("items");
    }

    private void change(String job,int row,String action,long base,String text) {
        edits.revise(actor,job,row,new TranslationRevisionService.Edit(action,base,text,null,null));
    }

    @Test void forkQuoteAndAcceptUseTheSameTwoUnlockedReferences() throws Exception {
        String rev=upload("Observer 1\nObserver 2\nObserver 3\nUnrelated 4",true);
        String base=rename("warhammer-1","观察者");
        String parent=start(new Plan(rev,"book",null,null,null,base,null,null)).jobId();
        respond(work(),"观察者");
        change(parent,1,"lock",0,null);
        change(parent,2,"edit",0,"人工稿 3");
        String fork=rename(base,"观察员");
        var diff=impact.preview(actor,parent,new GlossaryImpactService.Input(fork,List.of()));
        assertThat(diff.ordinals()).containsExactly(0,2);
        assertThat(diff.lockedOrdinals()).containsExactly(1);
        var quote=service.quote(actor,new Plan(rev,"selection",null,null,null,fork,parent,diff.ordinals()));
        assertThat(quote.segments()).isEqualTo(2);
        assertThat(quote.estimatedTokens()).isEqualTo(2*(160+"Observer 1".length()));
        Job child=service.start(actor,new Start(quote.quoteId(),true,id()));
        var rerun=work();
        assertThat(rerun.pieces()).extracting(TranslationDispatch.Piece::parent).containsExactly(0,2);
        respond(rerun,"观察员");
        assertThat(service.get(actor,child.jobId()).status()).isEqualTo("succeeded");
        var before=rows(parent);
        assertThat(before.at("/0/candidate").asText()).isEqualTo("观察员 1");
        assertThat(before.at("/0/target").asText()).isEqualTo("观察者 1");
        assertThat(before.at("/1/candidate").isNull()).isTrue();
        assertThat(before.at("/2/target").asText()).isEqualTo("人工稿 3");
        change(parent,0,"accept",1,null);
        assertThat(exports.export(actor,parent,"translation").content())
                .contains("观察员 1","观察者 2","人工稿 3").doesNotContain("观察员 3");
        assertThat(rows(parent).at("/2/candidate").asText()).isEqualTo("观察员 3");
        db.update("DELETE FROM accounts WHERE id=?",actor);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM translation_jobs WHERE account_id=?",Integer.class,actor))
                .isZero();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM glossary_imports WHERE version_id IN (?,?)",
                Integer.class,base,fork)).isZero();
    }

    @Test void lockingAfterQuoteOrDuringInferencePreventsAnyChangeToTheParentDraft() throws Exception {
        var parent=one();
        complete(work());
        String id=parent.jobId();
        Plan plan=new Plan(parent.revisionId(),"selection",null,null,null,"warhammer-1",id,List.of(0));
        var quote=service.quote(actor,plan);
        change(id,0,"lock",0,null);
        assertThatThrownBy(()->service.start(actor,new Start(quote.quoteId(),true,id())))
                .isInstanceOfSatisfying(ApiException.class,error->assertThat(error.status()).isEqualTo(409));
        change(id,0,"unlock",1,null);
        start(plan);
        var sent=work();
        change(id,0,"lock",2,null);
        respond(sent,"后到候选");
        var row=rows(id).get(0);
        assertThat(row.path("locked").asBoolean()).isTrue();
        assertThat(row.path("editVersion").asInt()).isEqualTo(3);
        assertThat(row.path("candidate").isNull()).isTrue();
    }
}
