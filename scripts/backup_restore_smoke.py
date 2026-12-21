#!/usr/bin/env python3
"""Real PostgreSQL backup/recovery drill using only newly created random databases.

Run against a disposable test cluster. No existing application database is read,
modified, or dropped. Test databases and private backups are retained for review.
This fixture applies the real migration SQL directly and supplies synthetic Flyway
history; it is not a Flyway-engine or application-HTTP acceptance test.
"""
from __future__ import annotations

import base64
import contextlib
import hashlib
import io
import json
from pathlib import Path
import secrets
import uuid

import database_backup as backup


def require(condition, code):
    if not condition:
        raise backup.BackupError(code, "An isolated recovery-drill assertion failed; no automatic database cleanup is attempted.")


def literal(value):
    if value is None:
        return "NULL"
    if isinstance(value, bool):
        return "TRUE" if value else "FALSE"
    if isinstance(value, (int, float)):
        return str(value)
    if isinstance(value, (dict, list)):
        value = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
    return "'" + str(value).replace("'", "''") + "'"


def insert(table, row):
    # Table/column identifiers below are fixed fixture code, never CLI input.
    return "INSERT INTO public." + table + "(" + ",".join(row) + ") VALUES(" + ",".join(literal(value) for value in row.values()) + ");"


def private_json(path, value):
    with backup.private_create(path) as target:
        target.write((json.dumps(value, ensure_ascii=False, indent=2) + "\n").encode())


def document_fixture(statements, account_id, evidence, now):
    # Keep every grant on a synthetic revision, separate from the real metadata seed.
    digest = hashlib.sha256(b"synthetic recovery document").hexdigest()
    work_id, edition_id = "synthetic-recovery-work", "synthetic-recovery-edition"
    statements.append(insert("works", {"id": work_id, "title": "Synthetic recovery work",
        "chinese_title_status": "none", "category": "fantasy", "author": "Synthetic",
        "kind": "novel", "intro": "Synthetic recovery fixture", "intro_status": "bibliographic",
        "verified_chinese": False, "site_readable": False, "content_hash": digest}))
    statements.append(insert("editions", {"id": edition_id, "work_id": work_id, "language": "en",
        "title": "Synthetic recovery edition", "verification": "unverified", "access": "unavailable"}))
    grant_ids = {}
    for scope, revoked_at in (("PUBLIC", None), ("ACCOUNT", None), ("OWNER", "2026-02-01T00:00:00Z")):
        revision_id, grant_id = str(uuid.uuid4()), str(uuid.uuid4())
        grant_ids[scope] = grant_id
        if scope == "OWNER":
            private_revision_id = revision_id
        statements.append(insert("document_revisions", {"id": revision_id, "work_id": work_id,
            "edition_id": edition_id, "edition_language": "en", "edition_isbn": None,
            "edition_title": "Synthetic recovery edition", "edition_publisher": None, "edition_translator": None,
            "owner_account_id": account_id if scope == "OWNER" else None,
            "content_sha256": hashlib.sha256((digest + scope).encode()).hexdigest(), "created_at": now}))
        statements.append(insert("document_grants", {"id": grant_id, "revision_id": revision_id, "scope": scope,
            "account_id": account_id if scope == "ACCOUNT" else None, "evidence_ref": evidence,
            "destination": None, "granted_at": now, "expires_at": "2100-01-01T00:00:00Z", "revoked_at": revoked_at}))
        statements.append(insert("document_grant_uses", {"grant_id": grant_id, "use_name": "read"}))
    # Opaque synthetic bytes test preservation and removal, without real keys or book data.
    statements.append(insert("reading_states", {"account_id": account_id, "revision_id": private_revision_id,
        "version": 1, "encrypted_state": secrets.token_hex(32)}))
    statements.append(insert("reading_mutations", {"account_id": account_id, "revision_id": private_revision_id,
        "mutation_id": str(uuid.uuid4()), "request_hash": secrets.token_hex(32), "applied_version": 1}))
    # A completed receipt survives independently of the deleted revision.
    statements.append(insert("document_purges", {"purge_id": str(uuid.uuid4()), "revision_id": str(uuid.uuid4()),
        "owner_account_id": account_id, "requested_at": now, "completed_at": now}))
    for committed in (True, False):
        upload_id = str(uuid.uuid4())
        part_hash = hashlib.sha256((digest + ("OWNER" if committed else "draft")).encode()).hexdigest()
        statements.append(insert("document_uploads", {"id": upload_id, "owner_account_id": account_id,
            "encrypted_title": secrets.token_hex(20), "format": "txt", "byte_length": 12,
            "content_sha256": part_hash, "evidence_ref": evidence, "grant_expires_at": "2100-01-01T00:00:00Z",
            "created_at": now, "expires_at": None if committed else "2100-01-01T00:00:00Z",
            "revision_id": private_revision_id if committed else None,
            "encrypted_manifest": secrets.token_hex(20) if committed else None}))
        statements.append(insert("document_upload_parts", {"upload_id": upload_id, "part_number": 0,
            "part_sha256": part_hash, "encrypted_bytes": secrets.token_hex(20)}))
    translation_fixture(statements, account_id, private_revision_id, now)
    return grant_ids["PUBLIC"]


def translation_fixture(statements, account_id, revision_id, now):
    # No model calls or real private material. Opaque fixture bytes must round-trip exactly.
    def identifier():
        return str(uuid.uuid4())

    private = "personal-" + identifier()
    statements.append(insert("glossary_versions", {"version_id": private, "owner_account_id": account_id,
        "base_version": "warhammer-1", "payload": "import-" + secrets.token_hex(32)}))
    statements.append(insert("glossary_imports", {"version_id": private, "encrypted_terms": secrets.token_hex(32)}))
    context = {"account_id": account_id, "revision_id": revision_id, "model": "fixture",
               "tariff_version": "synthetic", "estimated_tokens": 100}
    statements.append(insert("translation_quotes", {**context, "id": identifier(),
        "plan_json": {"scope": "book"}, "expires_at": "2100-01-01T00:00:00Z"}))
    for status, attempt, claimed in (
            ("queued", None, False), ("running", None, True), ("running", "sent", True),
            ("paused", "sent", True), ("paused", None, False), ("cancelled", "sent", True),
            ("review_required", "uncertain", False), ("failed", "not_sent", False),
            ("succeeded", "settled", False)):
        job = identifier()
        done = status == "succeeded"
        fields = {"status": status, "version": 1, "completed": int(done)}
        statements.append(insert("translation_jobs", {**context, **fields, "id": job,
            "quote_id": identifier(), "request_key": identifier(), "scope": "chapter", "total": 1,
            "glossary_version": private, "claim_id": identifier() if claimed else None,
            "lease_until": "2100-01-01T00:00:00Z" if claimed else None, "created_at": now}))
        statements.append(insert("translation_events", {"job_id": job, **fields}))
        segment = {"job_id": job, "ordinal": 0}
        statements.append(insert("translation_segments", {**segment, "chapter": 0, "block_index": 0,
            "source_text": secrets.token_hex(32) if attempt else None,
            "target_text": secrets.token_hex(32) if done else None}))
        if not attempt:
            continue
        request = identifier()
        state = {"settled": "settled", "not_sent": "released"}.get(attempt, "held")
        statements.append(insert("usage_ledger", {"attempt_id": request, "job_id": job, "account_id": account_id,
            "day_utc": "2026-01-01", "state": state, "provider": "synthetic", "model": context["model"],
            "currency": "CNY", "tariff_version": context["tariff_version"], "input_rate": 0,
            "output_rate": 0, "cache_rate": 0, "max_cost": 0, "input_tokens": 65 if done else 0,
            "output_tokens": 28 if done else 0}))
        statements.append(insert("translation_attempts", {"id": request, "job_id": job, "state": attempt,
            "first_ordinal": 0, "batch_size": 1, "fingerprint": secrets.token_hex(32),
            "receipt_id": request if done else None}))
        if done:
            statements.append(insert("translation_cache", {"account_id": account_id, "revision_id": revision_id,
                "fingerprint": secrets.token_hex(32), "translated": secrets.token_hex(32)}))
            statements.append(insert("translation_alignments", {"job_id": job, "version": 1,
                "alignment_id": identifier(), "first_source": 0, "last_source": 0, "first_target": 0,
                "last_target": 0, "first_affected": 0, "last_affected": 0, "active": True, "is_reset": False}))
            statements.append(insert("translation_revisions", {**segment, "version": 1,
                "encrypted_state": secrets.token_hex(32)}))
            statements.append(insert("translation_reviews", {**segment, "version": 1, "code": "number",
                "encrypted_reason": secrets.token_hex(32)}))


def fixture(pg, database):
    statements = ["BEGIN;", """CREATE TABLE public.flyway_schema_history (
        installed_rank INTEGER PRIMARY KEY, version VARCHAR(50), description VARCHAR(200) NOT NULL,
        type VARCHAR(20) NOT NULL, script VARCHAR(1000) NOT NULL, checksum INTEGER,
        installed_by VARCHAR(100) NOT NULL, installed_on TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
        execution_time INTEGER NOT NULL, success BOOLEAN NOT NULL);"""]
    for rank, migration in enumerate(backup.local_migrations(), 1):
        statements.append((backup.MIGRATIONS / migration["script"]).read_text())
        statements.append(insert("flyway_schema_history", {
            "installed_rank": rank, "version": migration["version"],
            "description": "Synthetic history: migration SQL applied directly by recovery drill",
            "type": "SQL", "script": migration["script"], "checksum": None,
            "installed_by": "recovery_drill", "execution_time": 0, "success": True,
        }))
    catalogue = json.loads((backup.ROOT / "data/catalogue.v1.json").read_text())
    work = catalogue["works"][0]
    source = next(row for row in catalogue["sources"] if row["id"] == work["sourceIds"][0])
    permissions = source["permissions"]
    statements.append(insert("sources", {
        "id": source["id"], "title": source["title"], "url": source["url"],
        "source_type": source["sourceType"], "checked_at": source["checkedAt"],
        "metadata_allowed": permissions["metadata"], "embedding_allowed": permissions["embedding"],
        "llm_context_allowed": permissions["llmContext"], "full_text_allowed": permissions["fullText"],
        "notes": source["notes"],
    }))
    statements.append(insert("works", {
        "id": work["id"], "title": work["title"], "chinese_title": work["chineseTitle"],
        "chinese_title_status": work["chineseTitleStatus"], "category": work["category"],
        "author": work["author"], "series": work["series"], "sequence_number": work["sequence"],
        "kind": work["kind"], "publication_year": work["year"], "intro": work["intro"],
        "intro_status": work["introStatus"], "verified_chinese": work["verifiedChinese"],
        "site_readable": work["siteReadable"], "content_hash": hashlib.sha256(json.dumps(work, sort_keys=True).encode()).hexdigest(),
    }))
    statements.append(insert("work_sources", {"work_id": work["id"], "source_id": source["id"]}))
    account_id = str(uuid.uuid4())
    secret_marker = "private-drill-" + secrets.token_hex(16)
    password = secrets.token_urlsafe(32)
    salt = secrets.token_bytes(16)
    password_hash = "pbkdf2-sha256$600000$" + base64.b64encode(salt).decode() + "$" + base64.b64encode(hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 600000)).decode()
    now = "2026-01-01T00:00:00Z"
    statements.append(insert("accounts", {"id": account_id, "username": "drill_" + secrets.token_hex(8),
        "display_name": "Synthetic recovery account", "password_hash": password_hash,
        "shelf_revision": 1, "created_at": now}))
    public_grant = document_fixture(statements, account_id, secret_marker, now)
    sessions = []
    for _ in range(2):
        token = secrets.token_urlsafe(32)
        token_hash = hashlib.sha256(token.encode()).hexdigest()
        sessions.append(token_hash)
        statements.append(insert("account_sessions", {"token_hash": token_hash, "account_id": account_id,
            "csrf_token": secrets.token_urlsafe(32), "created_at": now, "expires_at": "2100-01-01T00:00:00Z"}))
    statements.append(insert("bookshelf_items", {"account_id": account_id, "work_id": work["id"],
        "status": "read", "version": 1, "added_at": now, "updated_at": now}))
    revision = hashlib.sha256(secret_marker.encode()).hexdigest()
    statements.append(insert("reading_plans", {"id": str(uuid.uuid4()), "account_id": account_id,
        "route_id": "synthetic-recovery-drill", "target_work_id": work["id"], "chinese_only": False,
        "route_revision": revision, "snapshot_json": {"fixture": True, "work": work, "sources": [source], "privateMarker": secret_marker},
        "created_at": now}))
    proposal = str(uuid.uuid4())
    evidence = [{"sourceId": source["id"], "url": source["url"]}]
    statements.append(insert("correction_proposals", {"id": proposal, "account_id": account_id,
        "work_id": work["id"], "work_title": work["title"], "base_revision": revision,
        "idempotency_key": str(uuid.uuid4()), "request_hash": revision, "previous_values": {"intro": work["intro"]},
        "proposed_changes": {"intro": work["intro"]}, "reason": secret_marker, "evidence_snapshot": evidence,
        "status": "approved", "review_note": "Synthetic recovery fixture only", "created_at": now, "reviewed_at": now}))
    statements.append(insert("catalogue_changes", {"id": proposal, "work_id": work["id"],
        "previous_values": {"intro": work["intro"]}, "applied_changes": {"intro": work["intro"]},
        "evidence_snapshot": evidence, "reviewed_at": now}))
    run_ids = {}
    request = {"query": secret_marker, "category": work["category"], "entityId": None,
        "chineseOnly": False, "limit": 3, "excludeWorkIds": [], "excludeRead": False, "strategy": "rules"}
    for status in ("queued", "running", "succeeded", "failed", "cancelled", "interrupted"):
        run_id = str(uuid.uuid4())
        run_ids[status] = run_id
        terminal = status not in {"queued", "running"}
        claimed = status in {"running", "cancelled"}
        error_code = "RUN_" + status.upper() if terminal and status != "succeeded" else None
        statements.append(insert("recommendation_runs", {"id": run_id, "account_id": account_id,
            "idempotency_key": str(uuid.uuid4()), "request_hash": revision, "request_json": request,
            "exclusions_json": [], "payload_json": {"fixture": True, "privateMarker": secret_marker},
            "status": status, "created_at": now, "started_at": now if status != "queued" else None,
            "finished_at": now if terminal else None, "worker_id": str(uuid.uuid4()) if claimed else None,
            "claim_deadline": "2100-01-01T00:00:00Z" if claimed else None,
            "last_sequence": 3 if terminal else (2 if status == "running" else 1),
            "result_json": {"fixture": True, "strategy": "rules", "items": [], "privateMarker": secret_marker} if status == "succeeded" else None,
            "error_code": error_code, "error_message": "Synthetic terminal fixture" if error_code else None}))
        event_types = ["accepted"] + (["started"] if status != "queued" else []) + (["terminal"] if terminal else [])
        for sequence, event_type in enumerate(event_types, 1):
            data = {"status": status} if event_type == "terminal" else {"fixture": True, "privateMarker": secret_marker}
            statements.append(insert("recommendation_run_events", {"run_id": run_id, "sequence": sequence,
                "event_type": event_type, "data_json": data, "created_at": now}))
    statements.append("COMMIT;")
    pg.query(database, "\n".join(statements), stage="load_fixture")
    return {"runIds": run_ids, "sessions": sessions, "publicGrant": public_grant,
            "secrets": [password, password_hash, secret_marker, *sessions]}


def snapshot(pg, database):
    tables = backup.strict_json(pg.query(database,
        "SELECT json_agg(tablename ORDER BY tablename) FROM pg_tables WHERE schemaname='public';", stage="snapshot_tables"))
    require(isinstance(tables, list), "FIXTURE_TABLES_MISSING")
    result = {}
    for table in tables:
        require(isinstance(table, str) and backup.DATABASE_NAME.fullmatch(table), "UNEXPECTED_FIXTURE_TABLE")
        result[table] = backup.strict_json(pg.query(database,
            "SELECT COALESCE(json_agg(to_jsonb(t) ORDER BY to_jsonb(t)::text),'[]'::json) FROM public." + table + " t;",
            stage="snapshot_rows"))
    return result


def exists(pg, database):
    return pg.query("postgres", "SELECT EXISTS(SELECT 1 FROM pg_database WHERE datname=" + literal(database) + ");",
                    stage="check_drill_database").strip() == b"t"


def invoke(arguments, expected_status, expected_code=None, *, expected_stage=None):
    # Exercise the production CLI parser, exact JSON output and exit status while
    # keeping intentionally failing tool diagnostics away from distributable logs.
    capture = io.StringIO()
    with contextlib.redirect_stdout(capture):
        exit_code = backup.main(arguments)
    result = backup.strict_json(capture.getvalue())
    # Keep the failing operation visible when the production CLI fails inside
    # the drill. Never copy a whole CLI response to the shareable report.
    if result.get("status") == "failed" and (
            result["error"]["code"] != expected_code or (expected_stage and result.get("stage") != expected_stage)):
        raise backup.BackupError(result["error"]["code"], "An isolated backup or restore command failed.",
                                 **diagnostics(result))
    require(exit_code == (2 if expected_status == "failed" else 0), "CLI_EXIT_STATUS_MISMATCH")
    require(result.get("status") == expected_status, "CLI_REPORT_STATUS_MISMATCH")
    if expected_code:
        require(result.get("error", {}).get("code") == expected_code, "CLI_ERROR_CODE_MISMATCH")
    return result


def clone_bundle(source, target, replacement=None, update_digest=False):
    target.mkdir(mode=0o700)
    manifest = backup.strict_json((source / backup.MANIFEST_NAME).read_bytes())
    data = (source / backup.DUMP_NAME).read_bytes() if replacement is None else replacement
    with backup.private_create(target / backup.DUMP_NAME) as handle:
        handle.write(data)
    if update_digest:
        manifest["archive"].update(bytes=len(data), sha256=hashlib.sha256(data).hexdigest())
    private_json(target / backup.MANIFEST_NAME, manifest)


def assert_translation_quarantine(before, after):
    require(before["translation_quotes"] and not after["translation_quotes"], "RESTORED_QUOTE_SURVIVED")
    attempts = {a["id"]: a for a in after["translation_attempts"]}
    require(len(attempts) == len(before["translation_attempts"]), "TRANSLATION_ATTEMPTS_CHANGED")
    pending = set()
    for attempt in before["translation_attempts"]:
        expected = dict(attempt, state="uncertain") if attempt["state"] == "sent" else attempt
        require(attempts.get(attempt["id"]) == expected, "TRANSLATION_DISPATCH_STATE_INCORRECT")
        if expected["state"] == "uncertain":
            pending.add(attempt["job_id"])
    jobs = {job["id"]: job for job in after["translation_jobs"]}
    require(len(jobs) == len(before["translation_jobs"]), "TRANSLATION_JOB_SET_CHANGED")
    events = list(before["translation_events"])
    for job in before["translation_jobs"]:
        expected = dict(job, claim_id=None, lease_until=None)
        if job["id"] in pending and job["status"] not in {"cancelled", "review_required"}:
            expected.update(status="review_required", reason="UNCONFIRMED")
        elif job["status"] in {"queued", "running"}:
            expected.update(status="interrupted", reason="BACKUP_RESTORED")
        if expected["status"] != job["status"]:
            expected.update(version=job["version"] + 1, failed_ordinal=job["completed"])
            events.append({"job_id": job["id"], "version": expected["version"],
                           "status": expected["status"], "completed": job["completed"]})
        require(jobs.get(job["id"]) == expected, "RESTORED_TRANSLATION_STATE_INCORRECT")

    def cursor(event):
        return event["job_id"], event["version"]

    require(sorted(after["translation_events"], key=cursor) == sorted(events, key=cursor),
            "TRANSLATION_EVENT_HISTORY_CHANGED")


def assert_recovered(before, after):
    require(set(before) == set(after), "RECOVERY_TABLE_SET_CHANGED")
    if "translation_jobs" in before:
        assert_translation_quarantine(before, after)
    for table in before:
        if table not in {"account_sessions", "recommendation_runs", "recommendation_run_events", "document_grants",
                          "translation_quotes", "translation_jobs", "translation_events", "translation_attempts",
                          "document_uploads", "document_upload_parts"}:
            require(before[table] == after[table], "PRESERVED_DATA_CHANGED")
    retained = [row for row in before["document_uploads"] if row["revision_id"] is not None]
    ids = {row["id"] for row in retained}
    parts = [row for row in before["document_upload_parts"] if row["upload_id"] in ids]
    require(after["document_uploads"] == retained and after["document_upload_parts"] == parts, "RESTORED_UPLOADS_INCORRECT")
    grants = {row["id"]: row for row in after["document_grants"]}
    require(set(grants) == {row["id"] for row in before["document_grants"]}, "GRANT_HISTORY_CHANGED")
    for original in before["document_grants"]:
        current = grants[original["id"]]
        require(current["revoked_at"] is not None, "RESTORED_GRANT_SURVIVED")
        expected = original if original["revoked_at"] is not None else dict(original, revoked_at=current["revoked_at"])
        require(current == expected, "GRANT_HISTORY_CHANGED")
    require(after["account_sessions"] == [], "RESTORED_SESSION_SURVIVED")
    runs = {row["id"]: row for row in after["recommendation_runs"]}
    require(all(row["worker_id"] is None and row["claim_deadline"] is None for row in runs.values()), "RESTORED_CLAIM_SURVIVED")
    require(all(row["status"] not in {"queued", "running"} for row in runs.values()), "RESTORED_WORK_IS_REPLAYABLE")
    expected_ids = {row["id"] for row in before["recommendation_runs"]}
    require(set(runs) == expected_ids, "RESTORED_RUN_SET_CHANGED")
    mutable = {"status", "finished_at", "result_json", "error_code", "error_message", "last_sequence", "worker_id", "claim_deadline"}
    for original in before["recommendation_runs"]:
        current = runs[original["id"]]
        expected = dict(original, worker_id=None, claim_deadline=None)
        prefix = sorted((row for row in before["recommendation_run_events"] if row["run_id"] == original["id"]), key=lambda row: row["sequence"])
        events = sorted((row for row in after["recommendation_run_events"] if row["run_id"] == original["id"]), key=lambda row: row["sequence"])
        if original["status"] in {"queued", "running"}:
            require(all(current[key] == original[key] for key in original if key not in mutable), "ACTIVE_RUN_CONTEXT_CHANGED")
            require(current["status"] == "interrupted" and current["error_code"] == "RUN_INTERRUPTED"
                and current["result_json"] is None and current["finished_at"] is not None
                and "backup" in current["error_message"].lower(), "RESTORED_ACTIVE_RUN_NOT_INTERRUPTED")
            require(current["last_sequence"] == original["last_sequence"] + 1 and events[:-1] == prefix
                and len(events) == len(prefix) + 1 and events[-1]["event_type"] == "terminal"
                and events[-1]["sequence"] == current["last_sequence"]
                and sum(row["event_type"] == "terminal" for row in events) == 1, "RESTORED_TERMINAL_NOT_UNIQUE")
            terminal = json.loads(events[-1]["data_json"])
            require(terminal == {"status": "interrupted", "error": {"code": current["error_code"], "message": current["error_message"]}}, "RESTORED_TERMINAL_DATA_MISMATCH")
        else:
            require(current == expected and events == prefix, "TERMINAL_HISTORY_CHANGED")


def drill(args):
    suffix = secrets.token_hex(8)
    names = {key: "loreatlas_drill_" + key + "_" + suffix for key in ("src", "dst", "corrupt", "badarchive", "badhistory")}
    private_json(args.output / "inspection.json", {"schemaVersion": 1, "syntheticOnly": True,
        "databases": names, "automaticCleanup": False, "applicationStarted": False})
    common = ["--transport", args.transport, "--timeout-seconds", str(args.timeout_seconds)]
    if args.pg_bin:
        common += ["--pg-bin", str(args.pg_bin)]
    checks = []
    with backup.connection_environment(args.transport) as env:
        pg = backup.Postgres(args.transport, args.pg_bin, args.timeout_seconds, env)
        pg.check_tools()
        require(not any(exists(pg, name) for name in names.values()), "RANDOM_TEST_DATABASE_COLLISION")
        pg.query("postgres", 'CREATE DATABASE "' + names["src"] + '" TEMPLATE template0;', stage="create_source")
        state = fixture(pg, names["src"])
        before = snapshot(pg, names["src"])
        bundle = args.output / "valid"
        backed_up = invoke(["backup", "--database", names["src"], "--output", str(bundle), *common], "backed_up")
        verified = invoke(["verify", "--backup", str(bundle)], "verified")
        require(verified["compatibleWithCheckout"] and verified["archiveSha256"] == backed_up["archiveSha256"], "VALID_BACKUP_NOT_VERIFIED")
        checks.append("real_custom_dump_private_permissions_and_integrity")
        manifest_text = (bundle / backup.MANIFEST_NAME).read_text()
        require(not any(secret in manifest_text for secret in state["secrets"]), "PRIVATE_VALUE_IN_MANIFEST")
        checks.append("manifest_excludes_private_fixture_values")
        queued = state["runIds"]["queued"]
        pg.query(names["src"], "BEGIN; DELETE FROM public.account_sessions WHERE token_hash=" + literal(state["sessions"][0]) + ";"
            + "UPDATE public.document_grants SET revoked_at=CURRENT_TIMESTAMP WHERE id=" + literal(state["publicGrant"]) + ";"
            + "UPDATE public.recommendation_runs SET status='succeeded',finished_at=CURRENT_TIMESTAMP,last_sequence=2,result_json='{}' WHERE id=" + literal(queued) + ";"
            + "INSERT INTO public.recommendation_run_events SELECT id,2,'terminal','{\"status\":\"succeeded\"}',finished_at FROM public.recommendation_runs WHERE id=" + literal(queued) + "; COMMIT;",
            stage="advance_source")
        advanced_source = snapshot(pg, names["src"])
        require(len(advanced_source["account_sessions"]) == 1 and next(row for row in advanced_source["recommendation_runs"] if row["id"] == queued)["status"] == "succeeded", "SOURCE_TIME_DIFFERENCE_NOT_ESTABLISHED")
        require(any(row["id"] == state["publicGrant"] and row["revoked_at"] is None
                    for row in before["document_grants"]) and
                any(row["id"] == state["publicGrant"] and row["revoked_at"] is not None
                    for row in advanced_source["document_grants"]), "SOURCE_REVOCATION_NOT_ESTABLISHED")
        checks.append("source_logout_and_completion_after_backup")
        restored = invoke(["restore-to-new", "--backup", str(bundle), "--database", names["dst"], *common], "restored")
        require({key: restored[key] for key in ("sessionsRevoked", "activeRunsInterrupted", "claimsCleared")} == {
            "sessionsRevoked": 2, "activeRunsInterrupted": 2, "claimsCleared": 2}, "RESTORE_COUNTERS_MISMATCH")
        require(restored.get("documentGrantsRevoked") == 2, "RESTORE_GRANT_COUNTER_MISMATCH")
        require(restored.get("pendingUploadsRemoved") == 1, "RESTORE_UPLOAD_COUNTER_MISMATCH")
        after = snapshot(pg, names["dst"])
        assert_recovered(before, after)
        checks += ["pending_uploads_purged_and_published_bytes_preserved",
            "translation_quotes_removed_claims_cleared_and_jobs_not_replayable",
            "unconfirmed_translation_attempts_quarantined_without_changing_ledger_or_reviving_cancellations",
            "completed_translations_events_reviews_and_private_glossaries_preserved",
            "all_restored_document_grants_revoked_without_rewriting_history",
            "all_restored_sessions_revoked", "active_runs_interrupted_once_without_replayable_queue",
            "all_claims_cleared_including_cancelled_run", "terminal_results_and_event_prefixes_preserved",
            "accounts_shelves_plans_catalogue_permissions_and_reviews_preserved"]
        require(snapshot(pg, names["src"]) == advanced_source, "SOURCE_CHANGED_DURING_RESTORE")
        checks.append("source_is_unchanged_by_restore")
        rejected = invoke(["restore-to-new", "--backup", str(bundle), "--database", names["dst"], *common], "failed", "TARGET_ALREADY_EXISTS")
        require(rejected["targetCreated"] is False and snapshot(pg, names["dst"]) == after, "EXISTING_TARGET_MODIFIED")
        checks.append("existing_target_refused_without_modification")
        corrupt = args.output / "corrupt"
        raw = (bundle / backup.DUMP_NAME).read_bytes()
        clone_bundle(bundle, corrupt, raw[:-1] + bytes([raw[-1] ^ 1]))
        invoke(["restore-to-new", "--backup", str(corrupt), "--database", names["corrupt"], *common], "failed", "ARCHIVE_MISMATCH")
        require(not exists(pg, names["corrupt"]), "CORRUPTION_CREATED_DATABASE")
        checks.append("corrupt_dump_refused_before_database_creation")
        malformed = args.output / "badarchive"
        clone_bundle(bundle, malformed, b"PGDMPintentionally-invalid-test-archive", update_digest=True)
        failure = invoke(["restore-to-new", "--backup", str(malformed), "--database", names["badarchive"], *common],
                         "failed", "PG_COMMAND_FAILED", expected_stage="restore_archive")
        require(failure["targetRetained"] is True and failure["automaticDropAttempted"] is False and exists(pg, names["badarchive"]), "RESTORE_FAILURE_TARGET_NOT_RETAINED")
        require(pg.query(names["badarchive"], "SELECT COUNT(*) FROM pg_tables WHERE schemaname='public';",
                         stage="check_failed_restore").strip() == b"0", "FAILED_ARCHIVE_PARTIALLY_RESTORED")
        checks.append("real_pg_restore_failure_retains_empty_new_target")
        running = state["runIds"]["running"]
        pg.query(names["src"], "DELETE FROM public.recommendation_run_events WHERE run_id=" + literal(running) + " AND sequence=2;",
                 stage="invalidate_history")
        invalid_before = snapshot(pg, names["src"])
        invalid_bundle = args.output / "badhistory"
        invoke(["backup", "--database", names["src"], "--output", str(invalid_bundle), *common], "backed_up")
        failure = invoke(["restore-to-new", "--backup", str(invalid_bundle), "--database", names["badhistory"], *common],
                         "failed", "PG_COMMAND_FAILED", expected_stage="quarantine")
        require(failure["targetRetained"] and not failure["applicationStarted"]
            and snapshot(pg, names["badhistory"]) == invalid_before, "QUARANTINE_FAILURE_WAS_NOT_ATOMIC")
        require(snapshot(pg, names["dst"]) == after, "FAILURE_CHANGED_SUCCESSFUL_TARGET")
        checks.append("invalid_event_history_rolls_back_entire_quarantine")
    report = {"schemaVersion": 1, "status": "passed", "checksPassed": len(checks), "checks": checks,
        "transport": args.transport, "postgresMajor": 16, "archiveSha256": backed_up["archiveSha256"],
        "pendingUploadsRemoved": restored["pendingUploadsRemoved"],
        "documentGrantsRevoked": restored["documentGrantsRevoked"],
        "syntheticDataOnly": True, "applicationStarted": False, "modelCallsMadeByTool": 0,
        "replayVerification": "The recovered database contains no queued/running recommendations or translations and no pending quotes. This drill did not start an application worker.",
        "fixtureSchemaSetup": "Real migration SQL applied directly with synthetic Flyway history; Flyway engine and application HTTP behavior require separate acceptance tests.",
        "databasesCreated": 4, "databasesAutomaticallyDropped": 0,
        "retainedInspection": "inspection.json contains generated test database names, no credentials."}
    require(not any(secret in json.dumps(report) for secret in state["secrets"]), "PRIVATE_VALUE_IN_REPORT")
    return report


def diagnostics(facts):
    return {key: facts[key] for key in ("stage", "tool", "exitCode") if key in facts}


def main(argv=None):
    parser = backup.SafeParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="New private drill directory; parent must exist")
    parser.add_argument("--transport", choices=("native", "compose"), default="native")
    parser.add_argument("--pg-bin", type=Path)
    parser.add_argument("--timeout-seconds", type=int, default=300)
    report_path = None
    try:
        args = parser.parse_args(argv)
        if not 1 <= args.timeout_seconds <= 3600 or (args.transport == "compose" and args.pg_bin is not None):
            backup.fail("INVALID_ARGUMENTS", "Use native --pg-bin only and a 1–3600 second database command deadline.")
        # Never write a failure report into an existing or untrusted directory.
        args.output.mkdir(mode=0o700, parents=False, exist_ok=False)
        backup.private_directory(args.output)
        report_path = args.output / "report.json"
        report = drill(args)
        exit_code = 0
    except backup.BackupError as error:
        report = {"status": "failed", "error": {"code": error.code, "message": error.message}, **diagnostics(error.facts)}
        exit_code = 2
    except (OSError, ValueError, KeyError, TypeError):
        report = {"status": "failed", "error": {"code": "DRILL_FAILED",
                  "message": "The isolated drill did not complete; private artifacts and newly created databases are retained."}}
        exit_code = 2
    except KeyboardInterrupt:
        report = {"status": "interrupted", "error": {"code": "USER_INTERRUPTED",
                  "message": "Inspect retained drill artifacts and generated test databases before retrying."}}
        exit_code = 130
    if exit_code:
        report.update(schemaVersion=1, automaticCleanup=False)
    if report_path is not None:
        report["transport"] = args.transport
        try:
            private_json(report_path, report)
        except (backup.BackupError, OSError):
            if not exit_code:
                report = {"schemaVersion": 1, "status": "failed", "automaticCleanup": False,
                          "error": {"code": "REPORT_UNAVAILABLE", "message": "The drill report could not be written."}}
                exit_code = 2
            report["reportWritten"] = False
    print(json.dumps(report, ensure_ascii=False))
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
