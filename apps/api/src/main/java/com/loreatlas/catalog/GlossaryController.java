package com.loreatlas.catalog;

import static com.loreatlas.catalog.GlossaryService.*;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class GlossaryController {
    private final AccountSecurity accounts;
    private final AdminSecurity admins;
    private final GlossaryService glossaries;
    private final PersonalGlossaryService personal;

    public GlossaryController(AccountSecurity accounts,AdminSecurity admins,GlossaryService glossaries,PersonalGlossaryService personal) {
        this.personal=personal;
        this.accounts=accounts;
        this.admins=admins;
        this.glossaries=glossaries;
    }

    @GetMapping("/glossaries/{version}")
    public Snapshot read(@PathVariable String version,HttpServletRequest request) {
        var session=accounts.documentRead(request,false);
        return glossaries.read(session==null ? null : session.user().id(),version);
    }

    @PostMapping(value="/admin/glossaries",consumes="application/json")
    public Snapshot publish(@RequestHeader(value="X-Admin-Token",required=false) String token,@RequestBody Publication body) {
        admins.authorize(token);
        return glossaries.publish(body);
    }

    @GetMapping("/me/glossaries")
    public java.util.Map<String,List<String>> versions(HttpServletRequest request) {
        return java.util.Map.of("versions",personal.versions(accounts.documentRead(request,true).user().id()));
    }

    @PostMapping(value="/me/glossaries/import",consumes="application/json")
    public PersonalGlossaryService.Preview importTerms(@RequestBody PersonalGlossaryService.Input input,
                                                        HttpServletRequest request) {
        return personal.csv(accounts.mutation(request,true).user().id(),input);
    }

    @PostMapping(value="/me/glossaries",consumes="application/json")
    public Snapshot prefer(@RequestBody Preference body,HttpServletRequest request) {
        return glossaries.prefer(accounts.mutation(request,true).user().id(),body);
    }

    @PostMapping(value="/me/documents/{id}/terms",consumes="application/json")
    public List<TermMatch> resolve(@PathVariable String id,@RequestBody Lookup body,HttpServletRequest request) {
        var actor=accounts.mutation(request,true).user().id();
        var result=glossaries.resolveTerms(actor,id,body.sourceIds(),body.glossaryVersion());
        if (!accounts.documentRead(request,true).user().id().equals(actor)) throw DocumentLifecycleService.unavailable();
        return result;
    }
}
