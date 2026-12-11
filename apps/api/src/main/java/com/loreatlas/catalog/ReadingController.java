package com.loreatlas.catalog;

import static com.loreatlas.catalog.ReadingModels.*;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class ReadingController {
    private final ReadingPlanService plans;
    private final AccountSecurity security;
    public ReadingController(ReadingPlanService plans, AccountSecurity security) { this.plans = plans; this.security = security; }

    @GetMapping("/reading-routes")
    public Map<String,Object> routes(@RequestParam(required=false) String category, @RequestParam(required=false) String entity) {
        return plans.routes(category, entity);
    }
    @GetMapping("/reading-routes/{id}")
    public RouteDetail route(@PathVariable String id) { return plans.route(id); }
    @PostMapping(value="/reading-plans/preview", consumes=MediaType.APPLICATION_JSON_VALUE)
    public PlanPreview guestPreview(@RequestBody GuestPreviewRequest input) { return plans.preview(input); }
    @PostMapping(value="/me/reading-plans/preview", consumes=MediaType.APPLICATION_JSON_VALUE)
    public PlanPreview accountPreview(@RequestBody AccountPreviewRequest input, HttpServletRequest request) {
        return plans.previewForAccount(security.mutation(request, true).user().id(), input);
    }
    @PostMapping(value="/me/reading-plans", consumes=MediaType.APPLICATION_JSON_VALUE)
    public SaveResult save(@RequestBody SaveRequest input, HttpServletRequest request) {
        return plans.save(security.mutation(request, true).user().id(), input);
    }
    @GetMapping("/me/reading-plans")
    public Map<String,Object> saved(HttpServletRequest request) { return plans.list(security.requireSession(request).user().id()); }
    @GetMapping("/me/reading-plans/{id}")
    public SavedPlan savedDetail(@PathVariable String id, HttpServletRequest request) {
        return plans.owned(security.requireSession(request).user().id(), id);
    }
    @DeleteMapping("/me/reading-plans/{id}")
    public ResponseEntity<Void> delete(@PathVariable String id, HttpServletRequest request) {
        plans.delete(security.mutation(request, true).user().id(), id);
        return ResponseEntity.noContent().build();
    }
}
