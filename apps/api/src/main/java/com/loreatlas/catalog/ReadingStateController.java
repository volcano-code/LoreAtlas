package com.loreatlas.catalog;

import com.loreatlas.catalog.ReadingStateService.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/me/documents")
public class ReadingStateController {
    private final ReadingStateService states;
    private final AccountSecurity security;

    public ReadingStateController(ReadingStateService states, AccountSecurity security) {
        this.states = states;
        this.security = security;
    }

    @PostMapping(value="/links", consumes="application/json")
    public Link link(@RequestBody OptIn input, HttpServletRequest request) {
        return states.link(security.mutation(request, true).user().id(), input);
    }

    @GetMapping("/{id}/state")
    public State get(@PathVariable String id, HttpServletRequest request) {
        return states.get(security.documentRead(request, true).user().id(), id);
    }

    @PutMapping(value="/{id}/state", consumes="application/json")
    public ResponseEntity<State> put(@PathVariable String id, @RequestBody Mutation mutation, HttpServletRequest request) {
        var result = states.put(security.mutation(request, true).user().id(), id, mutation);
        return ResponseEntity.status(result.conflict() ? 409 : 200).body(result.state());
    }
}
