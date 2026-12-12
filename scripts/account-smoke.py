#!/usr/bin/env python3
"""Real HTTP account acceptance. Creates two unique accounts; retains their records.

Uses no administrator credential, clears no shared data and writes no credentials,
session tokens, CSRF values or cookie jars to its report. Run against a development
database with the catalogue seed and the configured recommendation service running.
"""
import argparse
from dataclasses import dataclass
import datetime as dt
from http.cookiejar import CookieJar
from http.cookies import SimpleCookie
import json
from pathlib import Path
import secrets
import sys
import urllib.error
import urllib.request
from contract_support import validate_response

ROOT = Path(__file__).resolve().parents[1]
COOKIE_NAME = "loreatlas_session"


class CheckFailure(Exception):
    """A deliberately sanitised assertion failure, safe to put in a test report."""


def require(condition, message):
    if not condition:
        raise CheckFailure(message)


@dataclass
class Reply:
    status: int
    body: object
    headers: object


class Client:
    def __init__(self, base, origin):
        self.base = base.rstrip("/")
        self.origin = origin
        self.cookies = CookieJar()
        self.opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(self.cookies))
        self.csrf = None

    def call(self, method, path, body=None, expected=200, *, send_origin=True,
             origin=None, send_csrf=True, csrf=None, cookie=None):
        headers = {"Accept": "application/json"}
        data = None
        if body is not None:
            data = json.dumps(body).encode("utf-8")
            headers["Content-Type"] = "application/json"
        if method not in ("GET", "HEAD"):
            if send_origin:
                headers["Origin"] = origin if origin is not None else self.origin
            token = csrf if csrf is not None else self.csrf
            if send_csrf and token:
                headers["X-CSRF-Token"] = token
        if cookie is not None:
            headers["Cookie"] = f"{COOKIE_NAME}={cookie}"
        request = urllib.request.Request(self.base + path, data=data, headers=headers, method=method)
        try:
            try:
                response = self.opener.open(request, timeout=25)
            except urllib.error.HTTPError as error:
                response = error
            with response:
                raw = response.read(1_048_577)
                require(len(raw) <= 1_048_576, f"{method} {path}: response exceeded the smoke limit")
                require(response.status == expected,
                        f"{method} {path}: expected HTTP {expected}, received {response.status}")
                require("no-store" in response.headers.get("Cache-Control", "").lower(),
                        f"{method} {path}: missing Cache-Control no-store")
                try:
                    payload = json.loads(raw) if raw else None
                except (UnicodeDecodeError, json.JSONDecodeError):
                    raise CheckFailure(f"{method} {path}: response was not valid JSON") from None
                validate_response("catalogue", method, path, response.status, payload)
                return Reply(response.status, payload, response.headers)
        except CheckFailure:
            raise
        except Exception:
            # Network exceptions can embed request headers; never include their repr.
            raise CheckFailure(f"{method} {path}: HTTP request could not complete") from None

    def accept_session(self, reply, expected_username):
        payload = reply.body
        require(isinstance(payload, dict) and isinstance(payload.get("user"), dict),
                "Authentication did not return an account session")
        require(payload["user"].get("username") == expected_username,
                "Authentication returned the wrong account")
        require(isinstance(payload.get("csrfToken"), str) and bool(payload["csrfToken"]),
                "Authentication omitted its CSRF token")
        require(isinstance(payload.get("expiresAt"), str), "Authentication omitted session expiry")
        self.csrf = payload["csrfToken"]

    def cookie_value(self):
        matching = [item.value for item in self.cookies if item.name == COOKIE_NAME]
        require(len(matching) == 1, "Expected exactly one account cookie")
        return matching[0]

    def shelf(self):
        reply = self.call("GET", "/api/v1/me/shelf")
        require(isinstance(reply.body, dict) and isinstance(reply.body.get("items"), list),
                "Bookshelf response has no item list")
        require(reply.body.get("total") == len(reply.body["items"]), "Bookshelf total is inconsistent")
        return reply.body


def account_credentials():
    return {"username": "smoke_" + secrets.token_hex(8),
            "password": secrets.token_urlsafe(30), "displayName": "HTTP 阅读验收"}


def require_error(reply, code=None):
    body = reply.body
    require(isinstance(body, dict) and isinstance(body.get("error"), dict)
            and isinstance(body.get("requestId"), str), "Error response does not use the API envelope")
    require(isinstance(body["error"].get("code"), str)
            and isinstance(body["error"].get("message"), str), "Error response is missing its code or message")
    if code is not None:
        require(body["error"]["code"] == code, "API returned an unexpected error code")


def shelf_states(shelf):
    return {item["work"]["id"]: item["status"] for item in shelf["items"]}


def main():
    parser = argparse.ArgumentParser(description=__doc__,
        epilog="Creates two random test accounts and a few shelf rows. No shared records are deleted.")
    parser.add_argument("--api", default="http://127.0.0.1:18080")
    parser.add_argument("--origin", default="http://127.0.0.1:3000")
    parser.add_argument("--output", default=str(ROOT / "reports/account-smoke.json"))
    parser.add_argument("--require-secure-cookie", action="store_true",
                        help="Also require Secure; use when exercising an HTTPS deployment.")
    args = parser.parse_args()
    results = []
    created_accounts = 0
    anonymous = Client(args.api, args.origin)
    first = Client(args.api, args.origin)
    second = Client(args.api, args.origin)
    first_credentials, second_credentials = account_credentials(), account_credentials()
    registered = {}

    def check(name, function):
        try:
            detail = function()
            results.append({"name": name, "passed": True, "detail": detail})
            print("PASS", name)
            return True
        except CheckFailure as exc:
            results.append({"name": name, "passed": False, "error": str(exc)})
            print("FAIL", name, str(exc))
        except Exception as exc:
            # Do not serialise arbitrary exceptions that might include session payloads.
            message = "Unexpected local check failure: " + type(exc).__name__
            results.append({"name": name, "passed": False, "error": message})
            print("FAIL", name, message)
        return False

    def anonymous_access_and_origins():
        session = anonymous.call("GET", "/api/v1/auth/session").body
        require(session == {"user": None, "csrfToken": None, "expiresAt": None},
                "Anonymous session response is not empty")
        require_error(anonymous.call("GET", "/api/v1/me/shelf", expected=401))
        login_body = {"username": first_credentials["username"], "password": first_credentials["password"]}
        require_error(anonymous.call("POST", "/api/v1/auth/login", login_body,
                                     expected=403, send_origin=False))
        require_error(anonymous.call("POST", "/api/v1/auth/login", login_body,
                                     expected=403, origin="https://untrusted.example"))
        return {"anonymousShelfStatus": 401, "missingAndUntrustedOriginStatus": 403}

    def register_two_accounts():
        nonlocal created_accounts
        for label, client, account in (("first", first, first_credentials), ("second", second, second_credentials)):
            reply = client.call("POST", "/api/v1/auth/register", account, expected=201)
            created_accounts += 1
            client.accept_session(reply, account["username"])
            registered[label] = reply
            require(client.shelf()["total"] == 0, "A new account unexpectedly inherited a bookshelf")
        return {"createdAccounts": created_accounts, "initialShelvesEmpty": True}

    def cookie_contract():
        parsed = SimpleCookie()
        for header in registered["first"].headers.get_all("Set-Cookie", []):
            parsed.load(header)
        require(COOKIE_NAME in parsed, "Registration did not set an account cookie")
        cookie = parsed[COOKIE_NAME]
        require(bool(cookie["httponly"]), "Account cookie is not HttpOnly")
        require(cookie["samesite"].lower() == "lax", "Account cookie is not SameSite=Lax")
        require(cookie["path"] == "/api/v1", "Account cookie has the wrong path")
        require(not cookie["domain"], "Account cookie must be host-only")
        require(bool(cookie["max-age"] or cookie["expires"]), "Account cookie has no absolute expiry")
        if args.require_secure_cookie:
            require(bool(cookie["secure"]), "HTTPS account cookie is not Secure")
        first.cookie_value()
        return {"httpOnly": True, "sameSite": "Lax", "path": "/api/v1",
                "hostOnly": True, "secureRequired": args.require_secure_cookie}

    def authentication_errors():
        duplicate = {**first_credentials, "username": first_credentials["username"].upper()}
        require_error(anonymous.call("POST", "/api/v1/auth/register", duplicate, expected=409))
        # displayName belongs to registration, not the strict login DTO.
        require_error(anonymous.call("POST", "/api/v1/auth/login", first_credentials, expected=400))
        wrong = {"username": first_credentials["username"], "password": secrets.token_urlsafe(30)}
        require_error(anonymous.call("POST", "/api/v1/auth/login", wrong, expected=401))
        require(anonymous.call("GET", "/api/v1/auth/session").body["user"] is None,
                "A failed login unexpectedly authenticated the client")
        return {"duplicateNormalizedUsernameStatus": 409, "unknownLoginFieldStatus": 400,
                "incorrectPasswordStatus": 401}

    def private_write_guards():
        path = "/api/v1/me/shelf/horus-rising"
        body = {"status": "read", "expectedVersion": 0}
        for overrides in ({"send_origin": False}, {"origin": "https://untrusted.example"},
                          {"send_csrf": False}, {"csrf": secrets.token_urlsafe(24)}):
            require_error(first.call("PUT", path, body, expected=403, **overrides))
        require(first.shelf()["total"] == 0, "A rejected write modified the bookshelf")
        return {"missingOrigin": 403, "foreignOrigin": 403, "missingCsrf": 403, "invalidCsrf": 403}

    def isolation_and_versions():
        original = first.call("PUT", "/api/v1/me/shelf/horus-rising",
                              {"status": "read", "expectedVersion": 0}).body
        require(second.shelf()["total"] == 0, "One account saw another account's shelf")
        second.call("PUT", "/api/v1/me/shelf/false-gods", {"status": "reading", "expectedVersion": 0})
        require(shelf_states(first.shelf()) == {"horus-rising": "read"}, "First account shelf was contaminated")
        require(shelf_states(second.shelf()) == {"false-gods": "reading"}, "Second account shelf was contaminated")
        require_error(first.call("PUT", "/api/v1/me/shelf/horus-rising",
                                 {"status": "want", "expectedVersion": 0}, expected=409), "VERSION_CONFLICT")
        unchanged = first.shelf()["items"][0]
        require(unchanged["status"] == "read" and unchanged["version"] == original["version"],
                "A stale write changed the record or version")
        return {"separateOwners": True, "staleWriteStatus": 409, "rejectedWriteUnchanged": True}

    def import_preservation_and_idempotence():
        body = {"items": [{"workId": "horus-rising", "status": "want"},
                          {"workId": "false-gods", "status": "want"}]}
        initial = first.call("POST", "/api/v1/me/shelf/import", body).body
        repeated = first.call("POST", "/api/v1/me/shelf/import", body).body
        require(initial == {"created": 1, "preserved": 1, "total": 2}, "Initial import counts are incorrect")
        require(repeated == {"created": 0, "preserved": 2, "total": 2}, "Repeated import created duplicates")
        require(shelf_states(first.shelf()) == {"horus-rising": "read", "false-gods": "want"},
                "Import overwrote an existing server status")
        require(shelf_states(second.shelf()) == {"false-gods": "reading"}, "Import changed a different account")
        return {"initialCreated": 1, "repeatCreated": 0, "serverStatusPreserved": True}

    def server_read_exclusions():
        reply = first.call("POST", "/api/v1/me/recommendations", {
            "query": "30K 小说", "limit": 5, "excludeRead": True, "excludeWorkIds": ["false-gods"],
        }).body
        require({"horus-rising", "false-gods"}.issubset(set(reply["constraints"]["excludeWorkIds"])),
                "Recommendation did not merge server read state and explicit exclusions")
        require(bool(reply["items"]), "Recommendation smoke unexpectedly produced no remaining candidates")
        require(all(item["work"]["id"] not in {"horus-rising", "false-gods"} for item in reply["items"]),
                "An excluded work was recommended")
        require(all(item["work"]["category"] == "30k" for item in reply["items"]),
                "Recommendation relaxed the category constraint")
        # Only these two seeded works have a sourced Horus relation. Excluding both
        # must keep the precise entity query empty, even though other 30K works exist.
        precise = first.call("POST", "/api/v1/me/recommendations", {
            "query": "30K 荷鲁斯", "limit": 5, "excludeRead": True, "excludeWorkIds": ["false-gods"],
        }).body
        require(precise["constraints"]["category"] == "30k"
                and precise["constraints"]["entityId"] == "horus-lupercal",
                "Precise recommendation did not retain its category and entity constraints")
        require(precise["items"] == [], "Precise recommendation silently relaxed an empty result")
        other = second.call("POST", "/api/v1/me/recommendations", {
            "query": "30K 荷鲁斯", "limit": 5, "excludeRead": True,
        }).body
        require("horus-rising" not in other["constraints"]["excludeWorkIds"],
                "Recommendations used another account's read history")
        require(any(item["work"]["id"] == "horus-rising" for item in other["items"]),
                "The other account could not receive the available work")
        return {"serverAndExplicitExclusionsMerged": True, "preciseEmptyWasNotRelaxed": True,
                "recommendationOwnersIsolated": True}

    def rotation_revocation_and_relogin():
        old_cookie = first.cookie_value()
        fresh = first.call("POST", "/api/v1/auth/login", {
            "username": first_credentials["username"], "password": first_credentials["password"],
        })
        first.accept_session(fresh, first_credentials["username"])
        active_cookie = first.cookie_value()
        require(active_cookie != old_cookie, "Login did not rotate the account cookie")
        replay = Client(args.api, args.origin)
        require_error(replay.call("GET", "/api/v1/me/shelf", expected=401, cookie=old_cookie))
        require(first.shelf()["total"] == 2, "Login rotation lost the server bookshelf")
        first.call("POST", "/api/v1/auth/logout", expected=204)
        require(not any(item.name == COOKIE_NAME for item in first.cookies), "Logout did not clear the cookie")
        require_error(replay.call("GET", "/api/v1/me/shelf", expected=401, cookie=active_cookie))
        require(first.call("GET", "/api/v1/auth/session").body["user"] is None,
                "Logged-out client retained an authenticated session")
        independent = Client(args.api, args.origin)
        relogin = independent.call("POST", "/api/v1/auth/login", {
            "username": first_credentials["username"], "password": first_credentials["password"],
        })
        independent.accept_session(relogin, first_credentials["username"])
        require(shelf_states(independent.shelf()) == {"horus-rising": "read", "false-gods": "want"},
                "Independent login did not recover the persisted shelf")
        independent.call("POST", "/api/v1/auth/logout", expected=204)
        second.call("POST", "/api/v1/auth/logout", expected=204)
        return {"rotatedCookieRevoked": True, "loggedOutCookieRevoked": True,
                "independentLoginRecoveredShelf": True}

    check("anonymous_access_and_origin_guards", anonymous_access_and_origins)
    ready = check("register_independent_accounts", register_two_accounts)
    protected_checks = [
        ("http_only_cookie_contract", cookie_contract),
        ("authentication_error_contracts", authentication_errors),
        ("private_write_origin_and_csrf_guards", private_write_guards),
        ("account_isolation_and_optimistic_concurrency", isolation_and_versions),
        ("import_preserves_state_and_repeats", import_preservation_and_idempotence),
        ("server_owned_recommendation_exclusions", server_read_exclusions),
        ("session_rotation_revocation_and_relogin", rotation_revocation_and_relogin),
    ]
    for name, function in protected_checks:
        if ready:
            check(name, function)
        else:
            results.append({"name": name, "passed": False, "skipped": True,
                            "error": "Account setup did not complete"})
    report = {
        "checkedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
        "kind": "real-local-account-http-smoke",
        "sideEffects": {"createdAccounts": created_accounts, "retainedTestData": True,
                        "note": "Unique development accounts and shelf rows remain; no shared data was deleted."},
        "results": results,
        "passed": all(item["passed"] for item in results),
    }
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
