package com.loreatlas.catalog;

import static com.loreatlas.catalog.Models.*;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/admin")
public class AdminController {
    private final CatalogueService service;
    private final AdminSecurity security;
    public AdminController(CatalogueService service, AdminSecurity security) {
        this.service=service; this.security=security;
    }
    @PostMapping("/imports") public ImportResult importDataset(@RequestHeader(value="X-Admin-Token",required=false) String token,
            @RequestHeader(value="Idempotency-Key",required=false) String key,@RequestBody Dataset dataset) {
        security.authorize(token); return service.importDataset(dataset,key);
    }
    @GetMapping("/imports") public Map<String,Object> imports(@RequestHeader(value="X-Admin-Token",required=false) String token) {
        security.authorize(token); return Map.of("items",service.imports());
    }
}
