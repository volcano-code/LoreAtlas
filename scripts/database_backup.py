#!/usr/bin/env python3
"""Private PostgreSQL backups and explicit, quarantined restoration to a new DB.

No application is started, no existing database is overwritten or dropped, and
no raw subprocess stderr or credential is returned in the machine-readable report.
"""
from __future__ import annotations

import argparse
from contextlib import contextmanager
import datetime as dt
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
from typing import BinaryIO

ROOT = Path(__file__).resolve().parents[1]
MIGRATIONS = ROOT / "apps/api/src/main/resources/db/migration"
DATABASE_NAME = re.compile(r"[a-z][a-z0-9_]{0,62}\Z")
MAX_MANIFEST_BYTES = 128 * 1024
MAX_QUERY_BYTES = 128 * 1024
DUMP_NAME = "database.dump"
MANIFEST_NAME = "manifest.json"
REQUIRED_TABLES = ("accounts", "account_sessions", "bookshelf_items", "reading_plans",
                   "recommendation_runs", "recommendation_run_events", "recommendation_dispatch_lock",
                   "document_revisions", "document_grants", "document_grant_uses",
                   "document_uploads", "document_upload_parts", "reading_states", "reading_mutations", "document_purges",
                   "glossary_versions",
                   "usage_ledger", "translation_quotes", "translation_jobs",
                   "translation_segments", "translation_events", "translation_attempts",
                   "translation_cache", "translation_alignments", "translation_revisions",
                   "translation_reviews", "glossary_imports")


class BackupError(Exception):
    def __init__(self, code: str, message: str, **facts):
        super().__init__(message)
        self.code, self.message, self.facts = code, message, facts


def fail(code, message, **facts):
    raise BackupError(code, message, **facts)


def database_name(value: str) -> str:
    if not isinstance(value, str) or not DATABASE_NAME.fullmatch(value):
        fail("INVALID_DATABASE_NAME", "Use an explicit lowercase database name with letters, digits and underscores.")
    return value


def strict_json(data: bytes | str):
    def object_pairs(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError("Duplicate key")
            result[key] = value
        return result
    def constant(_):
        raise ValueError("Non-finite JSON value")
    try:
        return json.loads(data, object_pairs_hook=object_pairs, parse_constant=constant)
    except (ValueError, UnicodeError, TypeError, RecursionError):
        fail("INVALID_METADATA", "Metadata is not valid bounded JSON.")


def private_directory(path: Path):
    if os.name != "posix":
        fail("UNSUPPORTED_PLATFORM", "Use Linux, macOS or WSL with POSIX private file permissions.")
    try:
        info = path.lstat()
    except OSError:
        fail("BACKUP_UNAVAILABLE", "The backup directory is unavailable.")
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o700:
        fail("UNSAFE_BACKUP_PERMISSIONS", "The backup directory must be owned by this user with mode 0700 and must not be a symlink.")


def private_read(path: Path) -> BinaryIO:
    try:
        descriptor = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0))
    except OSError:
        fail("BACKUP_UNAVAILABLE", "A required backup file is unavailable or is a symlink.")
    info = os.fstat(descriptor)
    if not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o600:
        os.close(descriptor)
        fail("UNSAFE_BACKUP_PERMISSIONS", "Backup files must be regular files owned by this user with mode 0600.")
    return os.fdopen(descriptor, "rb")


def private_create(path: Path) -> BinaryIO:
    try:
        descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_NOFOLLOW", 0), 0o600)
    except OSError:
        fail("BACKUP_FILE_EXISTS", "A backup output file already exists or cannot be created.")
    os.fchmod(descriptor, 0o600)
    return os.fdopen(descriptor, "wb")


def hash_dump(handle: BinaryIO) -> tuple[str, int]:
    handle.seek(0)
    if handle.read(5) != b"PGDMP":
        fail("INVALID_DUMP_FORMAT", "The backup is not a PostgreSQL custom-format dump.")
    handle.seek(0)
    digest, length = hashlib.sha256(), 0
    while block := handle.read(1024 * 1024):
        digest.update(block)
        length += len(block)
    handle.seek(0)
    return digest.hexdigest(), length


def local_migrations():
    records = []
    for path in MIGRATIONS.glob("V*__*.sql"):
        match = re.fullmatch(r"V([0-9]+)__[A-Za-z0-9_]+\.sql", path.name)
        if not match:
            fail("UNSUPPORTED_MIGRATIONS", "This checkout contains an unsupported migration filename.")
        records.append({"version": match[1], "script": path.name,
                        "sha256": hashlib.sha256(path.read_bytes()).hexdigest()})
    records.sort(key=lambda item: int(item["version"]))
    if not records or len(records) > 100:
        fail("UNSUPPORTED_MIGRATIONS", "The checkout has no supported migration set.")
    return records


@contextmanager
def connection_environment(transport: str):
    if transport == "compose":
        # Compose resolves the project's existing .env. No secret is a CLI argument.
        yield dict(os.environ)
        return
    allowed = {"PATH", "HOME", "LANG", "LC_ALL", "LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "TMPDIR",
               "SSL_CERT_FILE", "SSL_CERT_DIR"}
    env = {key: value for key, value in os.environ.items() if key in allowed or key.startswith("PG")}
    for key in ("PGDATABASE", "PGOPTIONS", "PGPASSWORD"):
        env.pop(key, None)
    env.update(PGCONNECT_TIMEOUT="5", PGAPPNAME="loreatlas-backup")
    password = os.environ.get("PGPASSWORD")
    if password is None:
        yield env
        return
    if "\n" in password or "\r" in password or "\x00" in password:
        fail("INVALID_CREDENTIAL_CONFIGURATION", "The supplied password cannot be represented in a PostgreSQL password file.")
    with tempfile.TemporaryDirectory(prefix="loreatlas-backup-auth-") as directory:
        path = Path(directory) / "pgpass"
        escaped = password.replace("\\", "\\\\").replace(":", "\\:")
        with private_create(path) as target:
            target.write(("*:*:*:*:" + escaped + "\n").encode())
        env["PGPASSFILE"] = str(path)
        yield env


class Postgres:
    def __init__(self, transport="native", pg_bin: Path | None = None, timeout=300, env=None):
        self.transport, self.pg_bin, self.timeout = transport, pg_bin, timeout
        self.env = dict(os.environ) if env is None else env

    def command(self, tool: str, arguments: list[str]):
        if tool not in {"psql", "pg_dump", "pg_restore"}:
            fail("INVALID_TOOL", "Unsupported database operation.")
        if self.transport == "compose":
            docker = shutil.which("docker")
            if not docker:
                fail("TOOL_NOT_FOUND", "Docker with the Compose plugin is required for this transport.")
            # PG16 pg_dump and pg_restore require --version as their first
            # argument. Only operations that connect need the fixed DB role.
            role = [] if arguments == ["--version"] else ["--username=loreatlas"]
            return [docker, "compose", "--project-directory", str(ROOT), "-f", str(ROOT / "compose.yml"),
                    "exec", "-T", "db", tool, *role, *arguments]
        binary = str(self.pg_bin / tool) if self.pg_bin else shutil.which(tool)
        if not binary or not Path(binary).is_file():
            fail("TOOL_NOT_FOUND", "PostgreSQL 16 client tools are required; set --pg-bin or PATH.")
        return [binary, *arguments]

    def run(self, tool, arguments, *, stage="command", input_bytes=None, input_file=None, output_file=None):
        # Callers supply fixed stage names, never database names, SQL or paths.
        facts = {"stage": stage, "tool": tool}
        try:
            command = self.command(tool, arguments)
        except BackupError as error:
            if error.code == "TOOL_NOT_FOUND":
                error.facts.update(facts)
            raise
        kwargs = {"env": self.env, "cwd": ROOT,
                  "stdout": output_file if output_file is not None else subprocess.PIPE,
                  "timeout": self.timeout, "check": False}
        if input_file is not None:
            kwargs["stdin"] = input_file
        else:
            kwargs["input"] = input_bytes
        # Keep diagnostics in an unnamed private temporary file, never in the
        # JSON report or a distributable log. Even successful tools with warnings
        # do not qualify as a clean backup/restore.
        with tempfile.TemporaryFile(mode="w+b") as diagnostics:
            try:
                result = subprocess.run(command, stderr=diagnostics, **kwargs)
            except subprocess.TimeoutExpired:
                fail("PG_COMMAND_TIMEOUT", "A database operation exceeded its deadline; no automatic cleanup is attempted.", **facts)
            except OSError:
                fail("PG_COMMAND_UNAVAILABLE", "The selected database transport could not be started.", **facts)
            diagnostics.seek(0)
            warned = bool(diagnostics.read(1))
        if result.returncode:
            fail("PG_COMMAND_FAILED", "A database operation failed; check connection, privileges and the selected transport without sharing credentials.",
                 exitCode=result.returncode, **facts)
        if warned:
            fail("PG_DIAGNOSTIC_OUTPUT", "The database tool emitted a diagnostic; this operation is not reported as a clean backup or restore.",
                 exitCode=result.returncode, **facts)
        output = result.stdout or b""
        if len(output) > MAX_QUERY_BYTES:
            fail("PG_OUTPUT_TOO_LARGE", "Database metadata exceeded its output bound.", **facts)
        return output

    def query(self, database: str, sql: str, *, stage="query"):
        return self.run("psql", ["--no-psqlrc", "--no-password", "--quiet", "--tuples-only", "--no-align",
                                  "--set=ON_ERROR_STOP=1", "--dbname=" + database_name(database)],
                        stage=stage, input_bytes=sql.encode())

    def check_tools(self):
        for tool in ("psql", "pg_dump", "pg_restore"):
            version = self.run(tool, ["--version"], stage="check_tools").decode("ascii", errors="replace")
            if not re.search(r"\(PostgreSQL\) 16(?:\.|\s|$)", version):
                fail("UNSUPPORTED_POSTGRES_VERSION", "This release supports PostgreSQL 16 clients and server.",
                     stage="check_tools", tool=tool)


def schema_observation(pg: Postgres, database: str):
    tables = ",".join("to_regclass('public." + name + "') IS NOT NULL" for name in REQUIRED_TABLES)
    sql = """SELECT json_build_object(
      'serverVersionNum',current_setting('server_version_num')::integer,
      'tablesPresent', ARRAY[%s],
      'migrations',(SELECT json_agg(row_to_json(m) ORDER BY m.installed_rank) FROM
        (SELECT installed_rank,version,script,checksum,success FROM public.flyway_schema_history
         ORDER BY installed_rank LIMIT 101) m));""" % tables
    observation = strict_json(pg.query(database, sql, stage="schema_observation"))
    if not isinstance(observation, dict) or type(observation.get("serverVersionNum")) is not int:
        fail("UNSUPPORTED_DATABASE", "Database version or schema metadata is invalid.")
    if not 160000 <= observation["serverVersionNum"] < 170000:
        fail("UNSUPPORTED_POSTGRES_VERSION", "This release supports PostgreSQL 16 clients and server.")
    if observation.get("tablesPresent") != [True] * len(REQUIRED_TABLES):
        fail("UNSUPPORTED_SCHEMA", "The required LoreAtlas application tables are missing.")
    expected = local_migrations()
    actual = observation.get("migrations")
    if not isinstance(actual, list) or len(actual) != len(expected):
        fail("UNSUPPORTED_SCHEMA", "Database migrations do not match this checkout's supported versions.")
    clean = []
    for row, required in zip(actual, expected):
        if not isinstance(row, dict) or row.get("success") is not True or any(row.get(key) != required[key] for key in ("version", "script")):
            fail("UNSUPPORTED_SCHEMA", "Database migrations are incomplete, failed or incompatible with this checkout.")
        checksum = row.get("checksum")
        if checksum is not None and type(checksum) is not int:
            fail("UNSUPPORTED_SCHEMA", "Migration checksum metadata is invalid.")
        clean.append({key: row[key] for key in ("version", "script", "checksum", "success")})
    return {"serverVersionNum": observation["serverVersionNum"], "migrations": clean}


def backup(pg: Postgres, database: str, output: Path):
    database_name(database)
    pg.check_tools()
    observed = schema_observation(pg, database)
    try:
        output.mkdir(mode=0o700, parents=False, exist_ok=False)
        output.chmod(0o700)
    except OSError:
        fail("OUTPUT_EXISTS_OR_UNAVAILABLE", "Choose a new backup directory under an existing writable parent; existing output is preserved.")
    private_directory(output)
    partial = output / (DUMP_NAME + ".partial")
    with private_create(partial) as target:
        pg.run("pg_dump", ["--no-password", "--format=custom", "--dbname=" + database], stage="dump", output_file=target)
        target.flush()
        os.fsync(target.fileno())
    with private_read(partial) as source:
        digest, size = hash_dump(source)
    final = output / DUMP_NAME
    partial.rename(final)
    manifest = {
        "schemaVersion": 1, "project": "LoreAtlas", "format": "postgresql-custom",
        "createdAt": dt.datetime.now(dt.UTC).isoformat(),
        "applicationVersion": json.loads((ROOT / "package.json").read_text())["version"],
        "archive": {"file": DUMP_NAME, "bytes": size, "sha256": digest},
        "migrationFiles": local_migrations(), "observedBeforeDump": observed,
        "observationScope": "Migration metadata is a separate pre-dump query; only pg_dump owns the consistent data snapshot. Restore rechecks the archived migration records.",
        "containsPrivateAccountData": True,
    }
    with private_create(output / MANIFEST_NAME) as target:
        target.write((json.dumps(manifest, ensure_ascii=False, indent=2, allow_nan=False) + "\n").encode())
        target.flush()
        os.fsync(target.fileno())
    return {"status": "backed_up", "archiveBytes": size, "archiveSha256": digest,
            "privatePermissions": True, "consistentSnapshotOwner": "pg_dump", "modelCallsMadeByTool": 0}


def verify(backup_dir: Path):
    private_directory(backup_dir)
    with private_read(backup_dir / MANIFEST_NAME) as source:
        raw = source.read(MAX_MANIFEST_BYTES + 1)
    if len(raw) > MAX_MANIFEST_BYTES:
        fail("INVALID_METADATA", "Backup metadata exceeds its size bound.")
    manifest = strict_json(raw)
    if not isinstance(manifest, dict) or type(manifest.get("schemaVersion")) is not int or manifest.get("schemaVersion") != 1 or manifest.get("project") != "LoreAtlas" or manifest.get("format") != "postgresql-custom":
        fail("INVALID_METADATA", "This is not a supported LoreAtlas backup manifest.")
    archive = manifest.get("archive")
    if (not isinstance(archive, dict) or archive.get("file") != DUMP_NAME
            or type(archive.get("bytes")) is not int or archive["bytes"] < 5
            or not isinstance(archive.get("sha256"), str) or not re.fullmatch(r"[0-9a-f]{64}", archive["sha256"])):
        fail("INVALID_METADATA", "The archive size, filename or digest is invalid.")
    with private_read(backup_dir / DUMP_NAME) as source:
        digest, size = hash_dump(source)
    if digest != archive["sha256"] or size != archive["bytes"]:
        fail("ARCHIVE_MISMATCH", "Archive bytes do not match the manifest; restore is refused.")
    compatible = manifest.get("migrationFiles") == local_migrations()
    return manifest, {"status": "verified", "archiveBytes": size, "archiveSha256": digest,
                      "privatePermissions": True, "compatibleWithCheckout": compatible,
                      "verificationScope": "Byte integrity and local migration-file compatibility; not source authenticity or successful restore."}


QUARANTINE_SQL = """
BEGIN;
SET LOCAL search_path=pg_catalog,pg_temp;
SET LOCAL lock_timeout='5s';
SET LOCAL statement_timeout='30s';
LOCK TABLE public.account_sessions,public.recommendation_runs,public.recommendation_run_events,
 public.document_grants,public.document_uploads,public.document_upload_parts,
 public.translation_quotes,public.translation_jobs,public.translation_attempts,
 public.translation_events IN ACCESS EXCLUSIVE MODE;
CREATE TEMP TABLE loreatlas_restore_active ON COMMIT DROP AS
 SELECT id FROM public.recommendation_runs WHERE status IN ('queued','running');
CREATE TEMP TABLE loreatlas_restore_counts ON COMMIT DROP AS SELECT
 (SELECT COUNT(*) FROM public.account_sessions) AS sessions,
 (SELECT COUNT(*) FROM public.document_grants WHERE revoked_at IS NULL) AS unrevoked,
 (SELECT COUNT(*) FROM public.document_uploads WHERE revision_id IS NULL) AS pending,
 (SELECT COUNT(*) FROM loreatlas_restore_active) AS active,
 (SELECT COUNT(*) FROM public.recommendation_runs WHERE worker_id IS NOT NULL OR claim_deadline IS NOT NULL) AS claims;
-- A backed-up grant may have been revoked on the source after the snapshot.
UPDATE public.document_grants SET revoked_at=CURRENT_TIMESTAMP WHERE revoked_at IS NULL;
-- Uncommitted uploads have no grant to revoke. Never restore a publishable draft.
DELETE FROM public.document_uploads WHERE revision_id IS NULL;
-- A quote may already have been spent after the snapshot. Never authorize another dispatch with it.
DELETE FROM public.translation_quotes;
-- A sent request can have completed on the source. Keep its ledger hold for receipt reconciliation.
UPDATE public.translation_attempts SET state='uncertain' WHERE state='sent';
UPDATE public.translation_jobs SET claim_id=NULL,lease_until=NULL WHERE claim_id IS NOT NULL OR lease_until IS NOT NULL;
WITH pending AS (
 SELECT DISTINCT job_id FROM public.translation_attempts WHERE state='uncertain'
), transitions AS (
 SELECT j.id,p.job_id IS NOT NULL AS unconfirmed
 FROM public.translation_jobs j LEFT JOIN pending p ON j.id=p.job_id
 WHERE j.status IN ('queued','running')
    OR (p.job_id IS NOT NULL AND j.status NOT IN ('cancelled','review_required'))
), changed AS (
 UPDATE public.translation_jobs j
 SET status=CASE WHEN t.unconfirmed THEN 'review_required' ELSE 'interrupted' END,
     reason=CASE WHEN t.unconfirmed THEN 'UNCONFIRMED' ELSE 'BACKUP_RESTORED' END,
     failed_ordinal=j.completed,version=j.version+1
 FROM transitions t WHERE t.id=j.id
 RETURNING j.id,j.version,j.status,j.completed
)
INSERT INTO public.translation_events(job_id,version,status,completed)
 SELECT id,version,status,completed FROM changed;
DO $$ BEGIN
 IF EXISTS (SELECT 1 FROM public.translation_quotes)
    OR EXISTS (SELECT 1 FROM public.translation_jobs
               WHERE status IN ('queued','running') OR claim_id IS NOT NULL OR lease_until IS NOT NULL)
    OR EXISTS (SELECT 1 FROM public.translation_attempts a JOIN public.translation_jobs j ON j.id=a.job_id
               WHERE a.state='sent' OR (a.state='uncertain' AND j.status NOT IN ('review_required','cancelled'))) THEN
   RAISE EXCEPTION 'Incomplete translation quarantine';
 END IF;
 IF EXISTS (SELECT 1 FROM public.document_uploads WHERE revision_id IS NULL)
    OR EXISTS (SELECT 1 FROM public.document_upload_parts p
               LEFT JOIN public.document_uploads u ON u.id=p.upload_id WHERE u.id IS NULL) THEN
   RAISE EXCEPTION 'Pending upload survived restore';
 END IF;
 IF EXISTS (SELECT 1 FROM public.document_grants WHERE revoked_at IS NULL) THEN
   RAISE EXCEPTION 'Restored document grant was not revoked';
 END IF;
 IF EXISTS (SELECT 1 FROM public.recommendation_runs r JOIN loreatlas_restore_active a ON a.id=r.id
   WHERE r.last_sequence>=40 OR r.last_sequence<1 OR
     r.last_sequence<>(SELECT COALESCE(MAX(e.sequence),0) FROM public.recommendation_run_events e WHERE e.run_id=r.id) OR
     r.last_sequence<>(SELECT COUNT(*) FROM public.recommendation_run_events e WHERE e.run_id=r.id) OR
     EXISTS(SELECT 1 FROM public.recommendation_run_events e WHERE e.run_id=r.id AND e.event_type='terminal')) THEN
   RAISE EXCEPTION 'Invalid restored active-run event history';
 END IF;
END $$;
DELETE FROM public.account_sessions;
UPDATE public.recommendation_runs r SET status='interrupted',finished_at=CURRENT_TIMESTAMP,
 result_json=NULL,error_code='RUN_INTERRUPTED',
 error_message='Restored from backup; this execution will not be replayed. Create a new run to retry.',
 last_sequence=last_sequence+1
 FROM loreatlas_restore_active a WHERE r.id=a.id;
INSERT INTO public.recommendation_run_events(run_id,sequence,event_type,data_json,created_at)
 SELECT r.id,r.last_sequence,'terminal',json_build_object('status','interrupted','error',
   json_build_object('code',r.error_code,'message',r.error_message))::text,r.finished_at
 FROM public.recommendation_runs r JOIN loreatlas_restore_active a ON a.id=r.id;
UPDATE public.recommendation_runs SET worker_id=NULL,claim_deadline=NULL
 WHERE worker_id IS NOT NULL OR claim_deadline IS NOT NULL;
SELECT json_build_object('sessionsRevoked',sessions,'activeRunsInterrupted',active,'claimsCleared',claims,
 'documentGrantsRevoked',unrevoked,'pendingUploadsRemoved',pending)
 FROM loreatlas_restore_counts;
COMMIT;
"""


def restore_to_new(pg: Postgres, backup_dir: Path, database: str):
    database_name(database)
    if database in {"postgres", "template0", "template1", "loreatlas_test", "loreatlas_e2e"}:
        fail("PROTECTED_DATABASE", "Choose a new explicitly named recovery database, not a maintenance or shared test database.")
    manifest, verified = verify(backup_dir)
    if not verified["compatibleWithCheckout"]:
        fail("INCOMPATIBLE_CHECKOUT", "Use the checkout whose migration files match this backup before attempting a recovery.")
    pg.check_tools()
    exists = pg.query("postgres", "SELECT EXISTS(SELECT 1 FROM pg_database WHERE datname='" + database + "');",
                      stage="check_target").strip()
    if exists == b"t":
        fail("TARGET_ALREADY_EXISTS", "The target database already exists; it has not been changed.", targetCreated=False)
    if exists != b"f":
        fail("INVALID_DATABASE_RESPONSE", "Could not establish whether the target database exists.")
    try:
        pg.query("postgres", 'CREATE DATABASE "' + database + '" TEMPLATE template0;', stage="create_target")
    except BackupError as error:
        fail(error.code, error.message, **error.facts, creationOutcome="unknown", automaticDropAttempted=False)
    try:
        pg.query("postgres", 'REVOKE CONNECT ON DATABASE "' + database + '" FROM PUBLIC;', stage="revoke_connect")
        with private_read(backup_dir / DUMP_NAME) as source:
            digest, size = hash_dump(source)
            if digest != manifest["archive"]["sha256"] or size != manifest["archive"]["bytes"]:
                fail("ARCHIVE_MISMATCH", "Archive changed before restore; the new target is retained for inspection.")
            pg.run("pg_restore", ["--no-password", "--no-owner", "--no-privileges", "--exit-on-error",
                                   "--single-transaction", "--dbname=" + database], stage="restore_archive", input_file=source)
        restored = schema_observation(pg, database)
        before = manifest.get("observedBeforeDump")
        if not isinstance(before, dict) or restored["migrations"] != before.get("migrations"):
            fail("RESTORED_SCHEMA_MISMATCH", "Archived migrations differ from the separately observed pre-dump state; do not start the application.")
        counts = strict_json(pg.query(database, QUARANTINE_SQL, stage="quarantine"))
        required = {"sessionsRevoked", "activeRunsInterrupted", "claimsCleared", "documentGrantsRevoked", "pendingUploadsRemoved"}
        if (not isinstance(counts, dict) or set(counts) != required
                or any(type(value) is not int or value < 0 for value in counts.values())):
            fail("INVALID_RECOVERY_REPORT", "Recovery could not verify its state-transition counters.")
        return {"status": "restored", "targetCreated": True, "applicationStarted": False,
                "oldSessionsRetained": False, "automaticReplayEnabled": False, **counts,
                "archiveSha256": verified["archiveSha256"], "modelCallsMadeByTool": 0,
                "databaseAccess": "PUBLIC CONNECT revoked; the creating owner retains access.",
                "nextStep": "Verify the new database with the application worker disabled, then explicitly switch deployment configuration."}
    except BackupError as error:
        raise BackupError(error.code, error.message, **error.facts,
                          targetCreated=True, targetRetained=True, applicationStarted=False,
                          automaticDropAttempted=False) from None
    except (OSError, ValueError, KeyError, TypeError):
        fail("RESTORE_FAILED", "Recovery did not finish; inspect the retained new target before retrying.",
             targetCreated=True, targetRetained=True, applicationStarted=False, automaticDropAttempted=False)


class SafeParser(argparse.ArgumentParser):
    def error(self, _message):
        fail("INVALID_ARGUMENTS", "Invalid command arguments; use --help. Credentials are accepted only through PostgreSQL environment/password-file configuration.")


def main(argv=None):
    parser = SafeParser(description=__doc__)
    subs = parser.add_subparsers(dest="command", required=True, parser_class=SafeParser)
    for action in ("backup", "verify", "restore-to-new"):
        sub = subs.add_parser(action)
        if action == "backup":
            sub.add_argument("--database", required=True)
            sub.add_argument("--output", type=Path, required=True)
        else:
            sub.add_argument("--backup", type=Path, required=True)
        if action != "verify":
            if action == "restore-to-new":
                sub.add_argument("--database", required=True)
            sub.add_argument("--transport", choices=("native", "compose"), default="native")
            sub.add_argument("--pg-bin", type=Path)
            sub.add_argument("--timeout-seconds", type=int, default=300)
    try:
        args = parser.parse_args(argv)
        if args.command == "verify":
            result = verify(args.backup)[1]
        else:
            if not 1 <= args.timeout_seconds <= 3600 or (args.transport == "compose" and args.pg_bin is not None):
                fail("INVALID_ARGUMENTS", "Use a 1–3600 second command deadline; --pg-bin only applies to the native transport.")
            with connection_environment(args.transport) as env:
                pg = Postgres(args.transport, args.pg_bin, args.timeout_seconds, env)
                result = backup(pg, args.database, args.output) if args.command == "backup" else restore_to_new(pg, args.backup, args.database)
        print(json.dumps({"schemaVersion": 1, **result}, ensure_ascii=False, allow_nan=False))
        return 0
    except BackupError as error:
        print(json.dumps({"schemaVersion": 1, "status": "failed", "error": {"code": error.code, "message": error.message}, **error.facts}, ensure_ascii=False))
        return 2
    except (OSError, ValueError, KeyError, TypeError):
        print(json.dumps({"schemaVersion": 1, "status": "failed", "error": {"code": "OPERATION_FAILED", "message": "A local file or metadata operation failed; no existing database is overwritten or automatically deleted."}}))
        return 2
    except KeyboardInterrupt:
        print(json.dumps({"schemaVersion": 1, "status": "interrupted", "error": {"code": "USER_INTERRUPTED", "message": "Inspect the explicitly named target before retrying; it is never automatically deleted."}}))
        return 130


if __name__ == "__main__":
    raise SystemExit(main())
