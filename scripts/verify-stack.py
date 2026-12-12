#!/usr/bin/env python3
"""Run the built three-service stack against an explicit, disposable PostgreSQL DB.

The database must already exist and be named loreatlas_e2e. This script never clears
tables. It adds isolated test accounts, proposals and audit rows. Review acceptance
temporarily modifies a work's aliases and restores its exact starting content.
Credentials remain in process memory; service logs are private and ignored by Git.
"""
from __future__ import annotations

import base64
import datetime as dt
import copy
import hashlib
import http.cookiejar
import json
import os
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

from contract_support import response_validator, validate_component

ROOT = Path(__file__).resolve().parents[1]
API = "http://127.0.0.1:18080"
AGENT = "http://127.0.0.1:18081"
WEB = "http://127.0.0.1:3000"


def health_response(base: str, path: str, service: str, expected: int = 200):
    """Validate the actual, bounded wire response without logging response bodies."""
    request = urllib.request.Request(base + path, headers={"Accept": "application/json"})
    try:
        response = urllib.request.urlopen(request, timeout=4)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        if response.status != expected or response.headers.get_content_type() != "application/json":
            raise RuntimeError("Health probe returned an unexpected HTTP status or media type")
        body = response.read(4097)
        if len(body) > 4096:
            raise RuntimeError("Health probe exceeded its response size bound")
        payload = json.loads(body)
        if next(response_validator(service, path, "get", str(expected)).iter_errors(payload), None):
            raise RuntimeError("Health response violated its committed OpenAPI schema")
        return payload


def terminate(process: subprocess.Popen | None):
    if process is None:
        return
    if process.poll() is None:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
    try:
        process.wait(timeout=12)
    except subprocess.TimeoutExpired:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait(timeout=5)


def run_check(command: list[str], env: dict[str, str], timeout: int, expected_exit: int = 0):
    process = subprocess.Popen(command, cwd=ROOT, env=env, start_new_session=True)
    try:
        status = process.wait(timeout=timeout)
        if status != expected_exit:
            raise subprocess.CalledProcessError(status, command)
    except subprocess.TimeoutExpired:
        raise RuntimeError("A verification command exceeded its deadline") from None
    finally:
        terminate(process)


class RunningService:
    def __init__(self, name: str, command: list[str], cwd: Path, env: dict[str, str]):
        self.name, self.command, self.cwd, self.env = name, command, cwd, env
        self.process: subprocess.Popen | None = None
        self.log = None

    def start(self):
        directory = ROOT / ".runtime/stack-verification"
        directory.mkdir(parents=True, exist_ok=True, mode=0o700)
        descriptor = os.open(directory / f"{self.name}.log", os.O_CREAT | os.O_WRONLY | os.O_APPEND, 0o600)
        self.log = os.fdopen(descriptor, "ab", buffering=0)
        self.process = subprocess.Popen(self.command, cwd=self.cwd, env=self.env,
                                        stdout=self.log, stderr=subprocess.STDOUT, start_new_session=True)

    def stop(self):
        try:
            terminate(self.process)
        finally:
            if self.log:
                self.log.close()
            self.process = None

    def crash(self):
        """Kill only the verification-owned process group; no shutdown hook runs."""
        if not self.process or self.process.poll() is not None:
            raise RuntimeError("Cannot inject a crash into a stopped verification service")
        os.killpg(self.process.pid, signal.SIGKILL)
        self.process.wait(timeout=5)
        if self.log:
            self.log.close()
        self.process = None

    def ready(self, url: str, timeout: int = 90):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if not self.process or self.process.poll() is not None:
                raise RuntimeError(f"{self.name} exited before readiness; inspect its private runtime log")
            try:
                with urllib.request.urlopen(url, timeout=2) as response:
                    if response.status == 200:
                        return
            except (urllib.error.URLError, TimeoutError, ConnectionError):
                pass
            time.sleep(0.25)
        raise RuntimeError(f"{self.name} did not become ready within {timeout} seconds")


class RestartProbe:
    """Keep the same opaque cookie only in memory across a real Java process restart."""
    def __init__(self, base=None):
        self.base = base or API
        self.cookies = http.cookiejar.CookieJar()
        self.client = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))
        self.csrf = None

    def call(self, path: str, method: str = "GET", body=None, expected=200, extra_headers=None):
        headers = {"Origin": WEB}
        headers.update(extra_headers or {})
        if self.csrf:
            headers["X-CSRF-Token"] = self.csrf
        if isinstance(body, bytes):
            headers["Content-Type"] = "application/octet-stream"
            headers["X-Part-SHA256"] = hashlib.sha256(body).hexdigest()
            data = body
        else:
            if body is not None:
                headers["Content-Type"] = "application/json"
            data = json.dumps(body).encode() if body is not None else None
        request = urllib.request.Request(self.base + path,
                    data=data,
                    headers=headers, method=method)
        try:
            response = self.client.open(request, timeout=20)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            if response.status != expected:
                raise RuntimeError(f"Persistence probe returned unexpected HTTP {response.status}")
            payload = response.read(2_000_001)
            if len(payload) > 2_000_000:
                raise RuntimeError("Persistence probe response exceeds its bound")
            if response.headers.get_content_type() == "application/octet-stream":
                if response.headers.get("X-Part-SHA256") != hashlib.sha256(payload).hexdigest():
                    raise RuntimeError("Restored part failed its integrity check")
                return payload
            return json.loads(payload) if payload else None

    def stage_document(self, data):
        row = self.call("/api/v1/imports", "POST", {"title": "合成重启样本", "consent": True, "format": "txt",
            "sha256": hashlib.sha256(data).hexdigest(), "byteLength": len(data)})
        validate_component("catalogue", "DocumentUpload", row)
        path = "/api/v1/imports/" + row["uploadId"]
        part = self.call(path + "/parts/0", "PUT", data)
        validate_component("catalogue", "DocumentUpload", part)
        self.call(path + "/parts/0", expected=404)
        return path

    def create(self):
        self.credentials = {
            "username": "restart_" + secrets.token_hex(8),
            "password": secrets.token_urlsafe(24), "displayName": "重启验证",
        }
        session = self.call("/api/v1/auth/register", "POST", self.credentials, expected=201)
        self.csrf = session["csrfToken"]
        self.user_id = session["user"]["id"]
        self.synthetic = b"synthetic document " + secrets.token_hex(12).encode()
        self.document_path = self.stage_document(self.synthetic)
        self.upload = self.call(self.document_path + "/complete", "POST")
        validate_component("catalogue", "DocumentUpload", self.upload)
        self.pending = self.stage_document(self.synthetic + b" pending")
        self.item = self.call("/api/v1/me/shelf/horus-rising", "PUT",
                              {"status": "read", "expectedVersion": 0})
        context = self.call("/api/v1/works/horus-rising/review-context")
        self.proposal = self.call("/api/v1/me/corrections", "POST", {
            "workId": context["workId"], "baseRevision": context["baseRevision"],
            "changes": {"aliases": [*context["values"]["aliases"], "RESTART_PROBE_" + secrets.token_hex(6)]},
            "reason": "仅用于专用验收库的重启持久性验证，随后驳回。",
            "evidence": [{"sourceId": context["sources"][0]["id"], "locator": "验收夹具",
                          "note": "验证已有来源快照能够随提案持久化，不作为实际书目修改依据。"}],
        }, expected=201, extra_headers={"Idempotency-Key": "restart-" + secrets.token_hex(12)})
        self.history = self.call("/api/v1/works/horus-rising/history?limit=50")
        if self.history["total"] == 0:
            raise RuntimeError("Review acceptance did not leave an approved audit record")
        preview = self.call("/api/v1/me/reading-plans/preview", "POST", {"routeId": "horus-opening"})
        created_plan = self.call("/api/v1/me/reading-plans", "POST", {
            "routeId": "horus-opening", "expectedRevision": preview["revision"]})["plan"]
        # Compare the persisted representation on both sides of the restart.
        # PostgreSQL rounds Java nanoseconds to microseconds on initial storage.
        self.reading_plan = self.call("/api/v1/me/reading-plans/" + created_plan["id"])
        created_run = self.call("/api/v1/me/recommendation-runs", "POST", {
            "query": "30K 荷鲁斯", "category": "30k", "strategy": "agent", "excludeRead": True,
        }, expected=202, extra_headers={"Idempotency-Key": "restart-run-" + secrets.token_hex(12)})
        deadline = time.monotonic() + 35
        while True:
            self.recommendation_run = self.call("/api/v1/me/recommendation-runs/" + created_run["run"]["id"])
            if self.recommendation_run["status"] in {"succeeded", "failed", "cancelled", "interrupted"}:
                break
            if time.monotonic() >= deadline:
                raise RuntimeError("Restart execution fixture did not finish before its deadline")
            time.sleep(0.1)
        if self.recommendation_run["status"] != "succeeded":
            raise RuntimeError("Restart execution fixture did not obtain a valid workflow result")
        self.run_events = self.call("/api/v1/me/recommendation-runs/" + self.recommendation_run["id"] + "/events")

    def verify(self, admin_token):
        session = self.call("/api/v1/auth/session")
        if not session["user"] or session["user"]["id"] != self.user_id or session["csrfToken"] != self.csrf:
            raise RuntimeError("The database session did not survive the API restart")
        if self.call(self.document_path + "/parts/0") != self.synthetic:
            raise RuntimeError("Published document did not survive restart")
        resumed = self.call(self.pending + "/complete", "POST")
        if not resumed["available"] or self.call(self.pending + "/parts/0") != self.synthetic + b" pending":
            raise RuntimeError("Pending upload did not resume after restart")
        shelf = self.call("/api/v1/me/shelf")
        if (shelf["total"] != 1 or shelf["items"][0]["work"]["id"] != "horus-rising"
                or shelf["items"][0]["status"] != "read"
                or shelf["items"][0]["version"] != self.item["version"]):
            raise RuntimeError("The bookshelf did not survive the API restart")
        proposal = self.call("/api/v1/me/corrections/" + self.proposal["id"])
        if proposal != self.proposal:
            raise RuntimeError("The proposal or its evidence snapshots changed across API restart")
        if self.call("/api/v1/works/horus-rising/history?limit=50") != self.history:
            raise RuntimeError("Approved public history did not survive the API restart")
        if self.call("/api/v1/me/reading-plans/" + self.reading_plan["id"]) != self.reading_plan:
            raise RuntimeError("Saved reading-plan metadata, evidence or progress changed across API restart")
        if self.call("/api/v1/me/recommendation-runs/" + self.recommendation_run["id"]) != self.recommendation_run:
            raise RuntimeError("Completed recommendation request, exclusions or result changed across restart")
        if self.call("/api/v1/me/recommendation-runs/" + self.recommendation_run["id"] + "/events") != self.run_events:
            raise RuntimeError("Committed recommendation events changed across restart")
        self.call("/api/v1/admin/corrections/" + self.proposal["id"] + "/review", "POST",
                  {"decision": "reject", "note": "重启持久性验收完成；此夹具不改变真实书目。"},
                  extra_headers={"X-Admin-Token": admin_token})
        self.call("/api/v1/auth/logout", "POST", expected=204)


class StartupQueueProbe:
    """A real queued job must survive API-first startup before Agent exists."""
    def __init__(self):
        self.owner = RestartProbe()

    def observe_without_agent(self):
        session = self.owner.call("/api/v1/auth/register", "POST", {
            "username": "startup_" + secrets.token_hex(8),
            "password": secrets.token_urlsafe(24), "displayName": "启动就绪验收",
        }, expected=201)
        self.owner.csrf = session["csrfToken"]
        self.run = self.owner.call(CrashRunProbe.BASE, "POST", {
            "query": "30K 荷鲁斯", "category": "30k", "strategy": "agent",
        }, expected=202, extra_headers={"Idempotency-Key": "startup-" + secrets.token_hex(12)})["run"]
        started = time.monotonic()
        observations = 0
        while True:
            run = self.owner.call(CrashRunProbe.BASE + "/" + self.run["id"])
            events = self.owner.call(CrashRunProbe.BASE + "/" + self.run["id"] + "/events")["items"]
            if (run["status"] != "queued" or run["startedAt"] is not None
                    or len(events) != 1 or events[0]["type"] != "accepted"):
                raise RuntimeError("A queued job was claimed before the Agent startup barrier passed")
            observations += 1
            if time.monotonic() - started >= 2.2:
                break
            time.sleep(0.3)
        ready = health_response(API, "/api/v1/health/ready", "catalogue")
        if ready["checks"]["agentStartup"] != "waiting":
            raise RuntimeError("API readiness incorrectly hid the pending Agent startup barrier")
        self.observation = {"agentAbsentObservedMs": round((time.monotonic() - started) * 1000, 3),
                            "queuedObservations": observations, "acceptedEventOnlyBeforeAgent": True}

    def verify_after_agent(self):
        deadline = time.monotonic() + 35
        while True:
            run = self.owner.call(CrashRunProbe.BASE + "/" + self.run["id"])
            if run["status"] not in {"queued", "running"}:
                break
            if time.monotonic() >= deadline:
                raise RuntimeError("The startup-queued job did not complete after Agent readiness")
            time.sleep(0.15)
        events = self.owner.call(CrashRunProbe.BASE + "/" + self.run["id"] + "/events")["items"]
        if (run["status"] != "succeeded" or len([e for e in events if e["type"] == "started"]) != 1
                or len([e for e in events if e["type"] == "terminal"]) != 1):
            raise RuntimeError("The startup-queued job did not complete exactly once")
        ready = health_response(API, "/api/v1/health/ready", "catalogue")
        if ready["checks"]["agentStartup"] != "passed":
            raise RuntimeError("Agent startup observation was not updated after a completed run")
        self.owner.call("/api/v1/auth/logout", "POST", expected=204)
        return {**self.observation, "oneStartAfterAgentReady": True, "oneSuccessfulTerminal": True}


class ApplicationRestoreProbe:
    """Restore an actual application backup into an isolated maintenance instance."""
    def __init__(self, fixture, env, java_command, python, document_key):
        self.document_key = document_key
        self.fixture, self.env, self.java_command, self.python = fixture, env, java_command, python
        self.restored = RestartProbe("http://127.0.0.1:18082")
        for cookie in fixture.cookies:
            self.restored.cookies.set_cookie(copy.copy(cookie))
        self.restored.csrf = fixture.csrf
        self.database = "loreatlas_restore_" + secrets.token_hex(8)
        parent = ROOT / ".runtime/backup-verification"
        parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.backup = parent / secrets.token_hex(12)
        parsed = urllib.parse.urlparse(env["DATABASE_URL"].removeprefix("jdbc:"))
        self.database_env = {**env, "PGHOST": parsed.hostname, "PGPORT": str(parsed.port or 5432),
                            "PGUSER": env.get("DATABASE_USER", "loreatlas"),
                            "PGPASSWORD": env.get("DATABASE_PASSWORD", "")}

    def command(self, *args):
        command = [str(self.python), "scripts/database_backup.py", *args]
        if args[0] != "verify" and self.env.get("LOREATLAS_PG_BIN"):
            command.extend(["--pg-bin", self.env["LOREATLAS_PG_BIN"]])
        result = subprocess.run(command, cwd=ROOT, env=self.database_env,
                                capture_output=True, timeout=330)
        if result.returncode or len(result.stdout) > 65536 or result.stderr:
            raise RuntimeError("Application backup/restore command failed; private diagnostics are not published")
        return json.loads(result.stdout)

    def snapshot(self):
        created = self.command("backup", "--database", "loreatlas_e2e", "--output", str(self.backup))
        verified = self.command("verify", "--backup", str(self.backup))
        if created["status"] != "backed_up" or verified["status"] != "verified":
            raise RuntimeError("The application snapshot did not pass archive verification")

    def restore_and_verify(self):
        ensure_port_free(18082)
        result = self.command("restore-to-new", "--backup", str(self.backup), "--database", self.database)
        if (result["status"] != "restored" or result["sessionsRevoked"] < 1
                or result["oldSessionsRetained"] or result["automaticReplayEnabled"]):
            raise RuntimeError("Application restore did not revoke backed-up sessions")
        database = self.env["DATABASE_URL"].rsplit("/", 1)[0] + "/" + self.database
        restored_env = {**self.env, "LOREATLAS_DOCUMENT_KEY": self.document_key, "PORT": "18082", "DATABASE_URL": database,
                        "SPRING_DATASOURCE_URL": database, "SPRING_FLYWAY_URL": database,
                        "LOREATLAS_RUN_WORKER_ENABLED": "false"}
        instance = RunningService("restored-api", self.java_command, ROOT / "apps/api", restored_env)
        try:
            instance.start()
            instance.ready(self.restored.base + "/api/v1/health/ready")
            ready = health_response(self.restored.base, "/api/v1/health/ready", "catalogue")
            if ready["checks"]["backgroundWorker"] != "disabled" or ready["checks"]["agentStartup"] != "disabled":
                raise RuntimeError("Restored API did not start in explicit maintenance mode")
            if self.restored.call("/api/v1/auth/session")["user"] is not None:
                raise RuntimeError("A restored session resurrected an old logged-out cookie")
            self.restored.call("/api/v1/me/shelf", expected=401)
            login = self.restored.call("/api/v1/auth/login", "POST",
                                       {key: self.fixture.credentials[key] for key in ("username", "password")})
            if login["user"]["id"] != self.fixture.user_id:
                raise RuntimeError("Restoration changed the original account identity")
            self.restored.csrf = login["csrfToken"]
            # The same key can still decrypt the title. The pre-restore
            # authorization cannot serve bytes or publish a stale draft.
            items = self.restored.call("/api/v1/imports")["items"]
            if (items != [{**self.fixture.upload, "available": False}] or result["pendingUploadsRemoved"] != 1):
                raise RuntimeError("Restored document quarantine differs from the frozen snapshot")
            self.restored.call(self.fixture.document_path + "/parts/0", expected=404)
            self.restored.call(self.fixture.pending + "/complete", "POST", expected=404)
            shelf = self.restored.call("/api/v1/me/shelf")
            if (shelf["total"] != 1 or shelf["items"][0]["status"] != "read"
                    or shelf["items"][0]["work"]["id"] != "horus-rising"
                    or shelf["items"][0]["version"] != self.fixture.item["version"]):
                raise RuntimeError("Restored account shelf differed from its backup")
            for path, expected in (
                ("/api/v1/me/reading-plans/" + self.fixture.reading_plan["id"], self.fixture.reading_plan),
                ("/api/v1/me/corrections/" + self.fixture.proposal["id"], self.fixture.proposal),
                ("/api/v1/works/horus-rising/history?limit=50", self.fixture.history),
                (CrashRunProbe.BASE + "/" + self.fixture.recommendation_run["id"], self.fixture.recommendation_run),
                (CrashRunProbe.BASE + "/" + self.fixture.recommendation_run["id"] + "/events", self.fixture.run_events),
            ):
                if self.restored.call(path) != expected:
                    raise RuntimeError("Restored application data differed from its frozen backup representation")
            self.restored.call("/api/v1/auth/logout", "POST", expected=204)
        finally:
            instance.stop()
        return {"archiveVerified": True, "newDatabaseOnly": True, "maintenanceWorkerDisabled": True,
                "sourceLogoutAfterBackup": True, "oldCookieRejectedByRestoredApi": True,
                "restoredDocumentReadBlocked": True, "restoredDraftRemoved": True,
                "sameAccountCanLoginAgain": True, "shelfAndPlanUnchanged": True,
                "proposalAndPublicHistoryUnchanged": True, "completedResultAndEventsUnchanged": True,
                "sessionsRevoked": result["sessionsRevoked"], "privateBackupExcludedFromRelease": True,
                "restoredBackgroundExecutionEnabled": False, "targetRetainedForInspection": True,
                "activeTaskRestoreTransitionCheckedHere": False}


class CrashRunProbe:
    """Use real services and a paused Agent to crash two claimed runs and one queue entry.

    No injected production endpoint or pretend provider is used. The paused
    verification-owned Agent is resumed in finally, even if an assertion fails.
    """
    BASE = "/api/v1/me/recommendation-runs"

    def __init__(self):
        self.owner = RestartProbe()
        self.queued_owner = RestartProbe()
        self.observer = RestartProbe()
        self.running = []
        self.stream_checks = {}

    @staticmethod
    def register(client):
        credentials = {
            "username": "crash_" + secrets.token_hex(8),
            "password": secrets.token_urlsafe(24), "displayName": "崩溃恢复验收"}
        session = client.call("/api/v1/auth/register", "POST", credentials, expected=201)
        client.csrf = session["csrfToken"]
        return {key: credentials[key] for key in ("username", "password")}

    def active_stream(self, client, run_id, *, via_proxy=False):
        request = urllib.request.Request((WEB if via_proxy else API) + self.BASE + "/" + run_id + "/stream", headers={"Accept": "text/event-stream"})
        response = client.client.open(request, timeout=2)
        if response.status != 200 or response.headers.get_content_type() != "text/event-stream":
            response.close()
            raise RuntimeError("Live SSE probe did not receive an event stream")
        size = 0
        try:
            while True:
                raw = response.readline(32_769)
                size += len(raw)
                if not raw or size > 32_768:
                    raise RuntimeError("Live SSE probe did not receive its first committed event")
                if raw.startswith(b"data:"):
                    event = json.loads(raw[5:])
                    if event.get("sequence") != 1 or event.get("type") != "accepted":
                        raise RuntimeError("Live SSE probe did not start at the expected committed cursor")
                    return response
        except BaseException:
            response.close()
            raise

    def verify_live_subscriptions(self):
        run_id = self.running[0]["id"]
        # Close a real active HTTP subscription; it must not cancel the durable job.
        self.active_stream(self.owner, run_id, via_proxy=True).close()
        if self.owner.call(self.BASE + "/" + run_id)["status"] != "running":
            raise RuntimeError("Disconnecting an active SSE subscription changed its job state")
        # A second session for the same owner is revoked while its SSE is open.
        # The original session remains valid so the job can still be inspected.
        with self.active_stream(self.observer, run_id) as response:
            started = time.monotonic()
            self.observer.call("/api/v1/auth/logout", "POST", expected=204)
            remainder = response.read(128 * 1024 + 1)
            if len(remainder) > 128 * 1024:
                raise RuntimeError("Revoked SSE exceeded the bounded event response")
            closed_ms = round((time.monotonic() - started) * 1000, 3)
        if self.owner.call(self.BASE + "/" + run_id)["status"] != "running":
            raise RuntimeError("Revoking a subscription session changed the durable job")
        self.stream_checks = {"nextProxyDeliversCommittedEventBeforeJobEnds": True,
            "activeDisconnectDoesNotCancel": True,
            "revokedOpenSubscriptionReachedEof": True,
            "revokedSubscriptionCloseObservedMs": closed_ms,
            "anotherValidOwnerSessionCanStillRead": True}

    def create(self, client):
        return client.call(self.BASE, "POST", {"query": "30K 荷鲁斯", "category": "30k", "strategy": "agent"},
            expected=202, extra_headers={"Idempotency-Key": "crash-" + secrets.token_hex(16)})["run"]

    def crash(self, api_service, agent_service):
        credentials = self.register(self.owner)
        self.register(self.queued_owner)
        session = self.observer.call("/api/v1/auth/login", "POST", credentials)
        self.observer.csrf = session["csrfToken"]
        del credentials
        if not agent_service.process or agent_service.process.poll() is not None:
            raise RuntimeError("Crash probe requires its running verification Agent")
        agent_group = agent_service.process.pid
        paused_at = time.monotonic()
        os.killpg(agent_group, signal.SIGSTOP)
        try:
            created = [self.create(self.owner), self.create(self.owner)]
            deadline = time.monotonic() + 8
            while time.monotonic() < deadline:
                self.running = [self.owner.call(self.BASE + "/" + item["id"]) for item in created]
                if all(item["status"] == "running" for item in self.running):
                    break
                if any(item["status"] not in {"queued", "running"} for item in self.running):
                    raise RuntimeError("Paused Agent executions became terminal before the injected API crash")
                time.sleep(0.1)
            else:
                raise RuntimeError("Two real Agent requests were not claimed within the crash setup deadline")
            self.verify_live_subscriptions()
            self.queued = self.create(self.queued_owner)
            if self.queued["status"] != "queued":
                raise RuntimeError("Global execution admission did not retain the third run in its queue")
            self.running = [self.owner.call(self.BASE + "/" + item["id"]) for item in self.running]
            if time.monotonic() - paused_at >= 10 or not all(item["status"] == "running" for item in self.running):
                raise RuntimeError("Crash fixture setup exceeded its window before the Agent HTTP timeout; no recovery conclusion is available")
            self.pre_crash_events = [self.owner.call(self.BASE + "/" + item["id"] + "/events")
                                     for item in self.running]
            api_service.crash()
        finally:
            # SIGTERM does not wake a stopped process; resume before normal cleanup.
            os.killpg(agent_group, signal.SIGCONT)

    def verify(self):
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            recovered = [self.owner.call(self.BASE + "/" + item["id"]) for item in self.running]
            queue_result = self.queued_owner.call(self.BASE + "/" + self.queued["id"])
            if all(item["status"] == "interrupted" for item in recovered) and queue_result["status"] == "succeeded":
                break
            if any(item["status"] in {"failed", "cancelled", "succeeded"} for item in recovered):
                raise RuntimeError("Crashed running work was silently retried or given the wrong terminal state")
            if queue_result["status"] in {"failed", "cancelled", "interrupted"}:
                raise RuntimeError("A queued durable job did not survive the process crash")
            time.sleep(0.2)
        else:
            raise RuntimeError("Crash recovery did not finish within the lease recovery deadline")
        for before, after, prior_events in zip(self.running, recovered, self.pre_crash_events):
            if (after["result"] is not None or after["error"]["code"] != "RUN_INTERRUPTED"
                    or any(after[key] != before[key] for key in
                           ("id", "query", "request", "effectiveExcludeWorkIds", "createdAt", "startedAt"))):
                raise RuntimeError("Interrupted run changed its frozen input or claimed a completed result")
            events = self.owner.call(self.BASE + "/" + after["id"] + "/events")["items"]
            if events[:len(prior_events["items"])] != prior_events["items"]:
                raise RuntimeError("Committed pre-crash progress was modified during recovery")
            terminal = [event for event in events if event["type"] == "terminal"]
            if len(terminal) != 1 or terminal[0]["data"]["status"] != "interrupted":
                raise RuntimeError("Crash recovery did not produce exactly one interrupted event")
        queue_events = self.queued_owner.call(self.BASE + "/" + queue_result["id"] + "/events")["items"]
        if len([event for event in queue_events if event["type"] == "started"]) != 1:
            raise RuntimeError("Recovered queued work was claimed more than once")
        for client in (self.owner, self.queued_owner):
            client.call("/api/v1/auth/logout", "POST", expected=204)
        return {"injection": "SIGSTOP owned Agent; SIGKILL owned Java; resume Agent; restart Java",
                "interruptedRunningRuns": len(recovered), "recoveredQueuedRuns": 1,
                "oneTerminalPerInterruptedRun": True, "preCrashEventsUnchanged": True,
                "liveSseChecks": self.stream_checks,
                "noAutomaticRetryOfRunningWork": True,
                "interruptedModelCallCount": None,
                "interruptedCostObservation": "unknown; no completed execution telemetry was available"}


def ensure_port_free(port: int):
    with socket.socket() as probe:
        probe.settimeout(0.5)
        if probe.connect_ex(("127.0.0.1", port)) == 0:
            raise RuntimeError(f"Port {port} is occupied; stop your own development service before verification")


def stack_port(name: str, default: int) -> int:
    value = os.environ.get(name, str(default))
    if not (value.isascii() and value.isdecimal() and len(value) <= 5 and 1024 <= int(value) <= 65535):
        raise RuntimeError(f"{name} must be an available unprivileged port")
    return int(value)


def check_web_proxies(standalone: Path):
    # Next embeds these destinations at build time. A stale build could send
    # account and administrator test traffic outside the isolated stack.
    try:
        manifest = json.loads((standalone / ".next/routes-manifest.json").read_text())
        rewrites = manifest["rewrites"]
        targets = [(rule["source"], rule["destination"]) for group in rewrites.values() for rule in group]
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        raise RuntimeError("Rebuild the production frontend to verify its proxy destinations") from None
    if targets != [("/api/v1/:path*", API + "/api/v1/:path*"), ("/agent/v1/:path*", AGENT + "/v1/:path*")]:
        raise RuntimeError(f"Rebuild apps/web with CATALOGUE_API_URL={API} and AGENT_API_URL={AGENT}")


def verify(report: dict, reports: Path) -> int:
    global API, WEB
    api_port = stack_port("LOREATLAS_STACK_API_PORT", 18080)
    web_port = stack_port("LOREATLAS_STACK_WEB_PORT", 3000)
    ports = (api_port, 18081, 18082, web_port)
    if len(set(ports)) != len(ports):
        raise RuntimeError("Stack verification requires distinct API, Agent, restore and web ports")
    API = f"http://127.0.0.1:{api_port}"
    WEB = f"http://127.0.0.1:{web_port}"
    report.update(apiPort=api_port, webPort=web_port)
    unsafe = {key for key in os.environ if key.startswith(("SPRING_", "CATALOGUE_", "ACCOUNT_"))}
    unsafe.update(key for key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS") if key in os.environ)
    if unsafe:
        raise RuntimeError("Unset inherited Spring/JVM overrides before the isolated stack verification")
    database = os.environ.get("DATABASE_URL", "")
    parsed = urllib.parse.urlparse(database.removeprefix("jdbc:"))
    if (not database.startswith("jdbc:postgresql://") or parsed.path != "/loreatlas_e2e"
            or not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment):
        raise RuntimeError("Set DATABASE_URL to a PostgreSQL JDBC URL with database loreatlas_e2e and no query options")
    for port in ports:
        ensure_port_free(port)
    version = json.loads((ROOT / "package.json").read_text())["version"]
    report["executionRelease"] = version
    jar = ROOT / f"apps/api/target/catalogue-api-{version}.jar"
    python = ROOT / "apps/agent/.venv/bin/python"
    standalone = ROOT / "apps/web/.next/standalone"
    if not jar.is_file() or not python.is_file() or not (standalone / "server.js").is_file():
        raise RuntimeError("Build apps/api and apps/web, and run uv sync --frozen in apps/agent before verification")
    check_web_proxies(standalone)
    java, node, npm = shutil.which("java"), shutil.which("node"), shutil.which("npm")
    if not all((java, node, npm)):
        raise RuntimeError("Java 21, Node.js and npm must be available on PATH")
    env = os.environ.copy()
    env.pop("LOREATLAS_DOCUMENT_KEY", None)
    document_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
    env.update({
        "DATABASE_URL": database,
        "SPRING_DATASOURCE_URL": database,
        "SPRING_DATASOURCE_DRIVER_CLASS_NAME": "org.postgresql.Driver",
        "SPRING_DATASOURCE_USERNAME": env.get("DATABASE_USER", "loreatlas"),
        "SPRING_DATASOURCE_PASSWORD": env.get("DATABASE_PASSWORD", ""),
        "SPRING_FLYWAY_URL": database,
        "SPRING_FLYWAY_USER": env.get("DATABASE_USER", "loreatlas"),
        "SPRING_FLYWAY_PASSWORD": env.get("DATABASE_PASSWORD", ""),
        "LOREATLAS_ADMIN_TOKEN": secrets.token_urlsafe(40),
        "LOREATLAS_SEED_PATH": str(ROOT / "data/catalogue.v1.json"),
        "LOREATLAS_SEED_ENABLED": "true",
        "LOREATLAS_ALLOWED_ORIGINS": WEB,
        "LOREATLAS_COOKIE_SECURE": "false",
        "LOREATLAS_AGENT_URL": AGENT,
        "LOREATLAS_RUN_WORKER_ENABLED": "true",
        "LOREATLAS_PLANNER_ENABLED": "false",
        "LOREATLAS_CATALOGUE_URL": API,
        "LOREATLAS_WEB_URL": WEB,
        "LOREATLAS_WEB_HOST": "127.0.0.1",
        "SERVER_ADDRESS": "127.0.0.1",
        "NEXT_TELEMETRY_DISABLED": "1",
        "LOREATLAS_E2E_REPORT": str(reports / "browser-tests.json"),
        "LOREATLAS_VALIDATE_CONTRACTS": "1",
    })
    services = [
        RunningService("api", [java, "-jar", str(jar)], ROOT / "apps/api", {**env, "PORT": str(api_port),
            "LOREATLAS_DOCUMENT_KEY": document_key}),
        RunningService("agent", [str(python), "-m", "uvicorn", "loreatlas_agent.api:app", "--host", "127.0.0.1", "--port", "18081"], ROOT / "apps/agent", env),
        RunningService("web", [node, "scripts/start.mjs"], ROOT / "apps/web", {**env, "PORT": str(web_port)}),
    ]
    try:
        services[0].start()
        services[0].ready(API + "/api/v1/health/ready")
        health_response(API, "/api/v1/health/live", "catalogue")
        startup_probe = StartupQueueProbe()
        startup_probe.observe_without_agent()
        services[1].start()
        services[1].ready(AGENT + "/ready")
        health_response(AGENT, "/ready", "agent")
        services[2].start()
        services[2].ready(WEB)
        report["startupQueueBarrier"] = startup_probe.verify_after_agent()
        run_check([str(python), "scripts/deploy.py", "status", "--api-port", str(api_port),
                   "--web-port", str(web_port), "--json", "--output", str(reports / "deployment-status.json")], env, 30)
        run_check([str(python), "scripts/check-contracts.py"], env, 90)
        for name, script, options in (
            ("system", "smoke.py", ["--agent", AGENT]),
            ("account", "account-smoke.py", ["--origin", WEB]),
            ("review", "review-smoke.py", ["--origin", WEB]),
            ("retrieval", "retrieval-smoke.py", ["--agent", AGENT]),
            ("reading-plan", "reading-plan-smoke.py", ["--web", WEB]),
            ("run", "run-smoke.py", ["--web", WEB, "--agent", AGENT]),
        ):
            output = reports / f"{name}-smoke.json"
            run_check([str(python), f"scripts/{script}", "--api", API, *options, "--output", str(output)], env, 180)
            result = json.loads(output.read_text())
            result["executionRelease"] = version
            output.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
        run_check([npm, "run", "test:e2e"], {**env, "LOREATLAS_LICENSED_IMPORT_E2E": "1"}, 600)
        canary_path = reports / "planner-canary.json"
        run_check([str(python), "scripts/planner-canary.py", "--output", str(canary_path)],
                  env, 45, expected_exit=2)
        canary = json.loads(canary_path.read_text())
        if canary.get("status") != "not_configured" or canary.get("modelCalls") != 0 or canary.get("cases") != []:
            raise RuntimeError("The disabled-model stack canary unexpectedly reported model execution")
        probe = RestartProbe()
        probe.create()
        restore_probe = ApplicationRestoreProbe(probe, env, services[0].command, python, document_key)
        restore_probe.snapshot()
        crash_probe = CrashRunProbe()
        crash_probe.crash(services[0], services[1])
        services[0].start()
        services[0].ready(API + "/api/v1/health/ready")
        crash_result = crash_probe.verify()
        probe.verify(env["LOREATLAS_ADMIN_TOKEN"])
        report["applicationRestore"] = restore_probe.restore_and_verify()
        services[0].stop()
        health_response(AGENT, "/health", "agent")
        started = time.monotonic()
        unavailable = health_response(AGENT, "/ready", "agent", 503)
        elapsed_ms = round((time.monotonic() - started) * 1000, 3)
        if unavailable["checks"]["catalogue"] != "down" or elapsed_ms > 2000:
            raise RuntimeError("Agent did not promptly report its missing API dependency")
        services[0].start()
        services[0].ready(API + "/api/v1/health/ready")
        services[1].ready(AGENT + "/ready")
        health_response(AGENT, "/ready", "agent")
        report["dependencyRecovery"] = {"injection": "stop owned Java; retain Agent; restart Java",
            "agentLivenessStayed200": True, "agentReadinessBecame503": True,
            "unavailableObservedMs": elapsed_ms, "agentReadinessRecoveredTo200": True,
            "healthPayloadsValidatedAgainstOpenApi": True}
        report.update({"publishedDocumentSurvivedApiRestart": True, "pendingDocumentResumedAfterRestart": True,
                       "passed": True, "sessionSurvivedApiRestart": True, "shelfSurvivedApiRestart": True,
                       "proposalAndEvidenceSurvivedApiRestart": True, "publicHistorySurvivedApiRestart": True,
                       "readingPlanAndEvidenceSurvivedApiRestart": True,
                       "completedRunAndEventsSurvivedApiRestart": True,
                       "crashRecovery": crash_result,
                       "modelCanaryStatus": "not_configured", "externalModelCalls": 0,
                       "httpResponsesValidatedAgainstOpenApi": True})
        print("PASS hard API restart preserves account data and completed runs; recovers queued work and interrupts expired claims")
    finally:
        failures = []
        for service in reversed(services):
            try:
                service.stop()
            except (OSError, subprocess.TimeoutExpired):
                failures.append(service.name)
        if failures:
            report["passed"] = False
            raise RuntimeError("Unable to stop verification services: " + ", ".join(failures))
    return 0


def main() -> int:
    # A failed preflight must never remove or publish a previous invocation's evidence.
    default = ROOT / ".runtime/stack-reports" / secrets.token_hex(10)
    reports = Path(os.environ.get("LOREATLAS_STACK_REPORT_DIR", default)).absolute()
    try:
        reports.mkdir(parents=True, exist_ok=False, mode=0o700)
    except OSError:
        raise RuntimeError("Provide a new, writable directory for LOREATLAS_STACK_REPORT_DIR") from None
    print(f"Stack reports: {reports}", flush=True)
    report = {"checkedAt": dt.datetime.now(dt.UTC).isoformat(), "kind": "real-postgresql-three-service-stack", "passed": False}
    try:
        return verify(report, reports)
    finally:
        (reports / "stack-verification.json").write_text(json.dumps(report, indent=2) + "\n")


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(130))
    try:
        sys.exit(main())
    except (RuntimeError, subprocess.CalledProcessError) as error:
        print(f"Verification failed: {error}", file=sys.stderr)
        sys.exit(1)
