package com.loreatlas.catalog;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Coordination for both interactive controls and worker transactions. */
@Component
final class TranslationJobs {
    record Header(String id,String account,String revision,String parent,String scope,String glossary,String model,
                  String tariff,long estimated,OffsetDateTime created,String status,long version,int completed,
                  int total,int cacheHits,Integer failed,String reason,String claim,int retries) {}

    private final JdbcTemplate db;
    TranslationJobs(JdbcTemplate db){this.db=db;}
    static String uuid(){return UUID.randomUUID().toString();}
    static ApiException conflict(){return new ApiException(409,"TRANSLATION_CONFLICT","Reload the current job and retry");}

    Header read(ResultSet r,int n) throws SQLException {
        return new Header(r.getString("id"),r.getString("account_id"),r.getString("revision_id"),
                r.getString("parent_job_id"),r.getString("scope"),r.getString("glossary_version"),r.getString("model"),
                r.getString("tariff_version"),r.getLong("estimated_tokens"),r.getObject("created_at",OffsetDateTime.class),
                r.getString("status"),r.getLong("version"),r.getInt("completed"),r.getInt("total"),r.getInt("cache_hits"),
                (Integer)r.getObject("failed_ordinal"),r.getString("reason"),r.getString("claim_id"),r.getInt("retries"));
    }

    Header load(String id,boolean lock) {
        var rows=db.query("SELECT * FROM translation_jobs WHERE id=?"+(lock?" FOR UPDATE":""),this::read,id);
        if(rows.isEmpty()) throw DocumentLifecycleService.unavailable();
        return rows.getFirst();
    }

    // Each visible transition has a cursor. Older clients restart from the latest count snapshot.
    void event(String id) {
        db.update("""
                INSERT INTO translation_events(job_id,version,status,completed)
                SELECT id,version,status,completed FROM translation_jobs WHERE id=?
                """,id);
        db.update("""
                DELETE FROM translation_events WHERE job_id=? AND version<=
                (SELECT version-128 FROM translation_jobs WHERE id=?)
                """,id,id);
    }

    void finish(Header h,String state,int added,int hits,String reason,int retries) {
        int count=h.completed+added;
        if(count>h.total) throw conflict();
        if(h.status.equals("cancelled")) state="cancelled";
        else if(count==h.total && !state.equals("cancelled")) state="succeeded";
        else if(state.equals("queued") && h.status.equals("paused")) state="paused";
        var next=OffsetDateTime.now().plusSeconds(retries>0 ? 1L<<Math.min(retries,5) : 0);
        int changed=db.update("""
                UPDATE translation_jobs SET status=?,completed=?,version=version+1,cache_hits=cache_hits+?,
                  reason=?,failed_ordinal=?,claim_id=NULL,lease_until=NULL,retries=?,next_at=?
                WHERE id=? AND version=?
                """,state,count,hits,reason,reason==null?null:count,retries,next,h.id,h.version);
        if(changed!=1) throw conflict();
        event(h.id);
    }
}
