package com.loreatlas.catalog;

import static com.loreatlas.catalog.RecommendationRunModels.*;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/v1/me/recommendation-runs")
public class RecommendationRunController {
    private final AccountSecurity security;
    private final RecommendationRunService runs;
    private final RecommendationRunStreams streams;
    public RecommendationRunController(AccountSecurity security,RecommendationRunService runs,RecommendationRunStreams streams) {
        this.security=security; this.runs=runs; this.streams=streams;
    }
    @PostMapping(value="",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Created> create(@RequestBody AccountModels.RecommendationRequest input,HttpServletRequest request) {
        String owner=security.mutation(request,true).user().id();
        var keys=Collections.list(request.getHeaders("Idempotency-Key"));
        if(keys.size()!=1) throw ApiException.invalid("Exactly one Idempotency-Key is required");
        return ResponseEntity.accepted().body(runs.create(owner,input,keys.getFirst()));
    }
    @GetMapping("") public Map<String,Object> list(@RequestParam(defaultValue="20") int limit,@RequestParam(defaultValue="0") int offset,HttpServletRequest request) {
        return runs.list(security.requireSession(request).user().id(),limit,offset);
    }
    @GetMapping("/{id}") public Detail detail(@PathVariable String id,HttpServletRequest request) {
        return runs.owned(security.requireSession(request).user().id(),id);
    }
    @PostMapping("/{id}/cancel") public Detail cancel(@PathVariable String id,HttpServletRequest request) {
        return runs.cancel(security.mutation(request,true).user().id(),id);
    }
    @DeleteMapping("/{id}") public ResponseEntity<Void> delete(@PathVariable String id,HttpServletRequest request) {
        runs.delete(security.mutation(request,true).user().id(),id); return ResponseEntity.noContent().build();
    }
    @GetMapping("/{id}/events") public Events events(@PathVariable String id,@RequestParam(defaultValue="0") int after,HttpServletRequest request) {
        return runs.events(security.requireSession(request).user().id(),id,after);
    }
    @GetMapping(value="/{id}/stream",produces=MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> stream(@PathVariable String id,@RequestParam(required=false) String after,HttpServletRequest request) {
        String owner=security.requireSession(request).user().id();
        var last=Collections.list(request.getHeaders("Last-Event-ID"));
        if(last.size()>1) throw ApiException.invalid("Only one Last-Event-ID is allowed");
        int cursor=cursor(after), header=last.isEmpty()?0:cursor(last.getFirst());
        if(after!=null && !last.isEmpty() && cursor!=header) throw ApiException.invalid("Event cursors must agree");
        if(after==null) cursor=header;
        if(request.getParameterValues("after")!=null && request.getParameterValues("after").length!=1)
            throw ApiException.invalid("Only one event cursor is allowed");
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).header("X-Accel-Buffering","no")
                .body(streams.subscribe(owner,AccountSecurity.token(request),id,cursor));
    }
    private static int cursor(String value) {
        if(value==null) return 0;
        if(!value.matches("0|[1-9][0-9]?")) throw ApiException.invalid("Event cursor must be an integer from 0 to 40");
        int result=Integer.parseInt(value); if(result>40) throw ApiException.invalid("Event cursor must be an integer from 0 to 40"); return result;
    }
}
