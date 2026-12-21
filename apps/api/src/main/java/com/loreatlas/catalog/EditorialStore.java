package com.loreatlas.catalog;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** All editorial writes lock the same job first, including proposals from a worker. */
@Component
final class EditorialStore {
    record Job(String id,String actor,String glossary,String work,String universe,String model,String revision) {}
    record State(long version,String action,String origin,String text,String note,boolean locked,String glossary,
                 String candidate,String candidateGlossary,String checked,String dismissalScope,Map<String,Long> dismissals) {
        @Override public String toString() { return "State[redacted]"; }
        static State machine(String text,String glossary) {
            return new State(0,"machine","machine",text,null,false,glossary,null,null,null,null,Map.of());
        }
    }
    record Segment(int ordinal,int chapter,int block,String source,String machine,List<String> terms,State state) {
        @Override public String toString() { return "Segment[redacted]"; }
    }
    record HistoryRow(State state,OffsetDateTime createdAt) {}

    final JdbcTemplate db;
    final TranslationAccess access;
    final GlossaryService glossaries;
    private final ObjectMapper json;

    EditorialStore(JdbcTemplate db,TranslationAccess access,GlossaryService glossaries,ObjectMapper json) {
        this.db=db;
        this.access=access;
        this.glossaries=glossaries;
        this.json=json;
    }

    static void valid(boolean ok) {
        if (!ok) throw ApiException.invalid("Invalid translation revision");
    }
    static void require(boolean ok) {
        if (!ok) throw new ApiException(409,"REVISION_CONFLICT","Refresh the segment and review its current revision");
    }

    Job job(String id,boolean lock) {
        if (lock && db.queryForList("SELECT id FROM translation_jobs WHERE id=? FOR UPDATE",String.class,id).isEmpty())
            throw DocumentLifecycleService.unavailable();
        var jobs=db.query("""
                SELECT j.account_id,j.glossary_version,d.work_id,d.glossary_universe,j.model,j.revision_id
                FROM translation_jobs j JOIN document_revisions d ON d.id=j.revision_id WHERE j.id=?
                """,(rs,n)->new Job(id,rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),
                    rs.getString(5),rs.getString(6)),id);
        if (jobs.isEmpty()) throw DocumentLifecycleService.unavailable();
        return jobs.getFirst();
    }

    Job authorize(String actor,String id,boolean export,boolean lock) {
        access.require(actor,id,export);
        Job job=job(id,lock);
        if (lock) access.require(actor,id,export);
        return job;
    }

    private static String context(String job,int ordinal,long version) {
        return job+":"+ordinal+":revision:"+version;
    }
    private State decode(String job,int ordinal,long version,byte[] bytes) {
        try {
            return json.readValue(access.decrypt(bytes,context(job,ordinal,version)),State.class);
        } catch (IOException e) { throw DocumentCipher.unavailable(); }
    }

    void append(String job,int ordinal,State state) {
        require(state.version<=10000);
        try {
            var bytes=access.encrypt(json.writeValueAsString(state),context(job,ordinal,state.version));
            db.update("INSERT INTO translation_revisions(job_id,ordinal,version,encrypted_state) VALUES(?,?,?,?)",
                    job,ordinal,state.version,bytes);
        } catch (IOException e) { throw DocumentCipher.unavailable(); }
    }

    State current(String job,int ordinal,String machine,String glossary) {
        var rows=db.query("""
                SELECT version,encrypted_state FROM translation_revisions
                WHERE job_id=? AND ordinal=? ORDER BY version DESC LIMIT 1
                """,(rs,n)->decode(job,ordinal,rs.getLong(1),rs.getBytes(2)),job,ordinal);
        return rows.isEmpty() ? State.machine(machine,glossary) : rows.getFirst();
    }

    List<HistoryRow> history(String id,int ordinal,long max,int limit) {
        return db.query("""
                SELECT version,encrypted_state,created_at FROM translation_revisions
                WHERE job_id=? AND ordinal=? AND version<=? ORDER BY version DESC LIMIT ?
                """,(rs,n)->new HistoryRow(decode(id,ordinal,rs.getLong(1),rs.getBytes(2)),
                rs.getObject(3,OffsetDateTime.class)),id,ordinal,max,limit);
    }

    List<Segment> range(Job job,int start,int end) {
        return db.query("""
                SELECT s.ordinal,s.chapter,s.block_index,s.source_text,s.target_text,s.term_ids,
                       r.version,r.encrypted_state
                FROM translation_segments s LEFT JOIN translation_revisions r
                ON r.job_id=s.job_id AND r.ordinal=s.ordinal AND r.version=(
                  SELECT MAX(h.version) FROM translation_revisions h WHERE h.job_id=s.job_id AND h.ordinal=s.ordinal)
                WHERE s.job_id=? AND s.ordinal BETWEEN ? AND ? ORDER BY s.ordinal
                """,(rs,n)->{
            int i=rs.getInt(1);
            String prefix=job.id+":"+i+":";
            String source=access.decrypt(rs.getBytes(4),prefix+"source");
            String machine=access.decrypt(rs.getBytes(5),prefix+"target");
            List<String> terms;
            try { terms=rs.getString(6)==null?List.of():List.of(json.readValue(rs.getString(6),String[].class)); }
            catch (IOException e) { throw DocumentCipher.unavailable(); }
            long version=rs.getLong(7);
            State state=version==0 ? State.machine(machine,job.glossary) : decode(job.id,i,version,rs.getBytes(8));
            return new Segment(i,rs.getInt(2),rs.getInt(3),source,machine,terms,state);
        },job.id,start,end);
    }

    Segment segment(Job job,int ordinal) {
        var rows=range(job,ordinal,ordinal);
        if (rows.isEmpty()) throw DocumentLifecycleService.unavailable();
        return rows.getFirst();
    }
}
