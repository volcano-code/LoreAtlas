package com.loreatlas.catalog;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/me/translations/{id}")
public class TranslationReviewController {
    private final AccountSecurity accounts;
    private final AlignmentService alignments;
    private final TranslationRevisionService revisions;
    private final GlossaryImpactService impact;
    private final TranslationExportService exports;

    public TranslationReviewController(AccountSecurity accounts,AlignmentService alignments,
            TranslationRevisionService revisions,GlossaryImpactService impact,TranslationExportService exports) {
        this.accounts=accounts;
        this.alignments=alignments;
        this.revisions=revisions;
        this.impact=impact;
        this.exports=exports;
    }

    private String reader(HttpServletRequest request) {
        return accounts.documentRead(request,true).user().id();
    }

    @PostMapping(value="/segments/{ordinal}/revise",consumes="application/json")
    public TranslationRevisionService.Change revise(@PathVariable String id,@PathVariable int ordinal,
            @RequestBody TranslationRevisionService.Edit input,HttpServletRequest request) {
        return revisions.revise(accounts.mutation(request,true).user().id(),id,ordinal,input);
    }

    @GetMapping("/segments/{ordinal}/history")
    public TranslationRevisionService.History history(@PathVariable String id,@PathVariable int ordinal,
            @RequestParam(defaultValue="0") int offset,@RequestParam(defaultValue="20") int limit,
            HttpServletRequest request) {
        String actor=reader(request);
        var result=revisions.history(actor,id,ordinal,offset,limit);
        if (!reader(request).equals(actor)) throw DocumentLifecycleService.unavailable();
        return result;
    }

    @PostMapping(value="/alignment",consumes="application/json")
    public AlignmentService.Result align(@PathVariable String id,@RequestBody AlignmentService.Input input,
            HttpServletRequest request) {
        return alignments.save(accounts.mutation(request,true).user().id(),id,input);
    }

    @PostMapping(value="/impact",consumes="application/json")
    public GlossaryImpactService.Result preview(@PathVariable String id,@RequestBody GlossaryImpactService.Input input,
            HttpServletRequest request) {
        var actor=accounts.mutation(request,true).user().id();
        var result=impact.preview(actor,id,input);
        if (!reader(request).equals(actor)) throw DocumentLifecycleService.unavailable();
        return result;
    }

    @GetMapping("/export")
    public TranslationExportService.File export(@PathVariable String id,@RequestParam String format,
            HttpServletRequest request) {
        String actor=reader(request);
        var file=exports.export(actor,id,format);
        if (!reader(request).equals(actor)) throw DocumentLifecycleService.unavailable();
        return file;
    }
}
