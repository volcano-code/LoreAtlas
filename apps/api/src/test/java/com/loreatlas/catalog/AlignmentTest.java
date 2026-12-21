package com.loreatlas.catalog;

import static org.assertj.core.api.Assertions.*;
import java.util.List;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class AlignmentTest extends EditorialFixture {
    @Test void orderedRangesCanMergeSplitAndRestoreBothSides() {
        var three=List.of(0,1,2);
        var one=List.of(0);
        alignment.save(actor,job,new AlignmentService.Input(0L,three,one,false));
        assertThat(alignment.locate(job,2,true).sourceIds()).isEqualTo(three);
        assertThat(alignment.locate(job,1,true).targetIds()).isEqualTo(one);
        assertThatThrownBy(()->alignment.save(actor,job,new AlignmentService.Input(0L,one,three,false)))
                .isInstanceOf(ApiException.class);
        alignment.save(actor,job,new AlignmentService.Input(1L,one,three,false));
        assertThat(alignment.locate(job,0,true).targetIds()).isEqualTo(three);
        assertThat(alignment.locate(job,1,true).targetIds()).isEmpty();
        alignment.save(actor,job,new AlignmentService.Input(2L,three,three,true));
        for (int n:three) assertThat(alignment.locate(job,n,true).targetIds()).containsExactly(n);
        assertThatThrownBy(()->alignment.save(actor,job,new AlignmentService.Input(3L,List.of(0,2),three,false)))
                .isInstanceOf(ApiException.class);
        assertThat(alignment.locate(job,3,false).targetIds()).isEmpty();
    }

    @Test void concurrentEditsLockAndProposalsNeverReplaceTheOriginal() throws Exception {
        try (var executor=Executors.newFixedThreadPool(2)) {
            var start=new CountDownLatch(1);
            Callable<Integer> action=()->{
                start.await();
                try { change(0,0,"edit","人工原稿 0"); return 200; }
                catch (ApiException e) { return e.status(); }
            };
            var a=executor.submit(action);
            var b=executor.submit(action);
            start.countDown();
            assertThat(List.of(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200,409);
        }
        change(0,1,"lock",null);
        edits.candidate(job,0,"拒绝覆盖",glossary);
        assertThat(edits.locked(job,0)).isTrue();
        assertThatThrownBy(()->change(0,2,"edit","禁止覆盖")).isInstanceOf(ApiException.class);
        assertThat(edits.history(actor,job,0,0,10).total()).isEqualTo(3);
        change(0,2,"unlock",null);
        change(1,0,"edit","保留人工稿 1");
        edits.candidate(job,0,"新候选 0",glossary);
        assertThat(exports.export(actor,job,"translation").content()).contains("人工原稿").doesNotContain("新候选");
        change(0,4,"accept",null);
        assertThat(exports.export(actor,job,"bilingual").content()).contains("新候选 0","保留人工稿 1","Horus 0");
        edits.revise(actor,job,0,new TranslationRevisionService.Edit("restore",5L,null,0L,null));
        assertThat(edits.history(actor,job,0,0,10).items().getFirst().text()).isEqualTo("荷鲁斯 0");
        assertThatThrownBy(()->edits.history(id(),job,0,0,10)).isInstanceOf(ApiException.class);
    }

    @Test void alignedFilesUseMappedTargetsAndKeepDraftsForReset() {
        change(0,0,"edit","荷鲁斯 0，1，2");
        change(0,1,"note","仅译审可见");
        var three=List.of(0,1,2);
        alignment.save(actor,job,new AlignmentService.Input(0L,three,List.of(0),false));
        assertThat(exports.export(actor,job,"bilingual").content())
                .contains("Horus 0","Horus 1","Horus 2","人工改译","修订 2","荷鲁斯 0，1，2")
                .doesNotContain("荷鲁斯 1","荷鲁斯 2","仅译审可见");
        change(1,0,"lock",null);
        var reset=new AlignmentService.Input(1L,List.of(0),List.of(0),true);
        assertThatThrownBy(()->alignment.save(actor,job,reset)).isInstanceOf(ApiException.class);
        change(1,1,"unlock",null);
        alignment.save(actor,job,reset);
        assertThat(exports.export(actor,job,"translation").content()).contains("荷鲁斯 1","荷鲁斯 2")
                .doesNotContain("Horus 0","仅译审可见");
    }
}
