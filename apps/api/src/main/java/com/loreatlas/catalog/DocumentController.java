package com.loreatlas.catalog;

import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/works")
public class DocumentController {
    private final DocumentGrantService grants;
    private final AccountSecurity security;

    public DocumentController(DocumentGrantService grants, AccountSecurity security) {
        this.grants = grants;
        this.security = security;
    }

    @GetMapping("/{id}/access")
    public List<DocumentGrantService.Access> access(@PathVariable String id, HttpServletRequest request) {
        var session = security.documentRead(request,false);
        return grants.access(session == null ? null : session.user().id(), id, OffsetDateTime.now());
    }
}
