package com.loreatlas.catalog;

import static com.loreatlas.catalog.TranslationJobService.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class TranslationController {
    private final AccountSecurity accounts;
    private final AdminSecurity admins;
    private final TranslationJobService service;
    private final TranslationRecoveryService recovery;
    public TranslationController(AccountSecurity accounts,AdminSecurity admins,TranslationJobService service,
                                 TranslationRecoveryService recovery){
        this.accounts=accounts; this.admins=admins; this.service=service; this.recovery=recovery;
    }
    private String reader(HttpServletRequest r){return accounts.documentRead(r,true).user().id();}
    private String writer(HttpServletRequest r){return accounts.mutation(r,true).user().id();}
    @GetMapping("/me/translations/capabilities")
    public Capabilities capabilities(HttpServletRequest r,@RequestParam String revisionId){
        return service.capabilities(reader(r),revisionId);
    }
    @PostMapping(value="/me/translations/quote",consumes="application/json")
    public Quote quote(HttpServletRequest r,@RequestBody Plan body) throws IOException {
        return service.quote(writer(r),body);
    }
    @PostMapping(value="/me/translations",consumes="application/json")
    public Job start(HttpServletRequest r,@RequestBody Start body) throws IOException {
        return service.start(writer(r),body);
    }
    @GetMapping("/me/translations")
    public Map<String,List<Job>> list(HttpServletRequest r){return service.list(reader(r));}
    @GetMapping("/me/translations/{id}")
    public Job get(HttpServletRequest r,@PathVariable String id){return service.get(reader(r),id);}
    @PostMapping(value="/me/translations/{id}/control",consumes="application/json")
    public Job control(HttpServletRequest r,@PathVariable String id,@RequestBody Control body){
        return service.control(writer(r),id,body);
    }
    @GetMapping("/me/translations/{id}/chapters")
    public Map<String,List<Map<String,Integer>>> chapters(HttpServletRequest r,@PathVariable String id){
        return service.chapters(reader(r),id);
    }
    @GetMapping("/me/translations/{id}/segments")
    public Map<String,Object> segments(HttpServletRequest r,@PathVariable String id,
            @RequestParam(defaultValue="0") int offset,@RequestParam(defaultValue="20") int limit) {
        var owner=reader(r);
        var response=service.segments(owner,id,offset,limit);
        if(!reader(r).equals(owner)) throw DocumentLifecycleService.unavailable();
        return response;
    }
    @GetMapping(value="/me/translations/{id}/events",produces="text/event-stream")
    public String events(HttpServletRequest r,@PathVariable String id,
            @RequestHeader(value="Last-Event-ID",defaultValue="0") long cursor){
        return service.events(reader(r),id,cursor);
    }
    @PostMapping(value="/admin/translation-attempts/{id}/reconcile",consumes="application/json")
    public Map<String,String> reconcile(@RequestHeader(value="X-Admin-Token",required=false) String token,
            @PathVariable String id,@RequestBody TranslationRecoveryService.Receipt body) {
        admins.authorize(token);
        return Map.of("state",recovery.reconcile(id,body));
    }
}
