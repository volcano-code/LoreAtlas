package com.loreatlas.catalog;

import static com.loreatlas.catalog.TranslationJobs.*;
import static com.loreatlas.catalog.DocumentGrantService.Use.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
@Transactional(isolation=Isolation.READ_COMMITTED)
public class TranslationJobService {
    public record Plan(String revisionId,String scope,Integer chapter,Integer fromBlock,Integer toBlock,
                       String glossaryVersion,String parentJobId,List<Integer> ordinals) {}
    public record Start(String quoteId,Boolean consent,String idempotencyKey) {}
    public record Control(String action,Long expectedVersion) {}
    public record Capabilities(boolean enabled,boolean canTranslate,boolean canExport,String model,String provider,String tariffVersion) {}
    public record Quote(String quoteId,String revisionId,String scope,String model,String provider,String glossaryVersion,
                        String tariffVersion,String currency,String maxCost,long estimatedTokens,int segments,OffsetDateTime expiresAt) {}
    public record Totals(long inputTokens,long outputTokens,long cachedTokens,long estimatedTokens,
                         String maxCost,String cost,String currency) {}
    public record Job(String jobId,String revisionId,String scope,String model,String provider,String glossaryVersion,
                       OffsetDateTime createdAt,String status,long version,int completed,int total,int cacheHits,
                       Integer failedOrdinal,String reason,String parentJobId,Totals usage,boolean canExport,
                       String pendingAttemptId) {}
    private record Address(int chapter,int block,int length,Integer parent) {}
    private record Saved(String plan,String tariff,String model,long estimate) {}

    private final JdbcTemplate db;
    private final ObjectMapper mapper;
    private final TranslationJobs jobs;
    private final TranslationAccess access;
    private final DocumentImportService imports;
    private final TranslationClient client;
    private final GlossaryService glossary;
    private final TranslationRevisionService edits;

    public TranslationJobService(JdbcTemplate db,ObjectMapper mapper,TranslationJobs jobs,TranslationAccess access,
            DocumentImportService imports,TranslationClient client,GlossaryService glossary,TranslationRevisionService edits) {
        this.db=db; this.mapper=mapper; this.jobs=jobs; this.access=access;
        this.imports=imports; this.client=client; this.glossary=glossary; this.edits=edits;
    }

    private static void check(boolean ok){ if(!ok) throw ApiException.invalid("Invalid translation request"); }
    private static boolean validId(String id){return id!=null && id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}");}
    private void enabled(){
        if(!client.enabled()) throw new ApiException(503,"TRANSLATION_DISABLED","Local translation service is disabled");
    }

    public Capabilities capabilities(String owner,String revision) {
        var rates=client.tariff();
        boolean allowed;
        try {access.revision(owner,revision,false); allowed=true;}
        catch(ApiException ex){if(ex.status()!=404) throw ex; allowed=false;}
        return new Capabilities(client.enabled(),allowed,allowed && access.permitted(owner,revision,EXPORT),
                rates.model(),rates.provider(),rates.version());
    }

    private List<Address> addresses(String owner,Plan plan) throws IOException {
        check(validId(plan.revisionId) && plan.scope!=null && Set.of("chapter","selection","book").contains(plan.scope));
        access.revision(owner,plan.revisionId,false);
        glossary.read(owner,plan.glossaryVersion);
        var list=new ArrayList<Address>();
        if(plan.parentJobId!=null) {
            check(plan.scope.equals("selection") && plan.chapter==null && plan.fromBlock==null && plan.toBlock==null
                    && plan.ordinals!=null && !plan.ordinals.isEmpty() && plan.ordinals.size()<=1000
                    && plan.ordinals.stream().allMatch(n->n!=null && n>=0)
                    && new HashSet<>(plan.ordinals).size()==plan.ordinals.size());
            access.require(owner,plan.parentJobId,false);
            var parent=jobs.load(plan.parentJobId,false);
            check(parent.revision().equals(plan.revisionId) && parent.parent()==null);
            for(int idx:new TreeSet<>(plan.ordinals)) {
                if(edits.locked(parent.id(),idx)) throw new ApiException(409,"SEGMENT_LOCKED","Refresh the affected range");
                var rows=db.query("""
                    SELECT chapter,block_index,source_text FROM translation_segments
                    WHERE job_id=? AND ordinal=? AND target_text IS NOT NULL
                    """,(r,n)->new Address(r.getInt(1),r.getInt(2),
                        access.decrypt(r.getBytes(3),parent.id()+":"+idx+":source").length(),idx),parent.id(),idx);
                check(!rows.isEmpty());
                list.add(rows.getFirst());
            }
        } else {
            check(plan.ordinals==null);
            JsonNode manifest=mapper.readTree(imports.translationManifest(plan.revisionId));
            boolean pdf="pdf".equals(manifest.path("format").asText());
            int chapters=manifest.path(pdf?"pages":"chapters").asInt();
            boolean book=plan.scope.equals("book"), selection=plan.scope.equals("selection");
            check(book ? plan.chapter==null : plan.chapter!=null && plan.chapter>=0 && plan.chapter<chapters);
            if(selection) check(!pdf && plan.fromBlock!=null && plan.toBlock!=null &&
                    plan.fromBlock>=0 && plan.fromBlock<=plan.toBlock);
            else check(plan.fromBlock==null && plan.toBlock==null);
            for(int c=book?0:plan.chapter;c<(book?chapters:plan.chapter+1);c++) {
                var lengths=manifest.path("lengths").path(c);
                int size=pdf?1:lengths.size();
                if(selection) check(plan.toBlock<size);
                for(int i=selection?plan.fromBlock:0;i<(selection?plan.toBlock+1:size);i++) {
                    int length=pdf?1500:lengths.path(i).asInt();
                    check(length>0 && length<=50000);
                    list.add(new Address(c,i,length,null));
                }
            }
        }
        if(list.isEmpty()) throw new ApiException(422,"NO_TEXT","No text in the selected range");
        if(list.size()>200000) throw new ApiException(413,"TRANSLATION_LIMIT","Choose a smaller range");
        return list;
    }

    private void lock(String actor) {
        db.queryForObject("SELECT id FROM accounts WHERE id=? FOR UPDATE",String.class,actor);
    }

    public Quote quote(String actor,Plan plan) throws IOException {
        enabled();
        if(plan.glossaryVersion==null) plan=new Plan(plan.revisionId,plan.scope,plan.chapter,plan.fromBlock,
                plan.toBlock,"warhammer-1",plan.parentJobId,plan.ordinals);
        var range=addresses(actor,plan);
        // Advisory input + output estimate, never presented as metered usage.
        long estimate=range.stream().mapToLong(a->160L+a.length).sum();
        var rates=client.tariff();
        lock(actor);
        db.update("DELETE FROM translation_quotes WHERE expires_at<=CURRENT_TIMESTAMP");
        if(db.queryForObject("SELECT COUNT(*) FROM translation_quotes WHERE account_id=?",Integer.class,actor)>=100)
            throw new ApiException(409,"QUOTE_LIMIT","Too many unused quotes");
        String id=uuid();
        var expires=OffsetDateTime.now().plusMinutes(15);
        db.update("""
                INSERT INTO translation_quotes(id,account_id,revision_id,plan_json,model,tariff_version,estimated_tokens,expires_at)
                VALUES(?,?,?,?,?,?,?,?)
                """,id,actor,plan.revisionId,mapper.writeValueAsString(plan),rates.model(),rates.version(),estimate,expires);
        return new Quote(id,plan.revisionId,plan.scope,rates.model(),rates.provider(),plan.glossaryVersion,
                rates.version(),rates.currency(),"0.00",estimate,range.size(),expires);
    }

    public Job start(String actor,Start request) throws IOException {
        enabled();
        check(validId(request.quoteId) && validId(request.idempotencyKey) && Boolean.TRUE.equals(request.consent));
        lock(actor);
        var prior=db.queryForList("""
                SELECT id,quote_id FROM translation_jobs WHERE account_id=? AND (request_key=? OR quote_id=?)
                """,actor,request.idempotencyKey,request.quoteId);
        if(!prior.isEmpty()){
            if(prior.size()!=1 || !request.quoteId.equals(prior.getFirst().get("quote_id"))) throw conflict();
            return get(actor,(String)prior.getFirst().get("id"));
        }
        var quotes=db.query("""
                SELECT plan_json,tariff_version,model,estimated_tokens FROM translation_quotes
                WHERE id=? AND account_id=? AND expires_at>CURRENT_TIMESTAMP FOR UPDATE
                """,(rs,n)->new Saved(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4)),
                request.quoteId,actor);
        if(quotes.isEmpty()) throw new ApiException(409,"QUOTE_EXPIRED","Request a new quote");
        var saved=quotes.getFirst();
        if(!saved.model.equals(client.tariff().model()) || !saved.tariff.equals(client.tariff().version()))
            throw new ApiException(409,"PRICE_CHANGED","Request a new quote");
        if(db.queryForObject("""
                SELECT COUNT(*) FROM translation_jobs WHERE account_id=? AND status IN ('queued','running','paused')
                """,Integer.class,actor)>=8) throw new ApiException(409,"JOB_LIMIT","Too many active jobs");
        var plan=mapper.readValue(saved.plan,Plan.class);
        var range=addresses(actor,plan);
        String job=uuid();
        db.update("""
                INSERT INTO translation_jobs(id,account_id,revision_id,quote_id,request_key,parent_job_id,
                    scope,glossary_version,model,tariff_version,estimated_tokens,status,total)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,'queued',?)
                """,job,actor,plan.revisionId,request.quoteId,request.idempotencyKey,plan.parentJobId,plan.scope,
                plan.glossaryVersion,saved.model,saved.tariff,saved.estimate,range.size());
        int[] index={0};
        db.batchUpdate("""
                INSERT INTO translation_segments(job_id,ordinal,chapter,block_index,parent_ordinal) VALUES(?,?,?,?,?)
                """,range,500,(ps,addr)->{
            ps.setString(1,job); ps.setInt(2,index[0]++); ps.setInt(3,addr.chapter); ps.setInt(4,addr.block);
            ps.setObject(5,addr.parent,java.sql.Types.INTEGER);
        });
        db.update("DELETE FROM translation_quotes WHERE id=?",request.quoteId);
        jobs.event(job);
        return get(actor,job);
    }

    private Job view(Header h) {
        var usage=db.queryForObject("""
                SELECT COALESCE(SUM(input_tokens),0),COALESCE(SUM(output_tokens),0),
                       COALESCE(SUM(cached_tokens),0),COALESCE(SUM(cost),0)
                FROM usage_ledger WHERE job_id=?
                """,(r,n)->new Totals(r.getLong(1),r.getLong(2),r.getLong(3),h.estimated(),"0.00",
                        r.getBigDecimal(4).toPlainString(),"CNY"),h.id());
        String pending=null;
        if(h.status().equals("review_required") || h.status().equals("cancelled")) {
            pending=db.queryForList("""
                    SELECT id FROM translation_attempts WHERE job_id=? AND state='uncertain'
                    ORDER BY created_at DESC LIMIT 1
                    """,String.class,h.id()).stream().findFirst().orElse(null);
        }
        return new Job(h.id(),h.revision(),h.scope(),h.model(),"ollama",h.glossary(),h.created(),
                h.status(),h.version(),h.completed(),h.total(),h.cacheHits(),h.failed(),h.reason(),h.parent(),
                usage,access.permitted(h.account(),h.revision(),EXPORT),pending);
    }

    public Job get(String actor,String id) {
        access.require(actor,id,false);
        return view(jobs.load(id,false));
    }

    public Map<String,List<Job>> list(String actor) {
        var visible=new ArrayList<Job>();
        for (var h:db.query("SELECT * FROM translation_jobs WHERE account_id=? ORDER BY created_at DESC LIMIT 100",jobs::read,actor)) {
            try {access.revision(actor,h.revision(),false); visible.add(view(h));}
            catch(ApiException ex){ if(ex.status()!=404) throw ex; }
        }
        return Map.of("items",visible);
    }

    public Job control(String actor,String id,Control input) {
        access.require(actor,id,false);
        Header h=jobs.load(id,true);
        check(input.expectedVersion!=null && input.action!=null);
        if(input.expectedVersion!=h.version()) throw conflict();
        boolean active=Set.of("running","queued").contains(h.status());
        String next=switch(input.action) {
            case "cancel" -> active || Set.of("paused","interrupted","failed").contains(h.status()) ? "cancelled" : null;
            case "pause" -> active ? "paused" : null;
            case "resume" -> Set.of("interrupted","paused").contains(h.status()) ? "queued" : null;
            case "retry" -> h.status().equals("failed") ? "queued" : null;
            default -> throw ApiException.invalid("Unknown job action");
        };
        if(next==null || next.equals("queued") && h.claim()!=null) throw conflict();
        if(next.equals("queued")) enabled();
        db.update("""
                UPDATE translation_jobs SET status=?,version=version+1,retries=0,reason=NULL,failed_ordinal=NULL,
                    next_at=CURRENT_TIMESTAMP WHERE id=?
                """,next,id);
        jobs.event(id);
        return get(actor,id);
    }

    public Map<String,List<Map<String,Integer>>> chapters(String actor,String id){
        access.require(actor,id,false);
        return Map.of("items",db.query("""
                SELECT chapter,MIN(ordinal) FROM translation_segments WHERE job_id=? GROUP BY chapter ORDER BY chapter
                """,(r,n)->Map.of("chapter",r.getInt(1),"ordinal",r.getInt(2)),id));
    }

    public Map<String,Object> segments(String actor,String id,int offset,int limit) {
        check(offset>=0 && offset<=200000 && limit>0 && limit<=50);
        access.require(actor,id,false);
        Header h=jobs.load(id,false);
        var items=db.query("""
                SELECT ordinal,chapter,block_index,source_text,target_text,term_ids
                FROM translation_segments WHERE job_id=? AND ordinal>=? ORDER BY ordinal LIMIT ?
                """,(r,n)->{
            int i=r.getInt(1);
            String source=access.decrypt(r.getBytes(4),id+":"+i+":source");
            String machine=access.decrypt(r.getBytes(5),id+":"+i+":target");
            var ids=termIds(r.getString(6));
            var data=new LinkedHashMap<String,Object>();
            data.put("ordinal",i); data.put("chapter",r.getInt(2)); data.put("block",r.getInt(3));
            data.put("source",source); data.put("target",machine); data.put("termIds",ids);
            if(source!=null) data.putAll(edits.describe(id,i,source,machine,ids));
            return data;
        },id,offset,limit);
        access.require(actor,id,false);
        return Map.of("items",items,"total",h.total(),"offset",offset,"limit",limit);
    }

    private List<String> termIds(String raw) {
        if(raw==null) return List.of();
        try { return List.of(mapper.readValue(raw,String[].class)); }
        catch(JsonProcessingException e){throw DocumentCipher.unavailable();}
    }

    public String events(String actor,String id,long cursor) {
        var job=get(actor,id);
        check(cursor>=0 && cursor<=job.version);
        var out=new StringBuilder();
        var rows=db.queryForList("""
                SELECT version,status,completed FROM translation_events WHERE job_id=? AND version>? ORDER BY version
                """,id,cursor);
        if(job.version-cursor>128 || rows.isEmpty() && cursor<job.version) {
            append(out,id,job.version,job.status,job.completed,job.total);
        } else for(var row:rows) append(out,id,((Number)row.get("version")).longValue(),
                (String)row.get("status"),((Number)row.get("completed")).intValue(),job.total);
        return out.isEmpty()?": up to date\n\n":out.toString();
    }
    private void append(StringBuilder out,String id,long version,String state,int count,int total) {
        out.append("id: ").append(version).append("\nevent: progress\ndata: {\"jobId\":\"").append(id)
                .append("\",\"version\":").append(version).append(",\"status\":\"").append(state)
                .append("\",\"completed\":").append(count).append(",\"total\":").append(total).append("}\n\n");
    }
}
