package com.loreatlas.catalog;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class GraphController {
    private final GraphService service;

    public GraphController(GraphService service) { this.service = service; }

    @GetMapping("/graph")
    public GraphModels.Graph graph(@RequestParam String entity,
                                   @RequestParam(required = false) String category,
                                   @RequestParam(defaultValue = "2") int depth,
                                   @RequestParam(defaultValue = "20") int limit) {
        return service.graph(entity, category, depth, limit);
    }
}
