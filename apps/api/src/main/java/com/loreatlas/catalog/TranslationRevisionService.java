package com.loreatlas.catalog;

import static com.loreatlas.catalog.EditorialStore.*;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TranslationRevisionService {
    public record Edit(String action,Long baseVersion,String text,Long restoreVersion,String code) {
        @Override public String toString() { return "Edit[redacted]"; }
    }
    public record Change(long version) {}
    public record HistoryItem(long version,String action,String text,String note,boolean locked,boolean reviewed,
                              OffsetDateTime createdAt,String glossaryVersion) {
        @Override public String toString() { return "HistoryItem[redacted]"; }
    }
    public record History(List<HistoryItem> items,long total) {}

    private final EditorialStore store;
    private final AlignmentService alignments;
    private final TranslationQualityService quality;

    public TranslationRevisionService(EditorialStore store,AlignmentService alignments,TranslationQualityService quality) {
        this.store=store;
        this.alignments=alignments;
        this.quality=quality;
    }

    public boolean locked(String jobId,int ordinal) {
        return store.current(jobId,ordinal,null,null).locked();
    }

    @Transactional
    public void candidate(String jobId,int ordinal,String text,String glossaryVersion) {
        valid(text!=null && !text.isBlank());
        var job=store.job(jobId,true);
        store.access.require(job.actor(),jobId,false);
        var state=store.segment(job,ordinal).state();
        if (state.locked() || state.text()==null) return;
        store.glossaries.read(job.actor(),glossaryVersion);
        store.append(jobId,ordinal,new State(state.version()+1,"candidate",state.origin(),state.text(),state.note(),false,
                state.glossary(),text,glossaryVersion,state.checked(),state.dismissalScope(),state.dismissals()));
        store.access.require(job.actor(),jobId,false);
    }

    /** Called only on the authorized, already-decrypted job page. */
    public Map<String,Object> describe(String jobId,int ordinal,String original,String machine,List<String> termIds) {
        var job=store.job(jobId,false);
        var state=store.current(jobId,ordinal,machine,job.glossary());
        var mapped=alignments.locate(jobId,ordinal,state.text()!=null);
        var check=quality.check(job,new Segment(ordinal,0,0,original,machine,termIds,state),mapped);
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("target",state.text());
        result.put("editVersion",state.version());
        result.put("locked",state.locked());
        result.put("reviewed",check.scope().equals(state.checked()) && !check.blocked());
        result.put("note",state.note());
        result.put("candidate",state.candidate());
        result.put("findings",check.findings());
        result.put("alignmentVersion",mapped.version());
        result.put("sourceIds",mapped.sourceIds());
        result.put("targetIds",mapped.targetIds());
        return result;
    }

    public History history(String actor,String id,int ordinal,int offset,int limit) {
        valid(offset>=0 && offset<=10000 && limit>=1 && limit<=50);
        var job=store.authorize(actor,id,false,false);
        var segment=store.segment(job,ordinal);
        require(segment.machine()!=null);
        long total=segment.state().version()+1;
        var rows=new ArrayList<>(store.history(id,ordinal,total-1-offset,limit));
        if (offset<total && rows.size()<limit) rows.add(new HistoryRow(State.machine(segment.machine(),job.glossary()),null));
        List<HistoryItem> items=new ArrayList<>();
        for (var row:rows) {
            var state=row.state();
            boolean proposal=state.action().equals("candidate");
            items.add(new HistoryItem(state.version(),state.action(),proposal?state.candidate():state.text(),state.note(),
                    state.locked(),state.checked()!=null,row.createdAt(),proposal?state.candidateGlossary():state.glossary()));
        }
        store.access.require(actor,id,false);
        return new History(items,total);
    }

    @Transactional
    public Change revise(String actor,String id,int ordinal,Edit input) {
        valid(input!=null && input.action!=null && input.baseVersion!=null && input.baseVersion>=0);
        Job job=store.authorize(actor,id,false,true);
        Segment segment=store.segment(job,ordinal);
        State old=segment.state();
        require(input.baseVersion==old.version() && old.text()!=null);
        boolean changes=Set.of("edit","accept","restore").contains(input.action);
        require(!old.locked() || !changes);
        String origin=old.origin();
        String text=old.text(), note=old.note(), candidate=old.candidate(), candidateGlossary=old.candidateGlossary();
        String glossary=old.glossary(),checked=changes?null:old.checked(),scope=changes?null:old.dismissalScope();
        boolean locked=old.locked();
        var dismissed=new TreeMap<String,Long>();
        if (!changes) dismissed.putAll(old.dismissals());
        long version=old.version()+1;
        switch (input.action) {
            case "edit" -> {
                valid(input.text!=null && !input.text.isBlank() && input.text.length()<=12000);
                text=input.text;
                origin="edit";
            }
            case "lock" -> locked=true;
            case "unlock" -> locked=false;
            case "note" -> {
                valid(input.text!=null && input.text.length()<=2000);
                note=input.text.isBlank()?null:input.text;
            }
            case "accept","reject" -> {
                require(candidate!=null);
                if (input.action.equals("accept")) {
                    text=candidate;
                    origin="accept";
                    glossary=candidateGlossary;
                }
                candidate=null;
                candidateGlossary=null;
            }
            case "restore" -> {
                valid(input.restoreVersion!=null && input.restoreVersion>=0 && input.restoreVersion<version);
                if (input.restoreVersion==0) {
                    text=segment.machine();
                    origin="machine";
                    glossary=job.glossary();
                } else {
                    var prior=store.history(id,ordinal,input.restoreVersion,1);
                    require(!prior.isEmpty());
                    State value=prior.getFirst().state();
                    boolean proposal=value.action().equals("candidate");
                    text=proposal?value.candidate():value.text();
                    origin=proposal?"accept":value.origin();
                    glossary=proposal?value.candidateGlossary():value.glossary();
                }
                require(text!=null);
            }
            case "review","dismiss" -> {
                var assessment=quality.check(job,segment,alignments.locate(id,ordinal,true));
                if (input.action.equals("review")) {
                    require(!assessment.blocked());
                    checked=assessment.scope();
                } else {
                    valid(input.text!=null && !input.text.isBlank() && input.text.length()<=500
                            && assessment.findings().stream().anyMatch(f->f.code().equals(input.code)));
                    if (!assessment.scope().equals(scope)) dismissed.clear();
                    scope=assessment.scope();
                    dismissed.put(input.code,version);
                }
            }
            default -> throw ApiException.invalid("Invalid editorial action");
        }
        store.append(id,ordinal,new State(version,input.action,origin,text,note,locked,glossary,candidate,candidateGlossary,
                checked,scope,dismissed));
        if ("dismiss".equals(input.action)) {
            byte[] encrypted=store.access.encrypt(input.text,TranslationQualityService.reasonKey(id,ordinal,version,input.code));
            store.db.update("""
                    INSERT INTO translation_reviews(job_id,ordinal,version,code,encrypted_reason) VALUES(?,?,?,?,?)
                    """,id,ordinal,version,input.code,encrypted);
        }
        store.access.require(actor,id,false);
        return new Change(version);
    }
}
