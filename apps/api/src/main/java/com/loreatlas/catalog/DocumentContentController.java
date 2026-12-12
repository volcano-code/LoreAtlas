package com.loreatlas.catalog;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class DocumentContentController {
    private final AccountSecurity accounts;
    private final DocumentContentService content;
    private final DocumentLifecycleService lifecycle;

    public DocumentContentController(AccountSecurity accounts, DocumentContentService content, DocumentLifecycleService lifecycle) {
        this.accounts=accounts;
        this.content=content;
        this.lifecycle=lifecycle;
    }

    @GetMapping("/documents/{id}/chapters/{n}")
    public DocumentContentService.Chapter chapter(@PathVariable String id, @PathVariable int n, HttpServletRequest request) {
        var session=accounts.documentRead(request,false);
        var chapter=content.chapter(session==null ? null : session.user().id(),id,n);
        if (session!=null && !accounts.documentRead(request,true).user().id().equals(session.user().id()))
            throw DocumentLifecycleService.unavailable();
        return chapter;
    }

    @GetMapping("/documents/{id}/permit")
    public DocumentContentService.Permit permit(@PathVariable String id, HttpServletRequest request) {
        var session=accounts.documentRead(request,false);
        return content.permit(session==null ? null : session.user().id(),id);
    }

    @DeleteMapping("/me/documents/{id}")
    public DocumentLifecycleService.Receipt remove(@PathVariable String id,HttpServletRequest request) {
        return lifecycle.remove(accounts.mutation(request,true).user().id(),id);
    }
}
