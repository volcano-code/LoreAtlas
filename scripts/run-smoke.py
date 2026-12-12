#!/usr/bin/env python3
"""Real HTTP acceptance of durable runs, committed SSE and Agent NDJSON.

Creates unique disposable test accounts but does not clear shared data. Session
cookies, passwords, CSRF tokens and request bodies stay in memory. This script
does not simulate a provider or infer model execution from configuration.
"""
from __future__ import annotations

import argparse
import datetime as dt
import hashlib
from http.cookiejar import CookieJar
import json
from pathlib import Path
import secrets
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

from contract_support import validate_component, validate_response

ROOT = Path(__file__).resolve().parents[1]
BASE = "/api/v1/me/recommendation-runs"
TERMINAL = {"succeeded", "failed", "cancelled", "interrupted"}
STRATEGIES = ("baseline", "bm25", "hybrid", "rerank", "agent")


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def origin(value):
    parsed = urllib.parse.urlsplit(value)
    if (parsed.scheme not in {"http", "https"} or not parsed.hostname or parsed.username
            or parsed.password or parsed.query or parsed.fragment or parsed.path not in {"", "/"}):
        raise argparse.ArgumentTypeError("Use a bare HTTP origin without credentials")
    return value.rstrip("/")


class Client:
    def __init__(self, api, web, requests):
        self.api, self.web, self.requests = api, web, requests
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(CookieJar()))
        self.csrf = None

    def call(self, path, method="GET", body=None, *, expected=200, key=None,
             send_origin=True, send_csrf=True, service="catalogue", base=None):
        headers = {"Accept": "text/event-stream" if urllib.parse.urlsplit(path).path.endswith("/stream") else "application/json"}
        if method not in {"GET", "HEAD"}:
            if send_origin:
                headers["Origin"] = self.web
            if self.csrf and send_csrf:
                headers["X-CSRF-Token"] = self.csrf
        if key is not None:
            headers["Idempotency-Key"] = key
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode()
            headers["Content-Type"] = "application/json"
        req = urllib.request.Request((base or self.api) + path, data=data, method=method, headers=headers)
        started = time.perf_counter()
        try:
            response = self.opener.open(req, timeout=25)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            raw = response.read(2 * 1024 * 1024 + 65_537)
            require(len(raw) <= 2 * 1024 * 1024 + 65_536, "Run HTTP response exceeds its bound")
            self.requests.append({"service": service, "method": method,
                "route": self.safe_route(path), "status": response.status,
                "wallMs": round((time.perf_counter() - started) * 1000, 3)})
            expected_codes = expected if isinstance(expected, tuple) else (expected,)
            require(response.status in expected_codes,
                    f"Unexpected HTTP status for {method} {self.safe_route(path)}: {response.status}, expected {expected}")
            require("no-store" in response.headers.get("Cache-Control", ""), "Private response lacks no-store")
            result = json.loads(raw) if raw else None
            validate_response(service, method, path, response.status, result)
            return result

    @staticmethod
    def safe_route(path):
        path = urllib.parse.urlsplit(path).path
        if path.startswith(BASE + "/"):
            parts = path[len(BASE) + 1:].split("/")
            return BASE + "/{id}" + ("/" + "/".join(parts[1:]) if len(parts) > 1 else "")
        return path

    def register(self):
        session = self.call("/api/v1/auth/register", "POST", {
            "username": "m6http_" + secrets.token_hex(8),
            "password": secrets.token_urlsafe(28), "displayName": "执行记录验收"}, expected=201)
        self.csrf = session["csrfToken"]

    def finish(self, run_id, timeout=35):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            detail = self.call(BASE + "/" + run_id)
            if detail["status"] in TERMINAL:
                return detail
            time.sleep(0.1)
        raise AssertionError("Run did not reach a terminal state within the acceptance deadline")

    def create(self, body, key=None):
        key = key or "m6-" + secrets.token_hex(16)
        created = self.call(BASE, "POST", body, expected=202, key=key)
        return created, key

    def sse(self, run_id, *, after=None, last_id=None, expected=200, proxy=False):
        path = BASE + "/" + run_id + "/stream"
        if after is not None:
            path += "?after=" + str(after)
        headers = {"Accept": "text/event-stream"}
        if last_id is not None:
            headers["Last-Event-ID"] = str(last_id)
        req = urllib.request.Request((self.web if proxy else self.api) + path, headers=headers)
        try:
            response = self.opener.open(req, timeout=25)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            require(response.status == expected, "SSE returned an unexpected HTTP status")
            require("no-store" in response.headers.get("Cache-Control", ""), "SSE lacks no-store")
            if expected != 200:
                result = json.loads(response.read(65_537))
                validate_response("catalogue", "GET", path, response.status, result)
                return []
            require(response.headers.get_content_type() == "text/event-stream", "SSE has wrong content type")
            block, events, size = {}, [], 0
            for raw in response:
                size += len(raw)
                require(size <= 128 * 1024, "SSE response exceeded the event budget")
                line = raw.decode("utf-8").rstrip("\r\n")
                if line == "":
                    if "data" in block:
                        require(block.get("event") == "run", "SSE event name does not match the contract")
                        event = json.loads("\n".join(block["data"]))
                        validate_component("catalogue", "RunEvent", event)
                        require(block.get("id") == str(event["sequence"]), "SSE ID disagrees with committed sequence")
                        events.append(event)
                    block = {}
                elif not line.startswith(":"):
                    field, _, value = line.partition(":")
                    value = value[1:] if value.startswith(" ") else value
                    if field == "data":
                        block.setdefault("data", []).append(value)
                    else:
                        block[field] = value
            require(not block.get("data"), "SSE ended with an incomplete event")
            return events


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--api", type=origin, default="http://127.0.0.1:18080")
    parser.add_argument("--agent", type=origin, default="http://127.0.0.1:18081")
    parser.add_argument("--web", type=origin, default="http://127.0.0.1:3000")
    parser.add_argument("--output", default=str(ROOT / "reports/run-m6-smoke.json"))
    args = parser.parse_args()
    requests, checks = [], []
    owner = Client(args.api, args.web, requests)
    stranger = Client(args.api, args.web, requests)
    guest = Client(args.api, args.web, requests)
    state = {"runs": {}, "keys": {}}
    request_body = {"query": "30K 荷鲁斯，只要中文，最多一本", "category": "30k",
                    "chineseOnly": True, "limit": 1, "excludeRead": True}

    def readiness_and_auth():
        health = guest.call("/api/v1/health")
        require(health["profile"] == "postgresql", "Run acceptance requires real PostgreSQL")
        caps = guest.call("/v1/capabilities", service="agent", base=args.agent)
        require(caps["planner"] == "policy" and not caps["llmConfigured"],
                "Acceptance requires policy mode to avoid an unintended provider call")
        guest.call(BASE, expected=401)
        owner.register()
        stranger.register()
        owner.call(BASE, "POST", {**request_body, "strategy": "rerank"}, expected=403,
                   key="m6-forbidden", send_csrf=False)
        owner.call(BASE, "POST", {**request_body, "strategy": "rerank"}, expected=403,
                   key="m6-forbidden", send_origin=False)
        owner.call(BASE, "POST", {**request_body, "strategy": "rerank"}, expected=400)
        owner.call(BASE, "POST", {"query": "30K", "strategy": "invalid"}, expected=400,
                   key="m6-invalid")
        return {"database": "postgresql", "planner": "policy", "authCsrfOriginEnforced": True}

    def five_strategies():
        owner.call("/api/v1/me/shelf/horus-rising", "PUT", {"status": "read", "expectedVersion": 0})
        observed = {}
        for strategy in STRATEGIES:
            created, key = owner.create({**request_body, "strategy": strategy})
            require(created["created"] is True, "First request did not create a new run")
            run = owner.finish(created["run"]["id"])
            require(run["status"] == "succeeded", "A real recommendation run failed")
            result = run["result"]
            require(result["strategy"] == strategy, "Saved result changed the requested strategy")
            require(result["execution"]["modelCalls"] == 0, "Policy execution claimed model calls")
            require(run["effectiveExcludeWorkIds"] == ["horus-rising"], "Run did not freeze server read IDs")
            require([x["work"]["id"] for x in result["items"]] == ["false-gods"],
                    "Durable recommendation lost Chinese, entity, category or read-exclusion constraints")
            events = owner.call(BASE + "/" + run["id"] + "/events")
            require([e["sequence"] for e in events["items"]] == list(range(1, run["lastSequence"] + 1)),
                    "Durable event sequence has a gap")
            require([e["type"] for e in events["items"][:2]] == ["accepted", "started"],
                    "Run lifecycle omitted accepted or started")
            require([e["data"] for e in events["items"] if e["type"] == "trace"] == result["trace"],
                    "Committed progress differs from the executed graph")
            terminal = [e for e in events["items"] if e["type"] == "terminal"]
            require(len(terminal) == 1 and terminal[0]["data"]["status"] == "succeeded", "Terminal event is not unique")
            state["runs"][strategy], state["keys"][strategy] = run, key
            observed[strategy] = {"events": len(events["items"]), "traceSteps": len(result["trace"]),
                "modelCalls": result["execution"]["modelCalls"], "toolCalls": result["toolCalls"]}
        return observed

    def idempotency_and_snapshot():
        original = state["runs"]["rerank"]
        owner.call("/api/v1/me/shelf/false-gods", "PUT", {"status": "read", "expectedVersion": 0})
        replay, _ = owner.create({**request_body, "strategy": "rerank"}, state["keys"]["rerank"])
        require(not replay["created"] and replay["run"] == original,
                "Idempotent retry changed the original run after a shelf update")
        conflict = owner.call(BASE, "POST", {**request_body, "strategy": "rerank", "limit": 2},
                             key=state["keys"]["rerank"], expected=409)
        require(conflict["error"]["code"] == "IDEMPOTENCY_CONFLICT", "Changed keyed input did not conflict")
        fresh, _ = owner.create({**request_body, "strategy": "rerank"})
        current = owner.finish(fresh["run"]["id"])
        require(current["status"] == "succeeded", "New run using changed shelf failed")
        require(set(current["effectiveExcludeWorkIds"]) == {"horus-rising", "false-gods"}, "New run did not read current shelf")
        require(not current["result"]["items"], "New run ignored exhausted Chinese entity candidates")
        require(owner.call(BASE + "/" + original["id"]) == original, "History changed with current shelf")
        return {"retryReturnsOriginal": True, "freshRunReadsCurrentShelf": True,
                "historyResultUnchanged": True, "changedRequestConflict": True}

    def owner_isolation_and_listing():
        run_id = state["runs"]["rerank"]["id"]
        for suffix in ("", "/events", "/stream"):
            stranger.call(BASE + "/" + run_id + suffix, expected=404)
            guest.call(BASE + "/" + run_id + suffix, expected=401)
        stranger.call(BASE + "/" + run_id + "/cancel", "POST", expected=404)
        stranger.call(BASE + "/" + run_id, "DELETE", expected=404)
        listing = owner.call(BASE + "?limit=2&offset=0")
        require(len(listing["items"]) == 2 and listing["total"] == 6, "Run pagination is inconsistent")
        require(all("result" not in item and "effectiveExcludeWorkIds" not in item for item in listing["items"]),
                "History summaries unexpectedly contain full private results")
        require(stranger.call(BASE)["total"] == 0, "Another account's runs entered history")
        owner.call(BASE + "?limit=51", expected=400)
        owner.call(BASE + "?offset=101", expected=400)
        return {"ownerOnlyDetailEventsStreamCancelDelete": True, "pagination": True}

    def committed_sse_replay():
        run = state["runs"]["agent"]
        recorded = owner.call(BASE + "/" + run["id"] + "/events")["items"]
        full = owner.sse(run["id"])
        require(full == recorded, "SSE is not an exact replay of committed events")
        resumed = owner.sse(run["id"], last_id=2)
        require(resumed == recorded[2:], "Last-Event-ID resumed from the wrong cursor")
        via_web = owner.sse(run["id"], after=2, proxy=True)
        require(via_web == recorded[2:], "Same-origin Next proxy altered or buffered away completed SSE data")
        require(owner.sse(run["id"], after=run["lastSequence"]) == [], "Terminal cursor replayed old events")
        owner.sse(run["id"], after=1, last_id=2, expected=400)
        owner.sse(run["id"], after=run["lastSequence"] + 1, expected=400)
        owner.call(BASE + "/" + run["id"] + "/events?after=" + str(run["lastSequence"] + 1), expected=400)
        return {"exactCommittedReplay": True, "lastEventId": True, "nextProxy": True,
                "terminalCursorEmpty": True, "invalidCursorsRejected": True}

    def cancellation_and_deletion():
        created, _ = owner.create({"query": "AOS 高崔克", "strategy": "agent"})
        run_id = created["run"]["id"]
        cancelled = owner.call(BASE + "/" + run_id + "/cancel", "POST")
        require(cancelled["status"] in {"cancelled", "succeeded"}, "Cancel returned an invalid race winner")
        stable = owner.finish(run_id)
        require(stable["status"] == cancelled["status"], "Late result resurrected a terminal run")
        require(owner.call(BASE + "/" + run_id + "/cancel", "POST") == stable,
                "Repeated cancellation changed a terminal record")
        events = owner.call(BASE + "/" + run_id + "/events")["items"]
        require(len([e for e in events if e["type"] == "terminal"]) == 1, "Cancel/complete race created two terminal events")
        if stable["status"] == "cancelled":
            require(stable["result"] is None, "Cancelled run acquired a late result")
        cleanup_deadline = time.monotonic() + 35
        while True:
            deletion = owner.call(BASE + "/" + run_id, "DELETE", expected=(204, 409))
            if deletion is None:
                break
            require(deletion["error"]["code"] == "RUN_ACTIVE", "Terminal deletion has an unexpected conflict")
            require(time.monotonic() < cleanup_deadline, "Cancelled HTTP claim was not released by its deadline")
            time.sleep(0.1)
        for suffix in ("", "/events", "/stream"):
            owner.call(BASE + "/" + run_id + suffix, expected=404)
        require(owner.call("/api/v1/me/shelf")["total"] == 2, "Deleting a run changed the bookshelf")
        return {"observedRaceWinner": stable["status"], "oneTerminalEvent": True,
                "deletedResultAndEvents": True, "shelfPreserved": True}

    def python_ndjson():
        observed = {}
        for strategy in STRATEGIES:
            body = {"query": "30K 荷鲁斯", "category": "30k", "strategy": strategy, "limit": 2}
            req = urllib.request.Request(args.agent + "/v1/recommendations/stream",
                data=json.dumps(body).encode(), headers={"Content-Type": "application/json"}, method="POST")
            frames, total = [], 0
            with urllib.request.urlopen(req, timeout=20) as response:
                require(response.status == 200 and response.headers.get_content_type() == "application/x-ndjson",
                        "Python stream returned a wrong media type")
                for line in response:
                    total += len(line)
                    require(total <= 3 * 1024 * 1024, "Python stream exceeded its byte limit")
                    frames.append(json.loads(line))
            require(frames and frames[-1]["type"] == "result", "Python stream did not finish with a result")
            require(all(frame["type"] == "trace" for frame in frames[:-1]), "Python stream has an illegal frame ordering")
            result = frames[-1]["result"]
            validate_component("catalogue", "RecommendationResponse", result)
            require([frame["trace"] for frame in frames[:-1]] == result["trace"], "NDJSON trace differs from final trace")
            require(result["strategy"] == strategy and result["execution"]["modelCalls"] == 0,
                    "Python stream changed strategy or fabricated model use")
            observed[strategy] = {"frames": len(frames), "modelCalls": 0, "traceMatchesResult": True}
        # This validates the real transport, not first-byte timing under an artificial delay.
        return observed

    def terminal_replay_and_logout():
        run = state["runs"]["baseline"]
        require(owner.call(BASE + "/" + run["id"] + "/cancel", "POST") == run,
                "Cancellation of an already successful execution changed history")
        owner.call("/api/v1/auth/logout", "POST", expected=204)
        for suffix in ("", "/events", "/stream"):
            owner.call(BASE + "/" + run["id"] + suffix, expected=401)
        stranger.call("/api/v1/auth/logout", "POST", expected=204)
        return {"terminalResultStable": True, "revokedSessionRejected": True}

    for name, operation in (
        ("postgres_policy_admission_and_auth", readiness_and_auth),
        ("five_durable_strategies_trace_and_filters", five_strategies),
        ("idempotency_and_frozen_server_exclusions", idempotency_and_snapshot),
        ("private_history_pagination_and_owner_isolation", owner_isolation_and_listing),
        ("committed_sse_cursor_replay_and_next_proxy", committed_sse_replay),
        ("cancel_terminal_race_and_delete", cancellation_and_deletion),
        ("five_real_python_ndjson_strategies", python_ndjson),
        ("terminal_history_and_revoked_session", terminal_replay_and_logout),
    ):
        try:
            checks.append({"name": name, "passed": True, "detail": operation()})
            print("PASS", name, flush=True)
        except Exception as error:
            # No exception repr/body/request headers may leave this boundary.
            message = str(error) if isinstance(error, AssertionError) else "The bounded HTTP acceptance operation did not complete"
            checks.append({"name": name, "passed": False, "errorType": type(error).__name__, "error": message})
            print("FAIL", name, message, flush=True)
    report = {"kind": "real-postgresql-durable-run-http-acceptance", "checkedAt": dt.datetime.now(dt.UTC).isoformat(),
        "scriptSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
        "passed": all(check["passed"] for check in checks), "results": checks, "requests": requests,
        "limitations": "Real service connectivity, isolation, streaming and persistence contract checks; not a provider, ranking-quality, throughput or first-byte-latency benchmark. Fault injection and first-progress timing are recorded separately."}
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
