#!/usr/bin/env python3
"""M5 real HTTP acceptance against the disposable development catalogue.

Creates isolated accounts, temporarily changes one source note using a minimal
import and restores the exact observed snapshot. The harness restricts the DB to loreatlas_e2e.
No cookies, tokens, passwords, private notes or response bodies enter the report.
"""
from __future__ import annotations

import argparse
import copy
import datetime as dt
import http.cookiejar
import json
import os
import secrets
import urllib.error
import urllib.request
from pathlib import Path

from contract_support import validate_response


class Client:
    def __init__(self, api: str, origin: str):
        self.api, self.origin, self.csrf = api.rstrip("/"), origin, None
        self.cookies = http.cookiejar.CookieJar()
        self.client = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))

    def call(self, path: str, method="GET", body=None, expected=200, headers=None,
             csrf=True):
        outgoing = {"Origin": self.origin}
        if self.csrf and csrf:
            outgoing["X-CSRF-Token"] = self.csrf
        outgoing.update(headers or {})
        payload = None
        if body is not None:
            outgoing["Content-Type"] = "application/json"
            payload = json.dumps(body, ensure_ascii=False).encode()
        request = urllib.request.Request(self.api + path, data=payload, method=method,
                                         headers=outgoing)
        try:
            response = self.client.open(request, timeout=20)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            status = response.status
            raw = response.read(4 * 1024 * 1024 + 1)
            assert len(raw) <= 4 * 1024 * 1024, "Response byte limit exceeded"
            assert status == expected, f"Unexpected HTTP status {status}; expected {expected}"
            result = json.loads(raw) if raw else None
            validate_response("catalogue", method, path, status, result)
            assert response.headers.get("Cache-Control") == "no-store"
            return result

    def register(self):
        session = self.call("/api/v1/auth/register", "POST", {
            "username": "plan_" + secrets.token_hex(8), "password": secrets.token_urlsafe(24),
            "displayName": "阅读计划验收"}, expected=201)
        self.csrf = session["csrfToken"]


def source_dataset(snapshot, work_id):
    # Import only the referenced work. Reimporting unrelated hydrated works can
    # alter their raw-input hashes because child arrays have stable DB ordering.
    works = copy.deepcopy([work for work in snapshot["works"] if work["id"] == work_id])
    assert len(works) == 1, "The source-change fixture requires exactly one existing work"
    source_ids = set(works[0]["sourceIds"])
    entity_ids = {relation["entityId"] for relation in works[0]["entities"]}
    for work in works:
        for relation in work["entities"]:
            for key in ("name", "englishName", "type"):
                relation.pop(key, None)
    return {"schemaVersion": 1, "datasetVersion": snapshot["datasetVersion"],
            "works": works,
            "sources": copy.deepcopy([source for source in snapshot["sources"] if source["id"] in source_ids]),
            "entities": copy.deepcopy([entity for entity in snapshot["entities"] if entity["id"] in entity_ids])}


def verify(args):
    admin_token = os.environ.get("LOREATLAS_ADMIN_TOKEN")
    if not admin_token:
        raise RuntimeError("Set the administrator token for the isolated development service")
    guest, owner, other = (Client(args.api, args.web) for _ in range(3))
    release = json.loads((Path(__file__).resolve().parents[1] / "package.json").read_text())["version"]
    report = {"schemaVersion": 1, "milestone": "M5", "executionRelease": release,
              "checkedAt": dt.datetime.now(dt.UTC).isoformat(), "passed": False,
              "kind": "real-http-reading-plans", "checks": []}

    def passed(name):
        report["checks"].append({"name": name, "passed": True})
        print("PASS " + name, flush=True)

    try:
        routes = guest.call("/api/v1/reading-routes")
        assert routes["total"] == len(routes["items"]) >= 4
        assert {route["category"] for route in routes["items"]} == {"fantasy", "aos", "30k", "40k"}
        assert all(route["available"] for route in routes["items"])
        filtered = guest.call("/api/v1/reading-routes?category=30k")
        assert filtered["items"] and all(route["category"] == "30k" for route in filtered["items"])
        assert guest.call("/api/v1/reading-routes?entity=unregistered-test-reader")["total"] == 0
        guest.call("/api/v1/reading-routes?category=invalid", expected=400)
        guest.call("/api/v1/reading-routes/no-such-route", expected=404)
        route = guest.call("/api/v1/reading-routes/horus-opening")
        assert [step["work"]["id"] for step in route["steps"]] == ["horus-rising", "false-gods", "galaxy-in-flames"]
        sources = {source["id"] for source in route["sources"]}
        assert all(set(step["evidenceIds"]) <= sources & set(step["work"]["sourceIds"]) for step in route["steps"])
        passed("route discovery, category bounds and linked evidence")

        preview = guest.call("/api/v1/reading-plans/preview", "POST", {
            "routeId": "horus-opening", "targetWorkId": "false-gods",
            "completedWorkIds": ["horus-rising", "horus-rising"]})
        assert preview["totalSteps"] == 2 and preview["completedCount"] == 1
        assert preview["status"] == "ready" and preview["nextWorkId"] == "false-gods"
        assert [step["work"]["id"] for step in preview["steps"]] == ["horus-rising", "false-gods"]
        guest.call("/api/v1/reading-plans/preview", "POST", {
            "routeId": "horus-opening", "targetWorkId": "xenos"}, expected=400)
        guest.call("/api/v1/reading-plans/preview", "POST", {
            "routeId": "horus-opening", "completedWorkIds": ["../private"]}, expected=400)
        passed("guest target prefix and deduplicated read progress")

        blocked = guest.call("/api/v1/reading-plans/preview", "POST", {"routeId": "eisenhorn-core", "chineseOnly": True})
        assert blocked["status"] == "blocked" and blocked["nextWorkId"] is None
        assert len(blocked["steps"]) == 3 and len(blocked["blockers"]) == 3
        assert all(step["state"] == "unavailable_zh" for step in blocked["steps"])
        done = guest.call("/api/v1/reading-plans/preview", "POST", {
            "routeId": "eisenhorn-core", "chineseOnly": True,
            "completedWorkIds": ["xenos", "malleus", "hereticus"]})
        assert done["status"] == "completed" and done["completedCount"] == 3
        passed("Chinese-edition blockers preserve every route step")

        owner.register()
        other.register()
        guest.call("/api/v1/me/reading-plans", expected=401)
        owner.call("/api/v1/me/reading-plans/preview", "POST", {"routeId": "horus-opening"}, expected=403, csrf=False)
        owner.call("/api/v1/me/reading-plans/preview", "POST", {"routeId": "horus-opening"}, expected=403,
                   headers={"Origin": "https://invalid.test"})
        first_shelf = owner.call("/api/v1/me/shelf/horus-rising", "PUT", {"status": "read", "expectedVersion": 0})
        account_preview = owner.call("/api/v1/me/reading-plans/preview", "POST", {"routeId": "horus-opening"})
        assert account_preview["completedCount"] == 1 and account_preview["nextWorkId"] == "false-gods"
        owner.call("/api/v1/me/reading-plans/preview", "POST", {
            "routeId": "horus-opening", "completedWorkIds": ["false-gods"]}, expected=400)
        blocked_account = owner.call("/api/v1/me/reading-plans/preview", "POST", {"routeId": "eisenhorn-core", "chineseOnly": True})
        rejected = owner.call("/api/v1/me/reading-plans", "POST", {
            "routeId": "eisenhorn-core", "chineseOnly": True, "expectedRevision": blocked_account["revision"]}, expected=422)
        assert rejected["error"]["code"] == "READING_PLAN_BLOCKED"
        passed("account session, Origin, CSRF and server-owned read state")

        request = {"routeId": "horus-opening", "expectedRevision": account_preview["revision"]}
        first = owner.call("/api/v1/me/reading-plans", "POST", request)
        repeated = owner.call("/api/v1/me/reading-plans", "POST", request)
        assert first["created"] is True and repeated["created"] is False
        plan_id = first["plan"]["id"]
        assert repeated["plan"]["id"] == plan_id and owner.call("/api/v1/me/reading-plans")["total"] == 1
        saved_path = "/api/v1/me/reading-plans/" + plan_id
        saved = owner.call(saved_path)
        assert not saved["stale"] and saved["plan"]["completedCount"] == 1
        passed("saved-plan natural-key idempotence and reload")

        assert other.call("/api/v1/me/reading-plans")["total"] == 0
        other.call(saved_path, expected=404)
        other.call(saved_path, "DELETE", expected=404)
        owner.call("/api/v1/me/shelf/false-gods", "PUT", {"status": "read", "expectedVersion": 0})
        progressed = owner.call(saved_path)
        assert progressed["plan"]["completedCount"] == 2 and progressed["plan"]["nextWorkId"] == "galaxy-in-flames"
        owner.call("/api/v1/me/shelf/horus-rising", "PUT", {"status": "want", "expectedVersion": first_shelf["version"]})
        assert owner.call(saved_path)["plan"]["nextWorkId"] == "horus-rising"
        passed("cross-account isolation and live bookshelf progress")

        original_snapshot = guest.call("/api/v1/catalog/snapshot")
        original = source_dataset(original_snapshot, "horus-rising")
        changed = copy.deepcopy(original)
        source_id = route["steps"][0]["evidenceIds"][0]
        source = next(item for item in changed["sources"] if item["id"] == source_id)
        source["notes"] = (source.get("notes") or "")[:1800] + " 专用M5验收来源修订标记，测试后恢复。"
        headers = {"X-Admin-Token": admin_token, "Idempotency-Key": "plan-change-" + secrets.token_hex(12)}
        try:
            imported = guest.call("/api/v1/admin/imports", "POST", changed, headers=headers)
            assert imported["created"] == 0 and imported["updated"] + imported["unchanged"] == 1
            # The import contract hashes input array order. Check the actual
            # catalogue effect independently: only this source note may change.
            expected_snapshot = copy.deepcopy(original_snapshot)
            next(item for item in expected_snapshot["sources"] if item["id"] == source_id)["notes"] = source["notes"]
            actual_snapshot = guest.call("/api/v1/catalog/snapshot")
            expected_snapshot.pop("revision")
            actual_snapshot.pop("revision")
            assert actual_snapshot == expected_snapshot
            stale = owner.call(saved_path)
            assert stale["stale"] is True
            assert stale["plan"]["sources"] == saved["plan"]["sources"]
            conflict = owner.call("/api/v1/me/reading-plans", "POST", request, expected=409)
            assert conflict["error"]["code"] == "READING_PLAN_STALE"
            assert guest.call("/api/v1/reading-routes/horus-opening")["revision"] != account_preview["revision"]
        finally:
            restored = guest.call("/api/v1/admin/imports", "POST", original, headers={
                "X-Admin-Token": admin_token, "Idempotency-Key": "plan-restore-" + secrets.token_hex(12)})
            assert restored["created"] == 0 and restored["updated"] + restored["unchanged"] == 1
        assert guest.call("/api/v1/catalog/snapshot") == original_snapshot
        assert guest.call("/api/v1/reading-routes/horus-opening")["revision"] == account_preview["revision"]
        assert owner.call(saved_path)["stale"] is False
        passed("source-only revision invalidation, immutable evidence and exact restore")

        owner.call(saved_path, "DELETE", expected=204)
        owner.call(saved_path, expected=404)
        assert owner.call("/api/v1/me/reading-plans")["total"] == 0
        passed("owned deletion and subsequent not-found state")
        report["passed"] = True
        return 0
    except (AssertionError, RuntimeError, ValueError, urllib.error.URLError, OSError) as error:
        report["errorType"] = type(error).__name__
        report["error"] = "A real reading-plan acceptance condition failed; inspect the named last successful group."
        print(report["error"], flush=True)
        return 1
    finally:
        report["passedGroups"] = len(report["checks"])
        report["expectedGroups"] = 8
        for client in (owner, other):
            if client.csrf:
                try:
                    client.call("/api/v1/auth/logout", "POST", expected=204)
                except (AssertionError, RuntimeError, ValueError, urllib.error.URLError, OSError):
                    report["sessionCleanupCompleted"] = False
        if args.output:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--api", default=os.getenv("LOREATLAS_CATALOGUE_URL", "http://127.0.0.1:18080"))
    parser.add_argument("--web", default=os.getenv("LOREATLAS_WEB_URL", "http://localhost:3000"))
    parser.add_argument("--output", type=Path)
    raise SystemExit(verify(parser.parse_args()))
