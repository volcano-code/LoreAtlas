package com.loreatlas.catalog;

import static com.loreatlas.catalog.TranslationClient.*;
import static com.loreatlas.catalog.TranslationRecoveryService.*;
import static org.assertj.core.api.Assertions.*;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TranslationRecoveryTest extends TranslationFixture {
    private void expire(String job){
        db.update("UPDATE translation_jobs SET lease_until=created_at WHERE id=?",job);
        recovery.expired();
    }

    @Test void lostResponseHoldsUntilManualReceiptAndDoesNotRetrySilently() throws Exception {
        String job=one().jobId();
        var pending=work();
        var attempt=pending.batch().requestId();
        dispatch.receive(pending,new Reply(Outcome.UNKNOWN,null,Map.of()));
        var blocked=service.get(actor,job);
        assertThat(blocked.pendingAttemptId()).isEqualTo(attempt);
        assertThat(blocked.status()).isEqualTo("review_required");
        assertThat(dispatch.claim()).isNull();
        assertThatThrownBy(()->control(blocked,"retry")).isInstanceOf(ApiException.class);
        assertThat(ledger.entry(attempt).state()).isEqualTo("held");
        var receipt=new Receipt("checked-1",false,31L,25L,0L);
        assertThat(recovery.reconcile(attempt,receipt)).isEqualTo("settled");
        assertThat(recovery.reconcile(attempt,receipt)).isEqualTo("settled");
        assertThatThrownBy(()->recovery.reconcile(attempt,new Receipt("checked-1",false,35L,25L,0L)))
                .isInstanceOf(ApiException.class);
        assertThat(service.get(actor,job).pendingAttemptId()).isNull();
        assertThat(service.get(actor,job).usage().inputTokens()).isEqualTo(31);
        assertThat(service.get(actor,job).completed()).isZero();
        assertThat(dispatch.claim()).isNull();
        control(service.get(actor,job),"retry");
        complete(work());
        assertThat(service.get(actor,job).usage().inputTokens()).isEqualTo(46);
    }

    @Test void workerCrashBeforeAndAfterReservationRequiresDifferentRecovery() throws Exception {
        String job=one().jobId();
        var original=dispatch.claim();
        expire(job);
        assertThat(service.get(actor,job).status()).isEqualTo("interrupted");
        control(service.get(actor,job),"resume");
        var pending=work();
        assertThat(dispatch.prepare(original)).isNull();
        expire(job);
        assertThat(service.get(actor,job).status()).isEqualTo("review_required");
        complete(pending);
        assertThat(service.get(actor,job).completed()).isZero();
        var ref=pending.batch().requestId();
        assertThat(recovery.reconcile(ref,new Receipt(id(),true,null,null,null))).isEqualTo("not_sent");
        assertThat(ledger.entry(ref).state()).isEqualTo("released");
        assertThat(service.get(actor,job).status()).isEqualTo("failed");
    }

    @Test void replayAfterCommitSkipsAlreadyStoredParagraphs() throws Exception {
        String job=start(book(upload("New note.\n".repeat(6),true))).jobId();
        var pending=work();
        complete(pending);
        complete(pending);
        recovery.expired();
        assertThat(service.get(actor,job).completed()).isEqualTo(4);
        assertThat(service.get(actor,job).usage().outputTokens()).isEqualTo(10);
        var tail=work();
        assertThat(tail.pieces()).extracting(TranslationDispatch.Piece::ordinal).containsExactly(4,5);
        complete(tail);
        assertThat(service.get(actor,job).status()).isEqualTo("succeeded");
        assertThat(dispatch.claim()).isNull();
    }

    @Test void cancellationSurvivesDelayedReceipt() throws Exception {
        String job=one().jobId();
        var pending=work();
        control(service.get(actor,job),"cancel");
        expire(job);
        var attempt=pending.batch().requestId();
        assertThat(recovery.reconcile(attempt,new Receipt(id(),false,200L,100L,0L))).isEqualTo("settled");
        assertThat(service.get(actor,job).status()).isEqualTo("cancelled");
        assertThat(dispatch.claim()).isNull();
    }

    @Test void confirmedNotSentIsRetriedAtMostTwice() throws Exception {
        String job=one().jobId();
        for (int i=0;i<3;i++) {
            var current=work();
            dispatch.receive(current,new Reply(Outcome.NOT_SENT,null,Map.of()));
            assertThat(ledger.entry(current.batch().requestId()).state()).isEqualTo("released");
            assertThat(dispatch.claim()).isNull();
            db.update("UPDATE translation_jobs SET next_at=created_at WHERE id=?",job);
        }
        assertThat(dispatch.claim()).isNull();
        assertThat(service.get(actor,job).status()).isEqualTo("failed");
        assertThat(service.get(actor,job).usage().inputTokens()).isZero();
    }
}
