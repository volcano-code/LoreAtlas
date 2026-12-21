package com.loreatlas.catalog;

import static com.loreatlas.catalog.TranslationClient.*;
import static com.loreatlas.catalog.TranslationJobs.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Every DB phase commits independently. The model runs outside all database transactions. */
@Service
@Transactional
public class TranslationDispatch {
    record Claim(String job,String token) {}
    record Piece(int ordinal,int chapter,int block,Integer parent,String source,String fingerprint) {
        String id(){return Integer.toString(ordinal);}
        @Override public String toString(){return id();}
    }
    record Work(Claim claim,Batch batch,List<Piece> pieces) {}
    private final JdbcTemplate db;
    private final TranslationJobs jobs;
    private final TranslationClient client;
    private final DocumentContentService documents;
    private final TranslationAccess access;
    private final TranslationCache cache;
    private final ObjectMapper json;
    private final UsageLedger ledger;
    private final GlossaryService glossary;
    private final TranslationRevisionService edits;

    public TranslationDispatch(JdbcTemplate db,TranslationJobs jobs,TranslationClient client,
             DocumentContentService documents,TranslationAccess access,TranslationCache cache,
             ObjectMapper json,UsageLedger ledger,GlossaryService glossary,TranslationRevisionService edits) {
        this.db=db; this.jobs=jobs; this.client=client; this.documents=documents;
        this.access=access; this.cache=cache; this.json=json; this.ledger=ledger;
        this.glossary=glossary; this.edits=edits;
    }

    public Claim claim(){
        var ids=db.queryForList("""
                SELECT id FROM translation_jobs WHERE status='queued' AND next_at<=CURRENT_TIMESTAMP
                  AND claim_id IS NULL ORDER BY next_at,created_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
                """,String.class);
        if(ids.isEmpty()) return null;
        var claim=new Claim(ids.getFirst(),uuid());
        db.update("""
                UPDATE translation_jobs SET claim_id=?,lease_until=?,status='running',version=version+1
                WHERE id=?
                """,claim.token,OffsetDateTime.now().plusSeconds(210),claim.job);
        jobs.event(claim.job);
        return claim;
    }

    private static ApiException problem(String reason) {
        return new ApiException(409,reason,"Cannot translate this range");
    }
    private List<Piece> upcoming(Header h) {
        return db.query("""
                SELECT ordinal,chapter,block_index,parent_ordinal,source_text FROM translation_segments
                WHERE job_id=? AND ordinal>=? ORDER BY ordinal LIMIT 4
                """,(r,n)->new Piece(r.getInt(1),r.getInt(2),r.getInt(3),(Integer)r.getObject(4),
                        access.decrypt(r.getBytes(5),h.id()+":"+r.getInt(1)+":source"),null),h.id(),h.completed());
    }

    /** Parse each chapter once, store only selected blocks with per-row authenticated encryption. */
    private void materialize(Header h,int chapter) {
        var book=documents.chapter(h.account(),h.revision(),chapter);
        var texts=book.format().equals("pdf")?List.of(String.join("\n",book.paragraphs())):book.paragraphs();
        if(texts.isEmpty() || book.format().equals("pdf") && texts.getFirst().isBlank()) throw problem("NO_TEXT");
        var addresses=db.query("""
                SELECT ordinal,block_index FROM translation_segments WHERE job_id=? AND chapter=? AND source_text IS NULL
                """,(rs,n)->new int[]{rs.getInt(1),rs.getInt(2)},h.id(),chapter);
        db.batchUpdate("UPDATE translation_segments SET source_text=? WHERE job_id=? AND ordinal=?",
                addresses,250,(ps,a)->{
                    if(a[1]>=texts.size()) throw problem("NO_TEXT");
                    ps.setBytes(1,access.encrypt(texts.get(a[1]),h.id()+":"+a[0]+":source"));
                    ps.setString(2,h.id()); ps.setInt(3,a[0]);
                });
    }

    private void store(Header h,Piece p,String target) {
        if(db.update("""
                 UPDATE translation_segments SET target_text=?
                 WHERE job_id=? AND ordinal=? AND target_text IS NULL
                 """,access.encrypt(target,h.id()+":"+p.ordinal+":target"),h.id(),p.ordinal)!=1) throw conflict();
        if(h.parent()!=null) edits.candidate(h.parent(),p.parent,target,h.glossary());
        else cache.put(h,p.fingerprint,target);
    }

    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch(JsonProcessingException e){throw DocumentCipher.unavailable();}
    }

    private void guard(Header h) {
        if(!h.model().equals(client.tariff().model()) || !h.tariff().equals(client.tariff().version()))
            throw problem("PRICE_CHANGED");
        access.revision(h.account(),h.revision(),false);
    }

    private void requireUnlocked(Header h,Piece p) {
        if(h.parent()!=null && edits.locked(h.parent(),p.parent)) throw problem("SEGMENT_LOCKED");
    }

    public Work prepare(Claim claim) {
        var h=jobs.load(claim.job,true);
        if(!claim.token.equals(h.claim())) return null;
        if(!h.status().equals("running")) {
            jobs.finish(h,h.status(),0,0,null,0);
            return null;
        }
        guard(h);
        var rows=upcoming(h);
        int chapter=rows.getFirst().chapter;
        if(rows.getFirst().source==null){
            materialize(h,chapter);
            rows=upcoming(h);
        }
        var snapshot=glossary.read(h.account(),h.glossary());
        var matcher=db.queryForObject("SELECT work_id,glossary_universe FROM document_revisions WHERE id=?",
                (r,n)->new GlossaryMatcher(snapshot,r.getString(1),r.getString(2)),h.revision());
        var terms=new LinkedHashMap<String,Term>();
        var pieces=new ArrayList<Piece>();
        int chars=0;
        for(var row:rows) {
            if(row.chapter!=chapter || !pieces.isEmpty() && chars+row.source.length()>2400) break;
            requireUnlocked(h,row);
            if(row.source.length()>50000) throw problem("SEGMENT_TOO_LONG");
            if(row.source.isBlank()) throw problem("NO_TEXT");
            var matches=new ArrayList<GlossaryService.TermMatch>();
            matcher.scan(new GlossaryService.SourceId(chapter,row.block),row.source,matches);
            var ids=new LinkedHashSet<String>();
            var localTerms=new LinkedHashMap<String,Term>();
            for(var match:matches) {
                if(match.translation()==null) throw problem("TERM_CONFLICT");
                ids.addAll(match.termIds());
                var name=row.source.substring(match.start(),match.end());
                localTerms.putIfAbsent(name.toLowerCase(Locale.ROOT),new Term(name,match.translation()));
            }
            if(localTerms.size()>64) throw problem("TERMS_LIMIT");
            if(terms.size()+localTerms.size()>64) break;
            terms.putAll(localTerms);
            db.update("UPDATE translation_segments SET term_ids=? WHERE job_id=? AND ordinal=?",encode(ids),h.id(),row.ordinal);
            pieces.add(row);
            chars+=row.source.length();
        }
        // No text outside the requested scope is used as context. Bind cache entries to the
        // entire batch: a different neighbouring paragraph or matched name invalidates the hit.
        var parts=pieces.stream().map(p->new Part(p.id(),p.source)).toList();
        var fingerprint=cache.fingerprint("ollama","zh-CN","prompt-1",h.account(),h.revision(),h.model(),
                pieces.stream().map(p->List.of(p.chapter,p.block,p.source)).toList(),terms.values());
        var keyed=pieces.stream().map(p->new Piece(p.ordinal,p.chapter,p.block,p.parent,p.source,
                cache.fingerprint(fingerprint,p.block))).toList();
        guard(h);
        if(h.parent()==null) {
            var hits=keyed.stream().map(p->cache.get(h,p.fingerprint)).toList();
            if(hits.stream().allMatch(Objects::nonNull)) {
                for(int i=0;i<keyed.size();i++) store(h,keyed.get(i),hits.get(i));
                jobs.finish(h,"queued",pieces.size(),pieces.size(),null,0);
                return null;
            }
        }
        var batch=new Batch(uuid(),h.model(),parts,List.copyOf(terms.values()),"",Math.min(65536,512+4*chars));
        ledger.reserve(h.account(),h.id(),batch.requestId(),client.tariff(),h.tariff(),
                new BudgetService.Usage(10_000_000,batch.maxTokens(),0),BudgetService.LOCAL_ONLY);
        db.update("""
                INSERT INTO translation_attempts(id,job_id,first_ordinal,batch_size,fingerprint,state)
                VALUES(?,?,?,?,?,'sent')
                """,batch.requestId(),h.id(),h.completed(),pieces.size(),fingerprint);
        return new Work(claim,batch,keyed);
    }

    public boolean ready(Work work) {
        var h=jobs.load(work.claim.job,true);
        if(!work.claim.token.equals(h.claim()) || !h.status().equals("running")) return false;
        guard(h);
        for(var p:work.pieces) requireUnlocked(h,p);
        return true;
    }

    public void receive(Work work,Reply reply) {
        var h=jobs.load(work.claim.job,true);
        if(!work.claim.token.equals(h.claim())) return;
        String id=work.batch.requestId();
        if(reply.outcome()==Outcome.UNKNOWN) {
            db.update("UPDATE translation_attempts SET state='uncertain' WHERE id=?",id);
            jobs.finish(h,"review_required",0,0,"UNCONFIRMED",0);
            return;
        }
        if(reply.outcome()==Outcome.NOT_SENT){
            ledger.releaseUnsent(id);
            db.update("UPDATE translation_attempts SET state='not_sent' WHERE id=?",id);
            if(h.status().equals("cancelled")) jobs.finish(h,"cancelled",0,0,null,0);
            else retry(h,"SERVICE_UNAVAILABLE");
            return;
        }
        ledger.settle(id,reply.usage());
        db.update("UPDATE translation_attempts SET state=?,receipt_id=? WHERE id=?",
                reply.outcome()==Outcome.OK?"settled":"invalid",id,id);
        if(h.status().equals("cancelled")){jobs.finish(h,"cancelled",0,0,null,0); return;}
        // Serialize with grant removal and file purge. A valid receipt is still accounted for
        // when the reader no longer has permission to receive a result.
        db.queryForObject("SELECT id FROM document_revisions WHERE id=? FOR UPDATE",String.class,h.revision());
        try { guard(h); }
        catch(ApiException ex) { jobs.finish(h,"failed",0,0,"ACCESS_REVOKED",0); return; }
        if(reply.outcome()==Outcome.INVALID) {
            jobs.finish(h,"failed",0,0,"INVALID_TRANSLATION",0);
            return;
        }
        for(var p:work.pieces) store(h,p,reply.targets().get(p.id()));
        jobs.finish(h,"queued",work.pieces.size(),0,null,0);
    }

    private void retry(Header h,String reason) {
        jobs.finish(h,h.retries()>=2?"failed":"queued",0,0,reason,h.retries()+1);
    }

    public void interrupted(Claim claim,String code){
        var h=jobs.load(claim.job,true);
        if(!claim.token.equals(h.claim())) return;
        if(db.update("UPDATE translation_attempts SET state='uncertain' WHERE job_id=? AND state='sent'",h.id())>0)
            jobs.finish(h,"review_required",0,0,"UNCONFIRMED",0);
        else if(code.equals("DOCUMENT_INSPECTOR_BUSY")) retry(h,code);
        else jobs.finish(h,h.status().equals("cancelled")?"cancelled":"failed",0,0,code,0);
    }
}
