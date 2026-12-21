"""Guard and failure tests; actual restored row semantics live in backup_restore_smoke.py."""
from contextlib import redirect_stderr, redirect_stdout
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import database_backup as db
import backup_restore_smoke as smoke


def schema():
    return {"serverVersionNum": 160015, "tablesPresent": [True] * len(db.REQUIRED_TABLES),
            "migrations": [{"installed_rank": index, "version": row["version"], "script": row["script"],
                            "checksum": None, "success": True} for index, row in enumerate(db.local_migrations(), 1)]}


class FakePostgres:
    def __init__(self, *, exists=False, restore_error=False):
        self.exists, self.restore_error, self.operations = exists, restore_error, []
        self.quarantine = {"sessionsRevoked": 1, "activeRunsInterrupted": 2, "claimsCleared": 2,
                           "documentGrantsRevoked": 3, "pendingUploadsRemoved": 1}

    def check_tools(self):
        self.operations.append(("tools",))

    def query(self, database, sql, *, stage):
        self.operations.append(("query", database, sql))
        if sql.startswith("SELECT EXISTS"):
            return b"t\n" if self.exists else b"f\n"
        if sql.startswith("CREATE DATABASE") or sql.startswith("REVOKE"):
            return b""
        if sql == db.QUARANTINE_SQL:
            return json.dumps(self.quarantine).encode()
        return json.dumps(schema()).encode()

    def run(self, tool, arguments, **kwargs):
        self.operations.append((tool, arguments))
        if tool == "pg_dump":
            kwargs["output_file"].write(b"PGDMPsynthetic-unit-fixture-not-a-restorable-database")
        if tool == "pg_restore" and self.restore_error:
            raise db.BackupError("PG_COMMAND_FAILED", "Synthetic transport failure", exitCode=1)
        return b""


class DatabaseBackupTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.parent = Path(self.temporary.name)
        self.output = self.parent / "backup"

    def tearDown(self):
        self.temporary.cleanup()

    def saved(self):
        result = db.backup(FakePostgres(), "loreatlas_fixture", self.output)
        self.assertEqual(result["status"], "backed_up")
        return self.output

    def expect_code(self, code, function, *args):
        with self.assertRaises(db.BackupError) as observed:
            function(*args)
        self.assertEqual(observed.exception.code, code)
        return observed.exception

    def test_database_names_cannot_be_uris_or_sql(self):
        for value in ["postgresql://user:password@host/db", "db;drop_database", "db'", "_db", "UPPER", "a" * 64]:
            self.expect_code("INVALID_DATABASE_NAME", db.database_name, value)
        self.assertEqual(db.database_name("recovery_20261026"), "recovery_20261026")

    def test_backup_is_private_and_independently_hash_verified(self):
        target = self.saved()
        self.assertEqual(target.stat().st_mode & 0o777, 0o700)
        for name in [db.DUMP_NAME, db.MANIFEST_NAME]:
            self.assertEqual((target / name).stat().st_mode & 0o777, 0o600)
        manifest, report = db.verify(target)
        self.assertEqual(report["status"], "verified")
        self.assertTrue(report["compatibleWithCheckout"])
        self.assertIn("separate pre-dump query", manifest["observationScope"])
        self.assertNotIn("sourceDatabase", manifest)

    def test_existing_output_is_never_overwritten(self):
        target = self.saved()
        before = (target / db.DUMP_NAME).read_bytes()
        self.expect_code("OUTPUT_EXISTS_OR_UNAVAILABLE", db.backup, FakePostgres(), "fixture", target)
        self.assertEqual((target / db.DUMP_NAME).read_bytes(), before)

    def test_private_permissions_required(self):
        target = self.saved()
        (target / db.DUMP_NAME).chmod(0o644)
        self.expect_code("UNSAFE_BACKUP_PERMISSIONS", db.verify, target)
        (target / db.DUMP_NAME).chmod(0o600)
        target.chmod(0o755)
        self.expect_code("UNSAFE_BACKUP_PERMISSIONS", db.verify, target)

    def test_symlink_manifest_and_directory_are_rejected(self):
        target = self.saved()
        alias = self.parent / "alias"
        alias.symlink_to(target, target_is_directory=True)
        self.expect_code("UNSAFE_BACKUP_PERMISSIONS", db.verify, alias)
        original = target / "original.json"
        (target / db.MANIFEST_NAME).rename(original)
        (target / db.MANIFEST_NAME).symlink_to(original)
        self.expect_code("BACKUP_UNAVAILABLE", db.verify, target)

    def test_tampered_archive_is_refused_before_database_access(self):
        target = self.saved()
        with (target / db.DUMP_NAME).open("ab") as handle:
            handle.write(b"tampered")
        pg = FakePostgres()
        self.expect_code("ARCHIVE_MISMATCH", db.restore_to_new, pg, target, "new_recovery")
        self.assertEqual(pg.operations, [])

    def test_missing_custom_format_is_not_a_verified_backup(self):
        target = self.saved()
        (target / db.DUMP_NAME).write_bytes(b"plain SQL must not be accepted")
        self.expect_code("INVALID_DUMP_FORMAT", db.verify, target)

    def test_duplicate_metadata_keys_and_boolean_schema_version_rejected(self):
        self.expect_code("INVALID_METADATA", db.strict_json, '{"archive":1,"archive":2}')
        target = self.saved()
        path = target / db.MANIFEST_NAME
        metadata = json.loads(path.read_text())
        metadata["schemaVersion"] = True
        path.write_text(json.dumps(metadata))
        self.expect_code("INVALID_METADATA", db.verify, target)

    def test_manifest_size_limit(self):
        target = self.saved()
        (target / db.MANIFEST_NAME).write_bytes(b" " * (db.MAX_MANIFEST_BYTES + 1))
        self.expect_code("INVALID_METADATA", db.verify, target)

    def test_deep_json_is_sanitized_in_parser_and_verify_cli(self):
        nested = "[" * 10_000 + "0" + "]" * 10_000
        self.assertLess(len(nested.encode()), db.MAX_MANIFEST_BYTES)
        self.expect_code("INVALID_METADATA", db.strict_json, nested)
        target = self.saved()
        (target / db.MANIFEST_NAME).write_text(nested)
        output, diagnostics = io.StringIO(), io.StringIO()
        with redirect_stdout(output), redirect_stderr(diagnostics):
            status = db.main(["verify", "--backup", str(target)])
        self.assertEqual(status, 2)
        self.assertEqual(json.loads(output.getvalue())["error"]["code"], "INVALID_METADATA")
        self.assertEqual(diagnostics.getvalue(), "")

    def test_incompatible_migration_checkout_refuses_restore_before_db_access(self):
        target = self.saved()
        path = target / db.MANIFEST_NAME
        metadata = json.loads(path.read_text())
        metadata["migrationFiles"][0]["sha256"] = "f" * 64
        path.write_text(json.dumps(metadata))
        self.assertFalse(db.verify(target)[1]["compatibleWithCheckout"])
        pg = FakePostgres()
        self.expect_code("INCOMPATIBLE_CHECKOUT", db.restore_to_new, pg, target, "new_recovery")
        self.assertEqual(pg.operations, [])

    def test_existing_target_is_not_modified(self):
        pg = FakePostgres(exists=True)
        error = self.expect_code("TARGET_ALREADY_EXISTS", db.restore_to_new, pg, self.saved(), "existing_recovery")
        self.assertFalse(error.facts["targetCreated"])
        self.assertEqual(len([x for x in pg.operations if x[0] == "query"]), 1)
        self.assertFalse(any(x[0] == "pg_restore" for x in pg.operations))

    def test_shared_and_maintenance_databases_are_not_restore_targets(self):
        for target in ["postgres", "template0", "template1", "loreatlas_test", "loreatlas_e2e"]:
            pg = FakePostgres()
            self.expect_code("PROTECTED_DATABASE", db.restore_to_new, pg, self.output, target)
            self.assertEqual(pg.operations, [])

    def test_failed_restore_retains_only_new_target_and_never_drops(self):
        pg = FakePostgres(restore_error=True)
        error = self.expect_code("PG_COMMAND_FAILED", db.restore_to_new, pg, self.saved(), "new_recovery")
        self.assertTrue(error.facts["targetCreated"] and error.facts["targetRetained"])
        self.assertFalse(error.facts["automaticDropAttempted"])
        self.assertFalse(any("DROP" in str(x) for x in pg.operations))
        self.assertFalse(any(x[0] == "query" and x[2] == db.QUARANTINE_SQL for x in pg.operations))

    def test_success_requires_schema_verification_and_quarantine(self):
        pg = FakePostgres()
        result = db.restore_to_new(pg, self.saved(), "new_recovery")
        self.assertEqual(result["status"], "restored")
        self.assertEqual(result["activeRunsInterrupted"], 2)
        self.assertEqual(result["documentGrantsRevoked"], 3)
        self.assertEqual(result["pendingUploadsRemoved"], 1)
        self.assertEqual([x[1] for x in pg.operations if x[0] == "query" and x[2] == db.QUARANTINE_SQL],
                         ["new_recovery"])
        self.assertFalse(result["applicationStarted"] or result["automaticReplayEnabled"])

    def test_document_tables_are_required_before_backup_or_quarantine(self):
        for table in (
                   "usage_ledger", "translation_quotes", "translation_jobs",
                   "translation_segments", "translation_events", "translation_attempts",
                   "translation_cache", "translation_alignments", "translation_revisions",
                   "translation_reviews", "glossary_imports",
                      "glossary_versions", "document_purges", "reading_states", "reading_mutations", "document_revisions", "document_grants", "document_grant_uses",
                      "document_uploads", "document_upload_parts"):
            with self.subTest(table=table):
                self.assertIn(table, db.REQUIRED_TABLES)
                missing = schema()
                missing["tablesPresent"][db.REQUIRED_TABLES.index(table)] = False
                pg = FakePostgres()
                with patch.object(pg, "query", return_value=json.dumps(missing).encode()):
                    self.expect_code("UNSUPPORTED_SCHEMA", db.schema_observation, pg, "fixture")

    def test_missing_or_invalid_grant_count_cannot_report_a_clean_restore(self):
        target = self.saved()
        for value in (None, -1, True, "2"):
            with self.subTest(value=value):
                pg = FakePostgres()
                if value is None:
                    del pg.quarantine["documentGrantsRevoked"]
                else:
                    pg.quarantine["documentGrantsRevoked"] = value
                error = self.expect_code("INVALID_RECOVERY_REPORT", db.restore_to_new, pg, target, "new_recovery")
                self.assertTrue(error.facts["targetRetained"])
                self.assertFalse(error.facts["applicationStarted"])

    def test_restore_deletes_only_pending_documents_and_their_parts(self):
        published, pending = {"id": "published", "revision_id": "rev"}, {"id": "pending", "revision_id": None}
        part, staging = {"upload_id": "published"}, {"upload_id": "pending"}
        before = {"document_uploads": [published, pending], "document_upload_parts": [part, staging],
                  "document_grants": [], "account_sessions": [], "recommendation_runs": [], "recommendation_run_events": []}
        after = {**before, "document_uploads": [published], "document_upload_parts": [part]}
        smoke.assert_recovered(before, after)
        for bad in (before, {**after, "document_upload_parts": []}, {**after, "document_upload_parts": [part, staging]}):
            self.expect_code("RESTORED_UPLOADS_INCORRECT", smoke.assert_recovered, before, bad)

    def test_drill_detects_revived_grants_or_changed_revocation_history(self):
        live = {"id": "live", "revoked_at": None, "scope": "PUBLIC"}
        revoked = {"id": "past", "revoked_at": "2025-04-12", "scope": "ACCOUNT"}
        before = {"document_uploads": [], "document_upload_parts": [], "document_grants": [live, revoked], "account_sessions": [],
                  "recommendation_runs": [], "recommendation_run_events": []}
        quarantined = {**live, "revoked_at": "2026-01-20"}
        def restored(*rows):
            return {**before, "document_grants": list(rows)}
        smoke.assert_recovered(before, restored(revoked, quarantined))
        self.expect_code("RESTORED_GRANT_SURVIVED", smoke.assert_recovered, before, restored(live, revoked))
        for rows in ((quarantined, {**revoked, "revoked_at": "2026-01-20"}),
                     ({**quarantined, "scope": "OWNER"}, revoked), (quarantined,)):
            self.expect_code("GRANT_HISTORY_CHANGED", smoke.assert_recovered, before, restored(*rows))

    def test_password_is_replaced_with_temporary_private_passfile(self):
        with patch.dict(os.environ, {"PGPASSWORD": "unit:pass\\word", "LOREATLAS_ADMIN_TOKEN": "unit-admin"}):
            with db.connection_environment("native") as env:
                self.assertNotIn("PGPASSWORD", env)
                self.assertNotIn("LOREATLAS_ADMIN_TOKEN", env)
                path = Path(env["PGPASSFILE"])
                self.assertEqual(path.stat().st_mode & 0o777, 0o600)
                self.assertTrue(path.read_text() == "*:*:*:*:unit\\:pass\\\\word\n")
            self.assertFalse(path.exists())

    def test_password_newline_rejected_without_disclosing_value(self):
        with patch.dict(os.environ, {"PGPASSWORD": "sensitive\nvalue"}):
            with self.assertRaises(db.BackupError) as observed:
                with db.connection_environment("native"):
                    self.fail("Expected rejection")
            self.assertNotIn("sensitive", observed.exception.message)

    def test_compose_uses_fixed_service_and_structured_arguments(self):
        with patch("database_backup.shutil.which", return_value="/usr/bin/docker"):
            command = db.Postgres("compose").command("pg_dump", ["--format=custom", "--dbname=fixture"])
        self.assertIn("db", command)
        self.assertIn("--username=loreatlas", command)
        self.assertNotIn("sh", command)
        self.assertNotIn("-c", command)

    def test_compose_probes_versions_before_any_connection_options(self):
        pg = db.Postgres("compose")
        with patch("database_backup.shutil.which", return_value="/usr/bin/docker"):
            for tool in ("psql", "pg_dump", "pg_restore"):
                command = pg.command(tool, ["--version"])
                self.assertEqual(command[-5:], ["exec", "-T", "db", tool, "--version"])
                connected = pg.command(tool, ["--dbname=fixture"])
                self.assertEqual(connected[-3:], [tool, "--username=loreatlas", "--dbname=fixture"])

    def test_drill_preserves_sanitized_failure_and_refuses_existing_output(self):
        def fail_probe(command, **kwargs):
            if "pg_dump" in command:
                kwargs["stderr"].write(b"private-stderr")
                return subprocess.CompletedProcess(command, 1, stdout=b"private-stdout")
            return subprocess.CompletedProcess(command, 0, stdout=b"psql (PostgreSQL) 16.16\n")

        output, diagnostics = io.StringIO(), io.StringIO()
        arguments = ["--transport", "compose", "--output", str(self.output)]
        with patch("database_backup.shutil.which", return_value="/usr/bin/docker"), \
                patch("database_backup.subprocess.run", side_effect=fail_probe), \
                redirect_stdout(output), redirect_stderr(diagnostics):
            self.assertEqual(smoke.main(arguments), 2)
        path = self.output / "report.json"
        report = json.loads(path.read_text())
        self.assertEqual(report, json.loads(output.getvalue()))
        self.assertEqual(path.stat().st_mode & 0o777, 0o600)
        self.assertEqual(report["status"], "failed")
        self.assertEqual(report["transport"], "compose")
        self.assertFalse(report["automaticCleanup"])
        self.assertEqual(report["error"]["code"], "PG_COMMAND_FAILED")
        self.assertEqual((report["stage"], report["tool"], report["exitCode"]), ("check_tools", "pg_dump", 1))
        self.assertNotIn("private-", output.getvalue())
        self.assertNotIn("loreatlas_drill_", path.read_text())
        self.assertEqual(diagnostics.getvalue(), "")
        with redirect_stdout(io.StringIO()):
            self.assertEqual(smoke.main(arguments), 2)
        self.assertEqual(report, json.loads(path.read_text()))

    def test_nested_cli_failure_keeps_only_safe_command_diagnostics(self):
        with patch.object(db.Postgres, "check_tools", side_effect=db.BackupError(
                "PG_COMMAND_FAILED", "sensitive message", stage="check_tools",
                tool="pg_restore", exitCode=1, extra="private details")):
            error = self.expect_code("PG_COMMAND_FAILED", smoke.invoke,
                                     ["restore-to-new", "--backup", str(self.saved()), "--database", "fixture"], "restored")
        self.assertEqual(error.facts, {"stage": "check_tools", "tool": "pg_restore", "exitCode": 1})
        self.assertNotIn("sensitive", error.message)

    def test_tool_timeout_and_diagnostics_are_sanitized(self):
        pg = db.Postgres()
        with patch.object(pg, "command", return_value=["synthetic"]):
            with patch("database_backup.subprocess.run", side_effect=subprocess.TimeoutExpired(["secret-command"], 1)):
                self.expect_code("PG_COMMAND_TIMEOUT", pg.run, "psql", [])
            def failed(*_args, **kwargs):
                kwargs["stderr"].write(b"private password and query must not be returned")
                return subprocess.CompletedProcess([], 1, stdout=b"")
            with patch("database_backup.subprocess.run", side_effect=failed):
                error = self.expect_code("PG_COMMAND_FAILED", pg.run, "psql", [])
                self.assertNotIn("private password", error.message)
            def warned(*_args, **kwargs):
                kwargs["stderr"].write(b"synthetic diagnostic")
                return subprocess.CompletedProcess([], 0, stdout=b"")
            with patch("database_backup.subprocess.run", side_effect=warned):
                self.expect_code("PG_DIAGNOSTIC_OUTPUT", pg.run, "pg_dump", [])

    def test_failed_dump_does_not_leave_a_valid_manifest(self):
        pg = FakePostgres()
        with patch.object(pg, "run", side_effect=db.BackupError("PG_COMMAND_FAILED", "Synthetic")):
            self.expect_code("PG_COMMAND_FAILED", db.backup, pg, "fixture", self.output)
        self.assertFalse((self.output / db.MANIFEST_NAME).exists())
        self.assertEqual(self.output.stat().st_mode & 0o777, 0o700)

    def test_argument_errors_never_echo_credential_arguments(self):
        output = io.StringIO()
        with redirect_stdout(output):
            status = db.main(["backup", "--database", "fixture", "--output", str(self.output), "--password", "must-not-be-printed"])
        self.assertEqual(status, 2)
        self.assertNotIn("must-not-be-printed", output.getvalue())
        self.assertEqual(json.loads(output.getvalue())["error"]["code"], "INVALID_ARGUMENTS")


if __name__ == "__main__":
    unittest.main()
