package com.loreatlas.catalog;

import static com.loreatlas.catalog.TranslationJobs.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class TranslationRecoveryService {
    private final JdbcTemplate db;
    private final TranslationJobs jobs;
    private final UsageLedger ledger;

    public TranslationRecoveryService(JdbcTemplate db,TranslationJobs jobs,UsageLedger ledger) {
        this.db=db; this.jobs=jobs; this.ledger=ledger;
    }

    public record Receipt(String receiptId,Boolean notSent,Long inputTokens,Long outputTokens,Long cachedTokens) {}

    /** Operator-only, after checking the actual upstream receipt. Never runs a second translation. */
    public String reconcile(String attempt,Receipt receipt) {
        if(receipt.receiptId==null || !receipt.receiptId.matches("[a-zA-Z0-9:._-]{1,64}") || receipt.notSent==null)
            throw ApiException.invalid("Receipt reference and delivery confirmation required");
        var ids=db.queryForList("SELECT job_id FROM translation_attempts WHERE id=?",String.class,attempt);
        if(ids.isEmpty()) throw DocumentLifecycleService.unavailable();
        Header h=jobs.load(ids.getFirst(),true);
        var row=db.queryForMap("SELECT state,receipt_id FROM translation_attempts WHERE id=? FOR UPDATE",attempt);
        String state=receipt.notSent ? "not_sent" : "settled";
        if(receipt.notSent) {
            if(receipt.inputTokens!=null || receipt.outputTokens!=null || receipt.cachedTokens!=null)
                throw ApiException.invalid("Contradictory receipt");
        } else if(receipt.inputTokens==null || receipt.outputTokens==null || receipt.cachedTokens==null)
            throw ApiException.invalid("Actual usage is required");
        boolean replay=state.equals(row.get("state")) && receipt.receiptId.equals(row.get("receipt_id"));
        if(!replay && (!"uncertain".equals(row.get("state")) || !Set.of("review_required","cancelled").contains(h.status()))) throw conflict();
        if(receipt.notSent) ledger.releaseUnsent(attempt);
        else ledger.settle(attempt,new BudgetService.Usage(receipt.inputTokens,receipt.outputTokens,receipt.cachedTokens));
        if(!replay) {
            db.update("UPDATE translation_attempts SET state=?,receipt_id=? WHERE id=?",state,receipt.receiptId,attempt);
            jobs.finish(h,"cancelled".equals(h.status())?"cancelled":"failed",0,0,receipt.notSent?"NOT_SENT":"RECEIPT_ONLY",0);
        }
        return state;
    }

    public void expired(){
        var ids=db.queryForList("""
                SELECT id FROM translation_jobs WHERE lease_until<CURRENT_TIMESTAMP AND claim_id IS NOT NULL
                ORDER BY lease_until LIMIT 8 FOR UPDATE SKIP LOCKED
                """,String.class);
        for(var id:ids) {
            var h=jobs.load(id,true);
            boolean sent=db.update("""
                    UPDATE translation_attempts SET state='uncertain' WHERE job_id=? AND state='sent'
                    """,id)>0;
            String state=h.status().equals("cancelled")?"cancelled":sent?"review_required":"interrupted";
            jobs.finish(h,state,0,0,sent?"UNCONFIRMED":"LEASE_EXPIRED",0);
        }
    }
}
