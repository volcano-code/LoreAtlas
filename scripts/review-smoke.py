#!/usr/bin/env python3
"""Exercise the real M3 correction/review API against a development catalogue.

Requires LOREATLAS_ADMIN_TOKEN. Creates two random accounts and retained review
records, temporarily changes only a clearly labelled test search alias, and restores
the original work in a finally block. Do not run against a public production site.
No credentials, session values, cookie jars or proposal text enter the report.
"""
import argparse
from dataclasses import dataclass
import datetime as dt
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import secrets
import sys
import urllib.error
import urllib.request

from contract_support import validate_response

ROOT = Path(__file__).resolve().parents[1]
WORK_FIELDS = {"id", "title", "chineseTitle", "chineseTitleStatus", "category", "author",
               "series", "sequence", "kind", "year", "intro", "introStatus", "aliases",
               "verifiedChinese", "siteReadable", "sourceIds", "entities", "editions"}


class CheckFailure(Exception):
    """Only deliberately sanitised messages are written to reports."""


def require(condition, message):
    if not condition:
        raise CheckFailure(message)


@dataclass
class Reply:
    status: int
    body: object


class Client:
    def __init__(self, base, origin):
        self.base = base.rstrip("/")
        self.origin = origin
        self.csrf = None
        self.cookies = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))

    def call(self, method, path, body=None, expected=200, *, csrf=True, origin=None,
             admin=None, key=None):
        headers = {"Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if method not in {"GET", "HEAD"}:
            headers["Origin"] = self.origin if origin is None else origin
            if csrf and self.csrf:
                headers["X-CSRF-Token"] = self.csrf
        if admin is not None:
            headers["X-Admin-Token"] = admin
        if key is not None:
            headers["Idempotency-Key"] = key
        request = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            try:
                response = self.opener.open(request, timeout=25)
            except urllib.error.HTTPError as error:
                response = error
            with response:
                raw = response.read(1_048_577)
                require(len(raw) <= 1_048_576, "Response exceeded the acceptance payload limit")
                require(response.status == expected,
                        f"{method} {path}: expected HTTP {expected}, received {response.status}")
                require("no-store" in response.headers.get("Cache-Control", "").lower(),
                        "Response omitted Cache-Control no-store")
                try:
                    payload = json.loads(raw) if raw else None
                except (UnicodeDecodeError, json.JSONDecodeError):
                    raise CheckFailure("Response was not valid JSON") from None
                validate_response("catalogue", method, path, response.status, payload)
                return Reply(response.status, payload)
        except CheckFailure:
            raise
        except Exception:
            raise CheckFailure(f"{method} {path}: HTTP request did not complete") from None

    def register(self):
        credentials = {"username": "review_" + secrets.token_hex(8),
                       "password": secrets.token_urlsafe(30), "displayName": "纠错验收"}
        reply = self.call("POST", "/api/v1/auth/register", credentials, expected=201).body
        require(isinstance(reply.get("csrfToken"), str) and bool(reply["csrfToken"]),
                "Registration omitted its CSRF token")
        self.csrf = reply["csrfToken"]


def error_code(reply, expected):
    require(isinstance(reply.body, dict) and isinstance(reply.body.get("error"), dict)
            and isinstance(reply.body.get("requestId"), str), "Missing standard error envelope")
    require(reply.body["error"].get("code") == expected, "Unexpected API error code")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--api", default="http://127.0.0.1:18080")
    parser.add_argument("--origin", default="http://127.0.0.1:3000")
    parser.add_argument("--work-id", default="horus-rising")
    parser.add_argument("--output", default=str(ROOT / "reports/review-smoke.json"))
    args = parser.parse_args()
    token = os.environ.get("LOREATLAS_ADMIN_TOKEN")
    results = []
    anonymous, first, second = (Client(args.api, args.origin) for _ in range(3))
    context_path = f"/api/v1/works/{args.work_id}/review-context"
    history_path = f"/api/v1/works/{args.work_id}/history"
    private_path = "/api/v1/me/corrections"
    admin_path = "/api/v1/admin/corrections"
    original = None
    original_context = None
    original_stats = None
    original_entities = None
    pending_ids = set()
    registered = []
    changed = False
    marker = "__M3_HTTP_ACCEPTANCE_" + secrets.token_hex(6) + "__"

    def check(name, fn):
        try:
            detail = fn()
            results.append({"name": name, "passed": True, "detail": detail})
            print("PASS", name)
            return True
        except CheckFailure as exc:
            message = str(exc)
        except Exception as exc:
            message = "Unexpected local check failure: " + type(exc).__name__
        results.append({"name": name, "passed": False, "error": message})
        print("FAIL", name, message)
        return False

    def proposal(context, suffix):
        return {"workId": args.work_id, "baseRevision": context["baseRevision"],
                "changes": {"aliases": [*context["values"]["aliases"], marker + suffix]},
                "reason": "自动化验收临时检索别名，不代表新增书目事实；测试结束后恢复。",
                "evidence": [{"sourceId": context["sources"][0]["id"],
                              "locator": "验收测试：现有来源链接",
                              "note": "仅校验来源快照和审核流程；该临时别名不是书目事实。"}]}

    def submit(body, key=None):
        item = first.call("POST", private_path, body, expected=201,
                          key=key or secrets.token_hex(16)).body
        pending_ids.add(item["id"])
        return item

    def review(item_id, decision, note, expected=200):
        reply = anonymous.call("POST", f"{admin_path}/{item_id}/review",
                               {"decision": decision, "note": note}, expected=expected, admin=token)
        if expected == 200:
            pending_ids.discard(item_id)
        return reply

    def preflight():
        nonlocal original, original_context, original_stats, original_entities
        require(isinstance(token, str) and len(token) >= 32,
                "LOREATLAS_ADMIN_TOKEN must be explicitly configured for review acceptance")
        original = anonymous.call("GET", f"/api/v1/works/{args.work_id}").body
        original_context = anonymous.call("GET", context_path).body
        original_stats = anonymous.call("GET", "/api/v1/catalog/stats").body
        original_entities = anonymous.call("GET", "/api/v1/entities").body["items"]
        require(len(original_context["baseRevision"]) == 64, "Revision is not a SHA-256 fingerprint")
        require(bool(original_context["sources"]), "Work has no evidence source")
        require(set(original_context["values"]) == {"title", "author", "series", "year", "intro", "aliases"},
                "Review context exposes an unexpected editable field")
        anonymous.call("GET", admin_path, admin=token)
        anonymous.call("GET", "/api/v1/works/missing-review-work/history", expected=404)
        return {"fingerprintLength": 64, "unknownWorkStatus": 404, "adminConfigured": True}

    def ownership_and_guards():
        anonymous.call("GET", private_path, expected=401)
        anonymous.call("GET", admin_path, expected=401)
        for client in (first, second):
            client.register()
            registered.append(client)
            require(client.call("GET", private_path).body["total"] == 0, "New account inherited proposals")
        body = proposal(original_context, "guard")
        first.call("POST", private_path, body, expected=403, csrf=False, key=secrets.token_hex(16))
        first.call("POST", private_path, body, expected=403,
                   origin="https://untrusted.example", key=secrets.token_hex(16))
        first.call("GET", admin_path, expected=401)
        return {"anonymousStatus": 401, "accountHasNoAdminRole": True,
                "missingCsrfStatus": 403, "untrustedOriginStatus": 403}

    def input_validation():
        body = proposal(original_context, "invalid")
        invalid = [
            {**body, "changes": {"siteReadable": True}},
            {**body, "changes": {"year": "2006"}},
            {**body, "changes": {"title": original_context["values"]["title"]}},
            {**body, "evidence": [{**body["evidence"][0], "sourceId": "not-a-linked-source"}]},
            {**body, "evidence": []},
        ]
        for invalid_body in invalid:
            error_code(first.call("POST", private_path, invalid_body, expected=422,
                                  key=secrets.token_hex(16)), "VALIDATION_ERROR")
        require(first.call("GET", private_path).body["total"] == 0,
                "Validation failure created a proposal")
        return {"rejectedRightsEdit": True, "strictTypes": True, "noOpRejected": True,
                "linkedEvidenceRequired": True, "invalidWritesCreated": 0}

    def submit_replay_and_isolation():
        body = proposal(original_context, "approved")
        key = secrets.token_hex(16)
        item = submit(body, key)
        replay = first.call("POST", private_path, body, expected=201, key=key).body
        require(item == replay, "Submission replay did not return the same proposal")
        changed_body = {**body, "reason": body["reason"] + " Changed payload."}
        error_code(first.call("POST", private_path, changed_body, expected=409, key=key),
                   "IDEMPOTENCY_CONFLICT")
        first.call("GET", f"{private_path}/{item['id']}")
        second.call("GET", f"{private_path}/{item['id']}", expected=404)
        require(second.call("GET", private_path).body["total"] == 0, "Another owner saw the proposal")
        require(first.call("GET", private_path).body["total"] == 1, "Replay created another proposal")
        require(item["evidence"][0]["source"] == original_context["sources"][0],
                "Evidence did not retain the complete source snapshot")
        state["approved"] = item
        return {"sameReplayId": True, "payloadConflictStatus": 409,
                "otherOwnerDetailStatus": 404, "sourceSnapshotRetained": True}

    def approval_and_public_history():
        nonlocal changed
        item = state["approved"]
        path = f"{admin_path}/{item['id']}/review"
        first.call("POST", path, {"decision": "approve", "note": "Forbidden account approval"}, expected=401)
        anonymous.call("POST", path, {"decision": "approve", "note": "Forbidden token approval"},
                       expected=401, admin="invalid-administrator-token-for-review-acceptance")
        detail = anonymous.call("GET", f"{admin_path}/{item['id']}", admin=token).body
        require(detail["stale"] is False, "Fresh proposal was reported stale")
        note = "验收测试批准临时检索别名；随后恢复原始书目。"
        approved = review(item["id"], "approve", note).body
        changed = True
        require(approved["status"] == "approved" and approved["reviewedAt"], "Approval was not recorded")
        require(review(item["id"], "approve", note).body == approved, "Review replay changed the result")
        error_code(review(item["id"], "reject", note, expected=409), "CORRECTION_REVIEWED")
        current = anonymous.call("GET", f"/api/v1/works/{args.work_id}").body
        require(sorted(current["aliases"]) == sorted(item["changes"]["aliases"]),
                "Approved changes were not applied to the catalogue")
        require(current["editions"] == original["editions"]
                and current["siteReadable"] == original["siteReadable"]
                and current["verifiedChinese"] == original["verifiedChinese"],
                "Review modified edition or permission-derived state")
        history = anonymous.call("GET", history_path + "?limit=50").body
        public = next((row for row in history["items"] if row["id"] == item["id"]), None)
        require(public is not None, "Approved change is absent from public history")
        require(set(public) == {"id", "workId", "previousValues", "changes", "evidence", "reviewedAt"},
                "Public history exposed private proposal fields")
        encoded = json.dumps(public, ensure_ascii=False)
        require(item["reason"] not in encoded and note not in encoded, "Private review text leaked publicly")
        require(public["evidence"] == item["evidence"], "Public evidence differs from the approved snapshot")
        return {"catalogueUpdated": True, "publicAuditRecorded": True,
                "privateReasonAndReviewNoteOmitted": True, "repeatReviewSafe": True}

    def stale_approval_and_rejection():
        context = anonymous.call("GET", context_path).body
        winner = submit(proposal(context, "winner"))
        stale = submit(proposal(context, "stale"))
        review(winner["id"], "approve", "并发状态验收：应用第一个提案，后续恢复。")
        before = anonymous.call("GET", context_path).body
        detail = anonymous.call("GET", f"{admin_path}/{stale['id']}", admin=token).body
        require(detail["stale"] is True, "Changed catalogue did not invalidate the old proposal")
        error_code(review(stale["id"], "approve", "该过期提案不应被通过。", expected=409), "CORRECTION_STALE")
        error_code(first.call("POST", private_path, proposal(context, "stale-submit"),
                              expected=409, key=secrets.token_hex(16)), "CORRECTION_STALE")
        rejected = review(stale["id"], "reject", "当前书目已变化，拒绝旧提案。查询依据后可重新提交。").body
        require(rejected["status"] == "rejected", "Stale proposal could not be rejected")
        require(anonymous.call("GET", context_path).body == before, "Rejection changed the catalogue")
        ids = {row["id"] for row in anonymous.call("GET", history_path + "?limit=50").body["items"]}
        require(winner["id"] in ids and stale["id"] not in ids, "Rejected proposal appeared in public history")
        return {"staleApproveStatus": 409, "staleSubmitStatus": 409,
                "staleRejectionAllowed": True, "rejectionChangedCatalogue": False}

    def paging_and_body_limits():
        first.call("GET", private_path + "?limit=0", expected=422)
        first.call("GET", private_path + "?status=unknown", expected=422)
        anonymous.call("GET", admin_path + "?offset=10001", expected=422, admin=token)
        anonymous.call("GET", history_path + "?limit=51", expected=422)
        body = proposal(anonymous.call("GET", context_path).body, "oversize")
        error_code(first.call("POST", private_path, {**body, "reason": "x" * 33000},
                              expected=413, key=secrets.token_hex(16)), "PAYLOAD_TOO_LARGE")
        error_code(anonymous.call("POST", f"{admin_path}/{state['approved']['id']}/review",
                                  {"decision": "reject", "note": "x" * 17000},
                                  expected=413, admin=token), "PAYLOAD_TOO_LARGE")
        page_one = first.call("GET", private_path + "?limit=1&offset=0").body
        page_two = first.call("GET", private_path + "?limit=1&offset=1").body
        require(page_one["total"] == page_two["total"] == 3, "Proposal count changed during pagination")
        require(page_one["items"][0]["id"] != page_two["items"][0]["id"], "Pagination repeated an item")
        return {"invalidPageStatus": 422, "submitBodyLimit": 32768,
                "reviewBodyLimit": 16384, "distinctPages": True}

    def cleanup():
        failures = []
        for item_id in list(pending_ids):
            try:
                current = anonymous.call("GET", f"{admin_path}/{item_id}", admin=token).body["correction"]
                if current["status"] == "pending":
                    review(item_id, "reject", "自动化验收结束，关闭未完成测试提案。")
            except Exception:
                failures.append("A pending test proposal could not be closed")
        if original is not None and original_context is not None and original_stats is not None:
            try:
                current = anonymous.call("GET", context_path).body
                if changed or current["baseRevision"] != original_context["baseRevision"]:
                    entity_ids = {relation["entityId"] for relation in original["entities"]}
                    restored_work = {key: value for key, value in original.items() if key in WORK_FIELDS}
                    restored_work["entities"] = [
                        {key: relation[key] for key in ("entityId", "role", "reviewStatus", "evidenceIds")}
                        for relation in original["entities"]
                    ]
                    dataset = {"schemaVersion": 1, "datasetVersion": original_stats["datasetVersion"],
                               "sources": original["sources"],
                               "entities": [item for item in original_entities if item["id"] in entity_ids],
                               "works": [restored_work]}
                    anonymous.call("POST", "/api/v1/admin/imports", dataset, admin=token,
                                   key="review-restore-" + secrets.token_hex(16))
                restored = anonymous.call("GET", context_path).body
                require(restored == original_context, "The original work and source fingerprint were not restored")
                require(anonymous.call("GET", "/api/v1/catalog/stats").body == original_stats,
                        "Catalogue counts or dataset version changed after restoration")
            except CheckFailure as exc:
                failures.append(str(exc))
            except Exception:
                failures.append("The original catalogue work could not be restored")
        for client in registered:
            try:
                client.call("POST", "/api/v1/auth/logout", expected=204)
            except Exception:
                failures.append("A test session could not be logged out")
        require(not failures, "; ".join(failures))
        return {"originalWorkAndSourcesRestored": original is not None,
                "sessionsLoggedOut": len(registered), "testAccountsRetained": len(registered),
                "immutableReviewRecordsRetained": True}

    state = {}
    try:
        checks = [("public context and review preflight", preflight),
                  ("account ownership and write guards", ownership_and_guards),
                  ("field whitelist and evidence validation", input_validation),
                  ("submission replay and owner isolation", submit_replay_and_isolation),
                  ("approval updates catalogue and private-safe history", approval_and_public_history),
                  ("stale proposals cannot overwrite newer catalogue", stale_approval_and_rejection),
                  ("pagination and bounded request bodies", paging_and_body_limits)]
        for name, fn in checks:
            if not check(name, fn):
                break
    finally:
        check("restore catalogue and close test sessions", cleanup)
        report = {"milestone": "M3", "checkedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
                  "passed": len(results) == 8 and all(item["passed"] for item in results),
                  "checks": results, "checkCount": len(results),
                  "notes": ["Real HTTP requests; no mocked catalogue or review API.",
                            "Random test accounts and immutable review history are retained.",
                            "Only temporary, explicitly labelled search aliases were proposed.",
                            "The original work and source fingerprint are verified after restoration."]}
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
