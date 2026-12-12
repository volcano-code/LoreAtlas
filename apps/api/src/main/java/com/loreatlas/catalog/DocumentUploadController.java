package com.loreatlas.catalog;

import static com.loreatlas.catalog.DocumentImportService.*;
import static org.springframework.http.MediaType.*;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class DocumentUploadController {
    private final DocumentImportService imports;
    private final AccountSecurity accounts;
    private final AdminSecurity admin;

    public DocumentUploadController(DocumentImportService imports, AccountSecurity accounts, AdminSecurity admin) {
        this.imports = imports;
        this.accounts = accounts;
        this.admin = admin;
    }

    // A null owner here is reserved for the authenticated publisher lane.
    private String owner(HttpServletRequest request, boolean mutation) {
        var headers = Collections.list(request.getHeaders("X-Admin-Token"));
        if (!headers.isEmpty()) {
            admin.authorize(headers.size() == 1 ? headers.getFirst() : null);
            return null;
        }
        return (mutation ? accounts.mutation(request, true) : accounts.documentRead(request, true)).user().id();
    }

    @PostMapping(value="/imports", consumes=APPLICATION_JSON_VALUE)
    public Upload create(@RequestBody Request input, HttpServletRequest request) {
        return imports.create(owner(request, true), input);
    }

    @GetMapping("/imports")
    public Map<String,List<Upload>> list(@RequestParam(required=false) String workId, HttpServletRequest request) {
        var items = workId != null ? imports.publicEditions(workId) : imports.list(owner(request, false));
        return Map.of("items", items);
    }

    @PutMapping(value="/imports/{id}/parts/{n}", consumes=APPLICATION_OCTET_STREAM_VALUE)
    public Upload put(@PathVariable String id, @PathVariable int n, HttpServletRequest request) throws IOException {
        String owner = owner(request, true);
        var hashes = Collections.list(request.getHeaders("X-Part-SHA256"));
        if (hashes.size() != 1) throw ApiException.invalid("A single X-Part-SHA256 header is required");
        byte[] bytes = request.getInputStream().readNBytes(PART_SIZE + 1);
        if (bytes.length > PART_SIZE) throw new ApiException(413, "PAYLOAD_TOO_LARGE", "Part exceeds 1 MiB");
        return imports.put(owner, id, n, hashes.getFirst(), bytes);
    }

    @PostMapping("/imports/{id}/complete")
    public Upload complete(@PathVariable String id, HttpServletRequest request) {
        return imports.complete(owner(request, true), id);
    }

    @GetMapping("/imports/{id}/parts/{n}")
    public ResponseEntity<byte[]> read(@PathVariable String id, @PathVariable int n, HttpServletRequest request) {
        var session = accounts.documentRead(request, false);
        var part = imports.read(session == null ? null : session.user().id(), id, n);
        return ResponseEntity.ok().contentType(APPLICATION_OCTET_STREAM)
                .header("X-Part-SHA256", part.sha256()).body(part.bytes());
    }

    @DeleteMapping("/imports/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id, HttpServletRequest request) {
        imports.delete(owner(request, true), id);
        return ResponseEntity.noContent().build();
    }
}
