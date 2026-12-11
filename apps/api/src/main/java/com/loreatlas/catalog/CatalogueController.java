package com.loreatlas.catalog;

import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class CatalogueController {
    private final CatalogueService service;
    private final Environment environment;
    public CatalogueController(CatalogueService service, Environment environment) { this.service=service; this.environment=environment; }
    @GetMapping("/health") public Map<String,String> health() {
        service.checkDatabase();
        return Map.of("status","ok","profile",environment.getActiveProfiles().length == 0 ? "postgresql" : String.join(",",environment.getActiveProfiles()));
    }
    @GetMapping("/catalog/stats") public Map<String,Object> stats() { return service.stats(); }
    @GetMapping("/catalog/snapshot") public com.fasterxml.jackson.databind.node.ObjectNode snapshot() { return service.snapshot(); }
    @GetMapping("/works") public Map<String,Object> works(@RequestParam(required=false) String q,
            @RequestParam(required=false) String category,@RequestParam(required=false) String entity,
            @RequestParam(defaultValue="false") boolean chineseOnly,@RequestParam(defaultValue="20") int limit,@RequestParam(defaultValue="0") int offset) {
        return service.search(q,category,entity,chineseOnly,limit,offset);
    }
    @GetMapping("/works/{id}") public Map<String,Object> work(@PathVariable String id) { return service.detail(id); }
    @GetMapping("/entities") public Map<String,Object> entities(@RequestParam(required=false) String q,@RequestParam(required=false) String category) {
        return Map.of("items",service.entities(q,category));
    }
    @GetMapping("/sources") public Map<String,Object> sources() { return Map.of("items",service.sources()); }
}
