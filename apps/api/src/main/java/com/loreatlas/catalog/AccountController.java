package com.loreatlas.catalog;

import static com.loreatlas.catalog.AccountModels.*;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/me")
public class AccountController {
    private final AccountSecurity security;
    private final BookshelfService shelves;
    private final AccountRecommendations recommendations;
    public AccountController(AccountSecurity security, BookshelfService shelves, AccountRecommendations recommendations) {
        this.security = security; this.shelves = shelves; this.recommendations = recommendations;
    }

    @GetMapping("/shelf")
    public Map<String,Object> shelf(HttpServletRequest request) { return shelves.list(security.requireSession(request).user().id()); }

    @PutMapping(value = "/shelf/{workId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ShelfItem put(@PathVariable String workId, @RequestBody ShelfChange input, HttpServletRequest request) {
        return shelves.put(security.mutation(request, true).user().id(), workId, input);
    }

    @DeleteMapping("/shelf/{workId}")
    public ResponseEntity<Void> delete(@PathVariable String workId, @RequestParam Long expectedVersion, HttpServletRequest request) {
        shelves.delete(security.mutation(request, true).user().id(), workId, expectedVersion);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/shelf/import", consumes = MediaType.APPLICATION_JSON_VALUE)
    public AccountModels.ImportResult importItems(@RequestBody ShelfImport input, HttpServletRequest request) {
        return shelves.importItems(security.mutation(request, true).user().id(), input);
    }

    @PostMapping(value = "/recommendations", consumes = MediaType.APPLICATION_JSON_VALUE)
    public JsonNode recommendations(@RequestBody RecommendationRequest input, HttpServletRequest request) {
        return recommendations.recommend(security.mutation(request, true).user().id(), input);
    }
}
