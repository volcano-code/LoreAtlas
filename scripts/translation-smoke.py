#!/usr/bin/env python3
"""Opt-in regression against a disposable Java process and a synthetic loopback translator.

No real model, external endpoints, user files or existing databases are used. Run with
apps/agent/.venv/bin/python after building apps/api. Output is a counts-only JSON report.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import httpx

from loreatlas_agent.translation import RequestBatch

ROOT = Path(__file__).resolve().parents[1]
JAR = ROOT / "apps/api/target/catalogue-api-0.7.0.jar"
HOST = "127.0.0.1"
API_PORT, WORKER_PORT = 28089, 18089
API = f"http://{HOST}:{API_PORT}"
# Java checks this allowlisted name. Only the loopback simulation below receives requests.
# No Ollama connection is made and the synthetic token counts are not model measurements.
MODEL = "qwen3:8b-q4_K_M"
JOBS = "/api/v1/me/translations"
IMPORTS = "/api/v1/imports"
CHAPTERS, PER_CHAPTER = 100, 100
TOTAL = CHAPTERS * PER_CHAPTER
CHECKPOINT = 37 * PER_CHAPTER
USAGE = {"inputTokens": 128, "outputTokens": 512, "cachedTokens": 0}


class SmokeFailure(Exception):
    """Only internally generated diagnostics can be written to the report."""


def check(value, code):
    if not value:
        raise SmokeFailure(code)


def source(i):
    return f"The synthetic librarian marked chart {i}."


def target(i, edition=1):
    text = "图书馆管理员核对了星图，并将它放回原处。"
    return ("合成记录" if edition == 1 else "候选记录") + str(i) + "。" + text * 4


def sample():
    return "\n".join(
        f"Chapter {chapter + 1}\n"
        + "\n".join(source(chapter * PER_CHAPTER + i) for i in range(PER_CHAPTER))
        for chapter in range(CHAPTERS)
    ).encode()


class Simulation:
    def __init__(self):
        self.secret = secrets.token_urlsafe(48)
        self.ids = set()
        self.seen = []
        self.mode = "book"
        self.reached = threading.Event()
        self.release = threading.Event()
        self.problem = None

    def dispatch(self, request):
        RequestBatch.model_validate(request)
        check(request["model"] == MODEL, "wrong_model")
        check(USAGE["outputTokens"] <= request["maxTokens"], "usage_over_budget")
        request_id = request["requestId"]
        check(request_id not in self.ids, "duplicate_attempt")
        self.ids.add(request_id)
        rows = []
        for row in request["segments"]:
            ordinal = int(row["text"].split()[-1].rstrip("."))
            check(row["text"] == source(ordinal), "unexpected_source")
            if self.mode == "book":
                check(ordinal == len(self.seen), "duplicate_or_missing_block")
                self.seen.append(ordinal)
            rows.append(
                {"id": row["id"], "text": target(ordinal, 2 if self.mode == "candidate" else 1)}
            )
        # Signal just before returning the last receipt of chapter 37. This makes a
        # pause requested during an in-flight call reproducible even on fast hardware.
        if self.mode == "book" and len(self.seen) == CHECKPOINT:
            self.reached.set()
            check(self.release.wait(15), "pause_timeout")
        return {"requestId": request_id, "translations": rows, "usage": USAGE}


def handler_for(sim):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        disable_nagle_algorithm = True

        def log_message(self, *_):
            pass

        def do_POST(self):
            if self.path != "/internal/v1/translate" or not secrets.compare_digest(
                self.headers.get("Authorization", ""), "Bearer " + sim.secret
            ):
                self.send_error(403)
                return
            try:
                size = int(self.headers["Content-Length"])
                check(0 < size <= 512 * 1024, "bad_length")
                result = sim.dispatch(json.loads(self.rfile.read(size)))
                if sim.mode == "drop":
                    self.close_connection = True
                    self.connection.shutdown(socket.SHUT_RDWR)
                    return
                if sim.mode == "invalid":
                    del result["translations"]
                    result["code"] = "INVALID_TRANSLATION"
                body = json.dumps(result, ensure_ascii=False).encode()
                self.send_response(422 if sim.mode == "invalid" else 200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            except Exception as error:
                sim.problem = (
                    str(error) if isinstance(error, SmokeFailure) else "invalid_worker_request"
                )
                self.close_connection = True

    return Handler


@contextmanager
def isolated(sim):
    check(JAR.is_file(), "build_api_first")
    java = shutil.which("java")
    check(java, "missing_java")
    with socket.socket() as sock:
        # A previous smoke run can still have connections in TIME_WAIT.
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind((HOST, API_PORT))
            sock.listen()
        except OSError:
            raise SmokeFailure("api_port_unavailable") from None
    with (
        tempfile.TemporaryDirectory(prefix="loreatlas-translation-") as directory,
        ThreadingHTTPServer((HOST, WORKER_PORT), handler_for(sim)) as server,
    ):
        # No inherited DB, service credentials or HTTP proxy settings. The worker
        # is bound before the JVM starts and owns the port until after it exits.
        environment = {k: os.environ[k] for k in ("LANG", "PATH", "JAVA_HOME") if k in os.environ}
        environment.update(
            HOME=directory,
            PORT=str(API_PORT),
            SERVER_ADDRESS=HOST,
            SPRING_PROFILES_ACTIVE="local",
            LOREATLAS_RUN_WORKER_ENABLED="false",
            SPRING_DATASOURCE_URL=(
                "jdbc:h2:mem:translation_"
                + uuid.uuid4().hex
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE"
                ";DB_CLOSE_DELAY=-1;DEFAULT_NULL_ORDERING=HIGH"
            ),
            LOREATLAS_SEED_PATH=str(ROOT / "data/catalogue.v1.json"),
            LOREATLAS_DOCUMENT_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
            LOREATLAS_ALLOWED_ORIGINS=API,
            LOREATLAS_TRANSLATION_URL=f"http://{HOST}:{WORKER_PORT}",
            LOREATLAS_TRANSLATION_SECRET=sim.secret,
            LOREATLAS_TRANSLATE_MODEL=MODEL,
            LOREATLAS_TRANSLATION_POLL_MS="1",
        )
        with subprocess.Popen(
            [java, "-Xmx768m", "-jar", str(JAR)],
            env=environment,
            cwd=directory,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        ) as proc:
            thread = threading.Thread(target=server.serve_forever, daemon=True)
            thread.start()
            try:
                with httpx.Client(base_url=API, trust_env=False, timeout=1) as health:
                    deadline = time.monotonic() + 75
                    while time.monotonic() < deadline:
                        check(proc.poll() is None, "api_start_failed")
                        try:
                            if health.get("/api/v1/health/ready").status_code == 200:
                                break
                        except httpx.HTTPError:
                            pass
                        time.sleep(0.25)
                    else:
                        raise SmokeFailure("api_start_timeout")
                check(proc.poll() is None, "api_unavailable")
                yield proc
            finally:
                sim.release.set()
                proc.terminate()
                try:
                    proc.wait(12)
                except subprocess.TimeoutExpired:
                    proc.kill()
                server.shutdown()
                thread.join(timeout=3)


class Reader:
    def __init__(self, client, process):
        self.client = client
        self.process = process
        self.client.headers["Origin"] = API
        user = {"username": "smoke_" + secrets.token_hex(8), "password": secrets.token_urlsafe(30)}
        session = self.call("POST", "/api/v1/auth/register", expect=(201,), json=user)
        self.client.headers["X-CSRF-Token"] = session["csrfToken"]

    def call(self, method, path, expect=(200,), **kwargs):
        check(self.process.poll() is None, "api_stopped")
        r = self.client.request(method, path, **kwargs)
        check(r.status_code in expect, "http_" + str(r.status_code))
        if "text/event-stream" in r.headers.get("Content-Type", ""):
            return r.text
        if r.status_code == 204:
            return None
        return r.json()

    def upload(self, value, allowed=True):
        sha = hashlib.sha256(value).hexdigest()
        check(len(value) < 1024 * 1024, "oversized_fixture")
        request = dict(
            title="合成星图",
            format="txt",
            byteLength=len(value),
            sha256=sha,
            consent=True,
            allowTranslate=allowed,
        )
        upload = self.call("POST", IMPORTS, json=request)["uploadId"]
        self.call(
            "PUT",
            f"{IMPORTS}/{upload}/parts/0",
            content=value,
            headers={"X-Part-SHA256": sha, "Content-Type": "application/octet-stream"},
        )
        return self.call("POST", f"{IMPORTS}/{upload}/complete")["revisionId"]

    def start(self, revision, scope, **kwargs):
        quote = self.call(
            "POST",
            JOBS + "/quote",
            json={
                "revisionId": revision,
                "scope": scope,
                "glossaryVersion": "warhammer-1",
                **kwargs,
            },
        )
        request = {
            "quoteId": quote["quoteId"],
            "consent": True,
            "idempotencyKey": str(uuid.uuid4()),
        }
        result = self.call("POST", JOBS, json=request)
        path = JOBS + "/" + result["jobId"]
        check(self.call("POST", JOBS, json=request)["jobId"] == result["jobId"], "idempotency")
        return path

    def wait(self, path, expected="succeeded", timeout=360, completed=None):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            job = self.call("GET", path)
            if job["status"] == expected:
                if completed is None or job["completed"] == completed:
                    return job
                time.sleep(0.1)
                continue
            check(job["status"] in ("queued", "running"), "unexpected_job_state_" + job["status"])
            time.sleep(0.12)
        raise SmokeFailure("job_timeout")

    def control(self, path, action):
        for _ in range(20):
            job = self.call("GET", path)
            updated = self.call(
                "POST",
                path + "/control",
                expect=(200, 409),
                json={"action": action, "expectedVersion": job["version"]},
            )
            if "jobId" in updated:
                return updated
        raise SmokeFailure("control_conflict")

    def page(self, path, offset=0, limit=50):
        return self.call("GET", path + "/segments", params=dict(offset=offset, limit=limit))[
            "items"
        ]

    def event(self, path, last, completed):
        events = self.call(
            "GET",
            path + "/events",
            headers={"Accept": "text/event-stream", "Last-Event-ID": str(last)},
        )
        rows = [
            json.loads(line[5:].strip()) for line in events.splitlines() if line.startswith("data:")
        ]
        ids = [int(line[3:].strip()) for line in events.splitlines() if line.startswith("id:")]
        check(
            rows
            and ids == [row["version"] for row in rows] == sorted(set(ids))
            and rows[-1]["completed"] == completed
            and all(
                set(row) == {"jobId", "status", "completed", "total", "version"}
                and row["jobId"] == path.rsplit("/", 1)[1]
                and row["total"] == TOTAL
                and row["version"] > last
                for row in rows
            ),
            "event_replay",
        )
        return rows[-1]["version"]


def editorial(owner, path, revision):
    segment = path + "/segments/0"
    edited = "人工校对的第0张星图。"

    def revise(action, base, **fields):
        return owner.call(
            "POST", segment + "/revise", json=dict(action=action, baseVersion=base, **fields)
        )["version"]

    version = revise("edit", 0, text=edited)
    owner.call(
        "POST",
        segment + "/revise",
        expect=(409,),
        json=dict(action="edit", baseVersion=0, text=edited),
    )
    version = revise("lock", version)
    owner.call(
        "POST",
        segment + "/revise",
        expect=(409,),
        json=dict(action="edit", baseVersion=version, text=edited),
    )
    version = revise("unlock", version)
    check(owner.page(path, limit=1)[0]["target"] == edited, "edit_preservation")
    version = revise("edit", version, text="星图有误，编号为9。")
    issues = owner.page(path, limit=1)[0]["findings"]
    check(any(f["code"] == "number" and f["severity"] == "error" for f in issues), "number_qa")
    owner.call(
        "POST",
        segment + "/revise",
        expect=(409,),
        json=dict(action="review", baseVersion=version),
    )
    version = revise("restore", version, restoreVersion=1)
    version = revise("note", version, text="请复核星图。")
    revise("review", version)
    check(owner.page(path, limit=1)[0]["reviewed"], "mark_reviewed")
    history = owner.call("GET", segment + "/history")
    check(history["total"] >= 8, "edit_history")
    alignment = {"sourceIds": [0, 1, 2], "targetIds": [0], "expectedVersion": 0}
    merged = owner.call("POST", path + "/alignment", json=alignment)
    check(owner.page(path, limit=1)[0]["sourceIds"] == [0, 1, 2], "merge")
    owner.call(
        "POST",
        path + "/alignment",
        json={**alignment, "expectedVersion": merged["version"], "reset": True},
    )
    check(owner.page(path, limit=1)[0]["sourceIds"] == [0], "split")
    child = owner.start(revision, "selection", parentJobId=path.rsplit("/", 1)[1], ordinals=[1])
    owner.wait(child, timeout=30)
    second = owner.page(path, limit=2)[1]
    check(
        second["candidate"] == target(1, 2) and second["target"] == target(1),
        "retranslation_candidate",
    )
    owner.call(
        "POST",
        path + "/segments/1/revise",
        json=dict(action="accept", baseVersion=second["editVersion"]),
    )
    first, second = owner.page(path, limit=2)
    check(first["target"] == edited and second["target"] == target(1, 2), "local_revision")
    exported = owner.call("GET", path + "/export", params={"format": "bilingual"})
    check(edited in exported["content"] and source(0) in exported["content"], "bilingual_export")
    notes = owner.call("GET", path + "/export", params={"format": "notes"})
    check("请复核星图。" in notes["content"], "notes_export")


def verify(report, sim, owner, other):
    report["stage"] = "permissions"
    denied = other.upload(b"Chapter 1\nThis import has read permission only.", allowed=False)
    capabilities = other.call("GET", JOBS + "/capabilities", params={"revisionId": denied})
    check(not capabilities["canTranslate"], "consent")
    other.call(
        "POST",
        JOBS + "/quote",
        json=dict(revisionId=denied, scope="book"),
        expect=(403, 404),
    )
    check(not sim.ids, "dispatch_without_consent")
    report["stage"] = "upload"
    value = sample()
    revision = owner.upload(value)
    report["stage"] = "book"
    started = time.monotonic()
    path = owner.start(revision, "book")
    check(owner.call("GET", path)["total"] == TOTAL, "whole_book_plan")
    deadline = time.monotonic() + 240
    while not sim.reached.wait(0.25):
        check(not sim.problem, sim.problem)
        check(time.monotonic() < deadline, "chapter37_timeout")
        check(owner.call("GET", path)["status"] in ("queued", "running"), "book_interrupted")
    report["stage"] = "pause"
    owner.control(path, "pause")
    sim.release.set()
    owner.wait(path, "paused", timeout=10, completed=CHECKPOINT)
    time.sleep(0.2)
    paused = owner.call("GET", path)
    check(paused["status"] == "paused" and paused["completed"] == CHECKPOINT, "pause_checkpoint")
    report["pausedAfterChapter"] = 37
    last = owner.event(path, 0, CHECKPOINT)
    owner.control(path, "resume")
    report["stage"] = "resume"
    job = owner.wait(path)
    report["bookSeconds"] = round(time.monotonic() - started, 2)
    check(job["completed"] == TOTAL == len(sim.seen), "missing_block")
    check(
        job["usage"]["inputTokens"] == len(sim.ids) * USAGE["inputTokens"]
        and job["usage"]["outputTokens"] == len(sim.ids) * USAGE["outputTokens"],
        "ledger_totals",
    )
    report.update(bookBatches=len(sim.ids), chapterCount=CHAPTERS, segments=TOTAL)
    check(owner.event(path, last, TOTAL) > last, "sse_resume")
    report["sseResumed"] = True
    report["stage"] = "pagination"
    index = owner.call("GET", path + "/chapters")["items"]
    expected = [dict(chapter=c, ordinal=c * PER_CHAPTER) for c in range(CHAPTERS)]
    check(index == expected, "chapter_index")
    size = pages = 0
    for offset in range(0, TOTAL, 50):
        rows = owner.page(path, offset)
        check(len(rows) == 50, "short_page")
        for i, row in enumerate(rows, offset):
            check(
                (row["ordinal"], row["chapter"], row["block"])
                == (i, i // PER_CHAPTER, i % PER_CHAPTER),
                "position",
            )
            check(row["source"] == source(i) and row["target"] == target(i), "misaligned")
            size += len(row["target"].encode())
        pages += 1
    check(size > 2 * 1024 * 1024, "insufficient_volume")
    report.update(pages=pages, translatedBytes=size)
    report["stage"] = "cache"
    sim.mode = "cached"
    before = len(sim.ids)
    cached = owner.start(revision, "chapter", chapter=0)
    cached_job = owner.wait(cached, timeout=30)
    check(cached_job["cacheHits"] == PER_CHAPTER and len(sim.ids) == before, "personal_cache")
    report["sameOwnerCacheHits"] = cached_job["cacheHits"]
    report["stage"] = "isolation"
    for suffix in ("", "/chapters", "/segments", "/events", "/export?format=bilingual"):
        other.call("GET", path + suffix, expect=(403, 404))
    other_revision = other.upload(value)
    check(other_revision != revision, "revision_isolation")
    sim.mode = "other"
    other_job = other.wait(other.start(other_revision, "chapter", chapter=0), timeout=30)
    check(len(sim.ids) > before and other_job["cacheHits"] == 0, "cache_isolation")
    report["differentOwnerCacheHits"] = 0
    report["stage"] = "invalid"
    sim.mode = "invalid"
    before = len(sim.ids)
    invalid = other.start(other_revision, "selection", chapter=2, fromBlock=2, toBlock=2)
    failed = other.wait(invalid, "failed", timeout=30)
    check(
        failed["reason"] == "INVALID_TRANSLATION"
        and failed["completed"] == 0
        and other.page(invalid, limit=1)[0]["target"] is None
        and len(sim.ids) == before + 1
        and all(failed["usage"][k] == v for k, v in USAGE.items()),
        "invalid_receipt",
    )
    sim.mode = "retry"
    other.control(invalid, "retry")
    retried = other.wait(invalid, timeout=30)
    check(
        len(sim.ids) == before + 2
        and other.page(invalid, limit=1)[0]["target"] == target(2 * PER_CHAPTER + 2)
        and all(retried["usage"][k] == v * 2 for k, v in USAGE.items()),
        "explicit_retry",
    )
    report["invalidReceiptAndRetry"] = True
    report["stage"] = "uncertain"
    sim.mode = "drop"
    before = len(sim.ids)
    dropped = other.start(other_revision, "selection", chapter=1, fromBlock=1, toBlock=1)
    uncertain = other.wait(dropped, "review_required", timeout=30)
    other.call(
        "POST",
        dropped + "/control",
        json=dict(action="retry", expectedVersion=uncertain["version"]),
        expect=(409,),
    )
    time.sleep(0.5)
    check(len(sim.ids) == before + 1, "uncertain_replay")
    report["uncertainCalls"] = 1
    report["stage"] = "editorial"
    sim.mode = "candidate"
    before = len(sim.ids)
    editorial(owner, cached, revision)
    check(len(sim.ids) == before + 1, "candidate_dispatch")
    report["editorialPassed"] = True
    report["stage"] = "revocation"
    owner.call("DELETE", "/api/v1/me/documents/" + revision)
    owner.call("GET", path + "/segments", expect=(403, 404))
    owner.call("GET", cached + "/export?format=bilingual", expect=(403, 404))
    report.update(passed=True, stage="finished")


def main():
    report = {
        "schemaVersion": 1,
        "passed": False,
        "simulation": True,
        "modelCalls": 0,
        "stage": "startup",
    }
    sim = Simulation()
    try:
        with (
            isolated(sim) as process,
            httpx.Client(base_url=API, trust_env=False, timeout=90) as reader,
            httpx.Client(base_url=API, trust_env=False, timeout=90) as second,
        ):
            verify(report, sim, Reader(reader, process), Reader(second, process))
    except (Exception, KeyboardInterrupt) as error:
        report["failure"] = sim.problem or (
            str(error) if isinstance(error, SmokeFailure) else type(error).__name__
        )
    print(json.dumps(report, indent=2))
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(1))
    sys.exit(main())
