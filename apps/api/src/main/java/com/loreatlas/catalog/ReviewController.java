package com.loreatlas.catalog;

import static com.loreatlas.catalog.ReviewModels.*;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
public class ReviewController {
    private final ReviewService reviews;
    private final AccountSecurity accounts;
    private final AdminSecurity admins;
    public ReviewController(ReviewService reviews, AccountSecurity accounts, AdminSecurity admins) {
        this.reviews = reviews; this.accounts = accounts; this.admins = admins;
    }
    @GetMapping("/works/{id}/review-context")
    public Context context(@PathVariable String id) { return reviews.context(id); }

    @GetMapping("/works/{id}/history")
    public Map<String,Object> history(@PathVariable String id, @RequestParam(defaultValue="20") int limit,
                                     @RequestParam(defaultValue="0") int offset) { return reviews.history(id, limit, offset); }

    @PostMapping(value="/me/corrections", consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Correction> submit(@RequestBody Submission input,
            @RequestHeader(value="Idempotency-Key", required=false) String key, HttpServletRequest request) {
        return ResponseEntity.status(201).body(reviews.submit(accounts.mutation(request, true).user().id(), input, key));
    }
    @GetMapping("/me/corrections")
    public Map<String,Object> mine(@RequestParam(required=false) String status, @RequestParam(defaultValue="20") int limit,
                                  @RequestParam(defaultValue="0") int offset, HttpServletRequest request) {
        return reviews.list(accounts.requireSession(request).user().id(), status, limit, offset);
    }
    @GetMapping("/me/corrections/{id}")
    public Correction mine(@PathVariable String id, HttpServletRequest request) {
        return reviews.owned(accounts.requireSession(request).user().id(), id);
    }
    @GetMapping("/admin/corrections")
    public Map<String,Object> queue(@RequestHeader(value="X-Admin-Token", required=false) String token,
            @RequestParam(required=false) String status, @RequestParam(defaultValue="20") int limit,
            @RequestParam(defaultValue="0") int offset) {
        admins.authorize(token); return reviews.list(null, status, limit, offset);
    }
    @GetMapping("/admin/corrections/{id}")
    public Map<String,Object> inspect(@PathVariable String id,
            @RequestHeader(value="X-Admin-Token", required=false) String token) {
        admins.authorize(token); return reviews.inspect(id);
    }
    @PostMapping(value="/admin/corrections/{id}/review", consumes=MediaType.APPLICATION_JSON_VALUE)
    public Correction review(@PathVariable String id, @RequestBody Decision input,
            @RequestHeader(value="X-Admin-Token", required=false) String token) {
        admins.authorize(token); return reviews.review(id, input);
    }
}
