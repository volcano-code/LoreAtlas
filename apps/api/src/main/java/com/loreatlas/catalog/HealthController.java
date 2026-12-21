package com.loreatlas.catalog;

import java.sql.*;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Liveness is independent of dependencies. Readiness waits for all startup runners. */
@RestController
@RequestMapping("/api/v1/health")
public class HealthController {
    // Parse the columns used by core features without returning or scanning private rows.
    // The three coordination rows must exist before writes or run dispatch can work.
    static final String CORE_SCHEMA="""
            SELECT
              (SELECT data_value FROM catalogue_metadata WHERE 1=0),
              (SELECT content_hash FROM works WHERE 1=0),
              (SELECT entity_type FROM entities WHERE 1=0),
              (SELECT alias_normalized FROM entity_aliases WHERE 1=0),
              (SELECT category FROM entity_categories WHERE 1=0),
              (SELECT metadata_allowed FROM sources WHERE 1=0),
              (SELECT alias_normalized FROM work_aliases WHERE 1=0),
              (SELECT source_id FROM work_sources WHERE 1=0),
              (SELECT review_status FROM work_entities WHERE 1=0),
              (SELECT source_id FROM relation_evidence WHERE 1=0),
              (SELECT verification FROM editions WHERE 1=0),
              (SELECT source_id FROM edition_sources WHERE 1=0),
              (SELECT completed_at FROM import_jobs WHERE 1=0),
              (SELECT password_hash FROM accounts WHERE 1=0),
              (SELECT token_hash FROM account_sessions WHERE 1=0),
              (SELECT attempts FROM auth_rate_buckets WHERE 1=0),
              (SELECT version FROM bookshelf_items WHERE 1=0),
              (SELECT proposed_changes FROM correction_proposals WHERE 1=0),
              (SELECT applied_changes FROM catalogue_changes WHERE 1=0),
              (SELECT snapshot_json FROM reading_plans WHERE 1=0),
              (SELECT payload_json FROM recommendation_runs WHERE 1=0),
              (SELECT data_json FROM recommendation_run_events WHERE 1=0),
              (SELECT glossary_universe FROM document_revisions WHERE 1=0),
              (SELECT payload FROM glossary_versions WHERE 1=0),
              (SELECT revoked_at FROM document_grants WHERE 1=0),
              (SELECT use_name FROM document_grant_uses WHERE 1=0),
              (SELECT encrypted_manifest FROM document_uploads WHERE 1=0),
              (SELECT encrypted_bytes FROM document_upload_parts WHERE 1=0),
              (SELECT encrypted_state FROM reading_states WHERE 1=0),
              (SELECT request_hash FROM reading_mutations WHERE 1=0),
              (SELECT purge_id FROM document_purges WHERE 1=0),
              (SELECT allow_translate FROM document_uploads WHERE 1=0),
              (SELECT cost FROM usage_ledger WHERE 1=0),
              (SELECT plan_json FROM translation_quotes WHERE 1=0),
              (SELECT lease_until FROM translation_jobs WHERE 1=0),
              (SELECT target_text FROM translation_segments WHERE 1=0),
              (SELECT version FROM translation_events WHERE 1=0),
              (SELECT fingerprint FROM translation_attempts WHERE 1=0),
              (SELECT translated FROM translation_cache WHERE 1=0),
              (SELECT version FROM translation_alignments WHERE 1=0),
              (SELECT version FROM translation_revisions WHERE 1=0),
              (SELECT code FROM translation_reviews WHERE 1=0),
              (SELECT version_id FROM glossary_imports WHERE 1=0),
              (SELECT success FROM flyway_schema_history WHERE 1=0)
            FROM catalogue_lock c
            CROSS JOIN auth_rate_lock a
            CROSS JOIN recommendation_dispatch_lock r
            WHERE c.id=1 AND a.id=1 AND r.id=1
            """;
    private final ApplicationAvailability availability;
    private final DataSource dataSource;
    private final BuildVersion version;
    private final AgentStartupGate agentStartup;
    private final boolean workerEnabled;

    public HealthController(ApplicationAvailability availability,DataSource dataSource,BuildVersion version,
                            AgentStartupGate agentStartup,
                            @Value("${recommendation-runs.worker-enabled:true}") boolean workerEnabled) {
        this.availability=availability; this.dataSource=dataSource; this.version=version;
        this.agentStartup=agentStartup; this.workerEnabled=workerEnabled;
    }

    public record Status(String status,String service,String version,Map<String,String> checks) {}

    @GetMapping(value="/live",produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Status> live() {
        return ResponseEntity.ok(new Status("ok","catalogue",version.value(),Map.of("process","up")));
    }

    @GetMapping(value="/ready",produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Status> ready() {
        boolean started=availability.getReadinessState()==ReadinessState.ACCEPTING_TRAFFIC;
        Map<String,String> checks=new LinkedHashMap<>();
        checks.put("startup",started?"ready":"starting");
        checks.put("database","not_checked");
        checks.put("schema","not_checked");
        checks.put("backgroundWorker",workerEnabled?"enabled":"disabled");
        checks.put("agentStartup",agentStartup.status());
        if(started) checkDatabase(checks);
        boolean ready=started && "up".equals(checks.get("database")) && "ready".equals(checks.get("schema"));
        return ResponseEntity.status(ready?200:503)
                .body(new Status(ready?"ok":"unavailable","catalogue",version.value(),Map.copyOf(checks)));
    }

    private void checkDatabase(Map<String,String> checks) {
        try(Connection connection=dataSource.getConnection()) {
            int previousTimeout=connection.getNetworkTimeout();
            try {
                // JDBC's direct executor adds no background tasks. Hikari bounds acquisition.
                connection.setNetworkTimeout(Runnable::run,1500);
                try(Statement statement=connection.createStatement()) {
                    statement.setQueryTimeout(1);
                    try(ResultSet result=statement.executeQuery("SELECT 1")) {
                        if(!result.next() || result.getInt(1)!=1) throw new SQLException("Readiness probe failed");
                    }
                    checks.put("database","up");
                    checks.put("schema","unavailable");
                    try(ResultSet result=statement.executeQuery(CORE_SCHEMA)) {
                        if(result.next()) checks.put("schema","ready");
                    } catch(SQLException ignored) { /* Only the allowlisted state is exposed. */ }
                }
            } finally {
                try { connection.setNetworkTimeout(Runnable::run,previousTimeout); }
                catch(SQLException ignored) { /* A broken pooled connection is closed below. */ }
            }
        } catch(SQLException | RuntimeException ignored) {
            checks.put("database","down");
            checks.put("schema","not_checked");
        }
    }
}
