package com.loreatlas.catalog;

import static com.loreatlas.catalog.RecommendationRunModels.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Database transactions never contain remote Agent I/O or subscriber waits. */
@Service
@Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
public class RecommendationRunService {
    static final int MAX_EVENTS=40, MAX_RESULT=2*1024*1024;
    static final Set<String> TERMINAL=Set.of("succeeded","failed","cancelled","interrupted");
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final AccountRecommendations bridge;
    private final BookshelfService shelves;
    public RecommendationRunService(JdbcTemplate jdbc, ObjectMapper mapper, AccountRecommendations bridge, BookshelfService shelves) {
        this.jdbc=jdbc; this.mapper=mapper; this.bridge=bridge; this.shelves=shelves;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Created create(String accountId, AccountModels.RecommendationRequest input, String key) {
        if (key==null || !key.matches("[A-Za-z0-9._:-]{1,128}")) throw ApiException.invalid("A valid Idempotency-Key is required");
        var normalized=bridge.normalize(input);
        String request=encode(normalized,64*1024), hash=AccountService.digest(request);
        dispatchLock();
        if(jdbc.queryForList("SELECT id FROM accounts WHERE id=? FOR UPDATE",String.class,accountId).isEmpty())
            throw new ApiException(401,"AUTH_REQUIRED","Sign in to create a recommendation run");
        var same=jdbc.query("SELECT * FROM recommendation_runs WHERE account_id=? AND idempotency_key=?",this::row,accountId,key);
        if(!same.isEmpty()) {
            Row existing=same.getFirst();
            if(!hash.equals(existing.hash())) throw new ApiException(409,"IDEMPOTENCY_CONFLICT","This key belongs to a different recommendation request");
            return new Created(detail(existing),false);
        }
        if(count("SELECT COUNT(*) FROM recommendation_runs WHERE account_id=?",accountId)>=100)
            throw new ApiException(422,"RUN_HISTORY_LIMIT","Delete a terminal run before creating more than 100 retained runs");
        if(count("SELECT COUNT(*) FROM recommendation_runs WHERE account_id=? AND status IN ('queued','running')",accountId)>=2)
            throw new ApiException(429,"RUN_ACCOUNT_BUSY","At most two active runs are allowed per account");
        if(count("SELECT COUNT(*) FROM recommendation_runs WHERE status='queued'")>=20)
            throw new ApiException(503,"RUN_QUEUE_FULL","The recommendation queue is full; retry later");
        var prepared=bridge.prepareNormalized(normalized,normalized.excludeRead()?shelves.readIds(accountId):List.of());
        String id=UUID.randomUUID().toString(); OffsetDateTime now=OffsetDateTime.now();
        jdbc.update("""
                INSERT INTO recommendation_runs(id,account_id,idempotency_key,request_hash,request_json,exclusions_json,payload_json,status,created_at)
                VALUES(?,?,?,?,?,?,?,'queued',?)
                """,id,accountId,key,hash,request,encode(prepared.exclusions(),64*1024),
                new String(prepared.body(),StandardCharsets.UTF_8),now);
        append(id,0,"accepted",mapper.valueToTree(Map.of("status","queued")),now);
        return new Created(detail(requireRow(accountId,id,false)),true);
    }

    public Map<String,Object> list(String accountId,int limit,int offset) {
        if(limit<1 || limit>50 || offset<0 || offset>100) throw ApiException.invalid("Run pagination requires limit 1 to 50 and offset 0 to 100");
        // Do not load result_json in a history listing: each result may be 2 MiB.
        var items=jdbc.query("""
                SELECT id,status,request_json,created_at,started_at,finished_at,last_sequence,error_code,error_message
                FROM recommendation_runs WHERE account_id=? ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?
                """,(rs,n)->{
                    var request=read(rs.getString("request_json"),AccountModels.RecommendationRequest.class);
                    return new Summary(rs.getString("id"),rs.getString("status"),request.query(),request.strategy(),
                            rs.getObject("created_at",OffsetDateTime.class),rs.getObject("started_at",OffsetDateTime.class),
                            rs.getObject("finished_at",OffsetDateTime.class),rs.getInt("last_sequence"),
                            error(rs.getString("error_code"),rs.getString("error_message")));
                },accountId,limit,offset);
        return Map.of("items",items,"total",count("SELECT COUNT(*) FROM recommendation_runs WHERE account_id=?",accountId),"limit",limit,"offset",offset);
    }
    public Detail owned(String accountId,String id) { return detail(requireRow(accountId,id,false)); }

    public Events events(String accountId,String id,int after) {
        Row row=requireRow(accountId,id,false);
        if(after<0 || after>row.sequence()) throw ApiException.invalid("Event cursor must not be ahead of the latest committed event");
        var items=jdbc.query("SELECT sequence,event_type,data_json,created_at FROM recommendation_run_events WHERE run_id=? AND sequence>? ORDER BY sequence LIMIT 40",
                (rs,n)->new Event(rs.getInt("sequence"),rs.getString("event_type"),rs.getObject("created_at",OffsetDateTime.class),json(rs.getString("data_json"))),id,after);
        return new Events(id,items,row.sequence(),row.status());
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Detail cancel(String accountId,String id) {
        id(id); dispatchLock(); Row row=requireRow(accountId,id,true);
        if(!TERMINAL.contains(row.status())) terminal(row,"cancelled",null,null);
        // The claim remains occupied until its HTTP operation actually stops or the bounded lease expires.
        return detail(requireRow(accountId,id,false));
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void delete(String accountId,String id) {
        Row row=requireRow(accountId,id,true);
        if(!TERMINAL.contains(row.status())) throw new ApiException(409,"RUN_ACTIVE","Cancel this run before deleting it");
        if(row.worker()!=null && row.deadline()!=null && row.deadline().isAfter(OffsetDateTime.now()))
            throw new ApiException(409,"RUN_ACTIVE","The cancelled worker is still releasing its resources; retry shortly");
        jdbc.update("DELETE FROM recommendation_runs WHERE account_id=? AND id=?",accountId,id);
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public Claim claim(String workerId) {
        dispatchLock(); expireLocked(); OffsetDateTime now=OffsetDateTime.now();
        if(count("SELECT COUNT(*) FROM recommendation_runs WHERE worker_id IS NOT NULL AND claim_deadline>?",now)>=2) return null;
        var rows=jdbc.query("SELECT * FROM recommendation_runs WHERE status='queued' ORDER BY created_at,id LIMIT 1 FOR UPDATE",this::row);
        if(rows.isEmpty()) return null;
        Row row=rows.getFirst(); OffsetDateTime deadline=now.plusSeconds(30);
        jdbc.update("UPDATE recommendation_runs SET status='running',started_at=?,worker_id=?,claim_deadline=? WHERE id=?",now,workerId,deadline,row.id());
        append(row.id(),row.sequence(),"started",mapper.valueToTree(Map.of("status","running")),now);
        return new Claim(row.id(),workerId,deadline,row.request(),row.exclusions(),row.payload());
    }

    public boolean running(String id,String workerId) {
        return count("SELECT COUNT(*) FROM recommendation_runs WHERE id=? AND worker_id=? AND status='running' AND claim_deadline>?",id,workerId,OffsetDateTime.now())==1;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public boolean trace(String id,String workerId,JsonNode trace) {
        Row row=workerRow(id,workerId);
        if(!writable(row)) return false;
        if(row.sequence()>=MAX_EVENTS-1) throw new ApiException(502,"AGENT_RESPONSE_INVALID","Recommendation progress exceeds its event limit");
        append(id,row.sequence(),"trace",trace,OffsetDateTime.now()); return true;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public boolean succeed(String id,String workerId,JsonNode result) {
        Row row=workerRow(id,workerId);
        if(!writable(row)) return false;
        String encoded=encode(result,MAX_RESULT);
        terminal(row,"succeeded",null,encoded); return true;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public boolean fail(String id,String workerId,String code,String message) {
        Row row=workerRow(id,workerId);
        if(!writable(row)) return false;
        terminal(row,"failed",new RunError(code,message),null); return true;
    }

    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void release(String id,String workerId) {
        jdbc.update("UPDATE recommendation_runs SET worker_id=NULL WHERE id=? AND worker_id=? AND status NOT IN ('queued','running')",id,workerId);
    }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void recoverExpired() { dispatchLock(); expireLocked(); }
    @Transactional(isolation=Isolation.READ_COMMITTED)
    public void interruptOwned(String workerId) {
        dispatchLock();
        var rows=jdbc.query("SELECT * FROM recommendation_runs WHERE worker_id=? FOR UPDATE",this::row,workerId);
        for(Row row:rows) if("running".equals(row.status())) terminal(row,"interrupted",new RunError("RUN_INTERRUPTED","The execution worker stopped; create a new run to retry"),null);
    }
    private void expireLocked() {
        OffsetDateTime now=OffsetDateTime.now();
        var rows=jdbc.query("SELECT * FROM recommendation_runs WHERE worker_id IS NOT NULL AND claim_deadline<=? FOR UPDATE",this::row,now);
        for(Row row:rows) {
            if("running".equals(row.status())) terminal(row,"interrupted",new RunError("RUN_INTERRUPTED","The execution claim expired; create a new run to retry"),null);
            jdbc.update("UPDATE recommendation_runs SET worker_id=NULL WHERE id=?",row.id());
        }
    }
    private boolean writable(Row row) { return row!=null && "running".equals(row.status()) && row.deadline()!=null && row.deadline().isAfter(OffsetDateTime.now()); }
    private Row workerRow(String id,String worker) {
        var rows=jdbc.query("SELECT * FROM recommendation_runs WHERE id=? AND worker_id=? FOR UPDATE",this::row,id,worker);
        return rows.isEmpty()?null:rows.getFirst();
    }
    private void terminal(Row row,String state,RunError error,String result) {
        OffsetDateTime now=OffsetDateTime.now();
        jdbc.update("UPDATE recommendation_runs SET status=?,finished_at=?,result_json=?,error_code=?,error_message=? WHERE id=?",
                state,now,result,error==null?null:error.code(),error==null?null:error.message(),row.id());
        var data=mapper.createObjectNode().put("status",state);
        data.set("error",mapper.valueToTree(error)); append(row.id(),row.sequence(),"terminal",data,now);
    }
    private void append(String id,int current,String type,JsonNode data,OffsetDateTime now) {
        if(current>=MAX_EVENTS) throw new IllegalStateException("Run event capacity exceeded");
        jdbc.update("INSERT INTO recommendation_run_events(run_id,sequence,event_type,data_json,created_at) VALUES(?,?,?,?,?)",id,current+1,type,encode(data,8*1024),now);
        jdbc.update("UPDATE recommendation_runs SET last_sequence=? WHERE id=?",current+1,id);
    }
    private void dispatchLock() { jdbc.queryForObject("SELECT id FROM recommendation_dispatch_lock WHERE id=1 FOR UPDATE",Integer.class); }
    private Row requireRow(String accountId,String id,boolean lock) {
        id(id); var rows=jdbc.query("SELECT * FROM recommendation_runs WHERE account_id=? AND id=?"+(lock?" FOR UPDATE":""),this::row,accountId,id);
        if(rows.isEmpty()) throw notFound(); return rows.getFirst();
    }
    private Detail detail(Row row) {
        return new Detail(row.id(),row.status(),row.request().query(),row.request().strategy(),row.created(),row.started(),row.finished(),row.sequence(),
                row.error(),row.request(),row.exclusions(),row.result());
    }
    private Row row(java.sql.ResultSet rs,int n) throws java.sql.SQLException {
        return new Row(rs.getString("id"),rs.getString("request_hash"),rs.getString("status"),read(rs.getString("request_json"),AccountModels.RecommendationRequest.class),
                strings(rs.getString("exclusions_json")),rs.getString("payload_json"),rs.getObject("created_at",OffsetDateTime.class),
                rs.getObject("started_at",OffsetDateTime.class),rs.getObject("finished_at",OffsetDateTime.class),rs.getString("worker_id"),
                rs.getObject("claim_deadline",OffsetDateTime.class),rs.getInt("last_sequence"),error(rs.getString("error_code"),rs.getString("error_message")),
                rs.getString("result_json")==null?null:json(rs.getString("result_json")));
    }
    private static RunError error(String code,String message) { return code==null?null:new RunError(code,message); }
    private static void id(String value) { if(value==null || !value.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")) throw notFound(); }
    private static ApiException notFound() { return new ApiException(404,"RUN_NOT_FOUND","Recommendation run not found"); }
    private int count(String sql,Object... args) { return Objects.requireNonNull(jdbc.queryForObject(sql,Integer.class,args)); }
    private String encode(Object value,int maximum) {
        try {
            byte[] bytes=mapper.writeValueAsBytes(value);
            if(bytes.length>maximum) throw new ApiException(413,"PAYLOAD_TOO_LARGE","Execution metadata exceeds its size limit");
            return new String(bytes,StandardCharsets.UTF_8);
        } catch(JsonProcessingException e) { throw new IllegalStateException("Cannot encode execution metadata",e); }
    }
    private JsonNode json(String value) { try { return mapper.readTree(value); } catch(JsonProcessingException e) { throw new IllegalStateException("Invalid stored execution metadata",e); } }
    private <T> T read(String value,Class<T> type) { try { return mapper.readValue(value,type); } catch(JsonProcessingException e) { throw new IllegalStateException("Invalid stored execution metadata",e); } }
    private List<String> strings(String value) { try { return mapper.readValue(value,new TypeReference<List<String>>(){}); } catch(JsonProcessingException e) { throw new IllegalStateException("Invalid stored execution exclusions",e); } }
    private record Row(String id,String hash,String status,AccountModels.RecommendationRequest request,List<String> exclusions,String payload,
                       OffsetDateTime created,OffsetDateTime started,OffsetDateTime finished,String worker,OffsetDateTime deadline,int sequence,RunError error,JsonNode result) {}
}
