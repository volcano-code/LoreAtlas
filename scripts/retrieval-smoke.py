#!/usr/bin/env python3
"""Acceptance of real PostgreSQL/Java/Python M4 HTTP paths; no seeded mock server."""

from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import math
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

from contract_support import validate_response

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from evaluation.metrics import check_constraints

STRATEGIES = ["baseline", "bm25", "hybrid", "rerank", "agent"]


def origin(value: str) -> str:
    parsed = urllib.parse.urlsplit(value)
    if (parsed.scheme not in {"http", "https"} or not parsed.hostname or parsed.username
            or parsed.password or parsed.query or parsed.fragment or parsed.path not in {"", "/"}):
        raise argparse.ArgumentTypeError("Use a bare HTTP service origin without credentials")
    return value.rstrip("/")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--api", type=origin, default="http://127.0.0.1:18080")
    parser.add_argument("--agent", type=origin, default="http://127.0.0.1:18081")
    parser.add_argument("--output", default=str(ROOT / "reports/retrieval-smoke-m4.json"))
    args = parser.parse_args()
    results: list[dict[str, Any]] = []
    requests: list[dict[str, Any]] = []
    snapshot: dict[str, Any] | None = None
    capabilities: dict[str, Any] | None = None

    def call(service: str, path: str, body: dict[str, Any] | None = None,
             expected: int = 200) -> tuple[dict[str, Any], dict[str, str]]:
        base = args.api if service == "catalogue" else args.agent
        encoded = json.dumps(body).encode() if body is not None else None
        method = "POST" if encoded is not None else "GET"
        request = urllib.request.Request(base + path, data=encoded, method=method,
                                        headers={"Content-Type": "application/json"})
        start = time.perf_counter_ns()
        try:
            response = urllib.request.urlopen(request, timeout=20)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            raw = response.read(4 * 1024 * 1024 + 1)
            assert len(raw) <= 4 * 1024 * 1024, "Response exceeded the bounded snapshot limit"
            status = response.status
            headers = {key.lower(): value for key, value in response.headers.items()}
            requests.append({"service": service, "method": method,
                             "path": urllib.parse.urlsplit(path).path, "status": status,
                             "wallMs": round((time.perf_counter_ns() - start) / 1_000_000, 3)})
            assert status == expected, f"Unexpected HTTP status {status} for {method} {path}"
            payload = json.loads(raw)
        validate_response(service, method, path, status, payload)
        return payload, headers

    def ensure_snapshot() -> dict[str, Any]:
        nonlocal snapshot
        if snapshot is None:
            snapshot, _ = call("catalogue", "/api/v1/catalog/snapshot")
        return snapshot

    def ensure_policy() -> dict[str, Any]:
        nonlocal capabilities
        if capabilities is None:
            capabilities, _ = call("agent", "/v1/capabilities")
        # This acceptance command never starts a paid/provider run inadvertently.
        assert capabilities["planner"] == "policy", "Runtime acceptance requires policy mode"
        assert capabilities["llmConfigured"] is False, "Runtime acceptance requires no model provider"
        return capabilities

    def recommend(request: dict[str, Any]) -> dict[str, Any]:
        ensure_policy()
        result, _ = call("agent", "/v1/recommendations", request)
        strategy = request.get("strategy", "baseline")
        assert result["strategy"] == strategy, "Returned strategy differs from the request"
        expected_mode = ("catalogue_workflow" if strategy == "baseline" else
                         "adaptive_catalogue" if strategy == "agent" else "hybrid_retrieval")
        assert result["mode"] == expected_mode, "Strategy mode is not truthful"
        execution = result["execution"]
        assert execution["planner"] == ("policy" if strategy == "agent" else "fixed"), \
            "Planner telemetry differs from the actual configured execution"
        assert execution["modelCalls"] == 0 and execution["vectorUsed"] is False, \
            "Offline policy must not claim model or vector execution"
        assert 0 <= result["toolCalls"] <= 8, "Catalogue HTTP budget exceeded"
        assert result["elapsedMs"] >= 0, "Invalid elapsed time"
        trace = result["trace"]
        assert trace and [step["sequence"] for step in trace] == list(range(1, len(trace) + 1)), \
            "Missing or out-of-order execution trace"
        assert all(step["status"] in {"completed", "skipped", "blocked"}
                   and step["elapsedMs"] >= 0 and isinstance(step["detail"], str)
                   for step in trace), "Invalid trace fields"
        if strategy != "baseline" and result["toolCalls"]:
            assert execution["corpusRevision"] == ensure_snapshot()["revision"], \
                "Python did not execute against the current Java snapshot"
        for item in result["items"]:
            scores = item.get("retrieval")
            if scores:
                assert all(isinstance(scores[key], (int, float)) and math.isfinite(scores[key])
                           and scores[key] >= 0
                           for key in ("bm25Score", "rrfScore", "featureScore")), \
                    "Ranking scores must be finite nonnegative signals"
        return result

    def constrained(result: dict[str, Any], category: str, entity: str | None = None,
                    chinese: bool = False, exclude: list[str] | None = None,
                    limit: int = 3) -> None:
        case = {"expectedConstraints": {"category": category, "entityId": entity,
                "chineseOnly": chinese, "excludeWorkIds": exclude or [], "maxItems": limit}}
        assert not check_constraints(case, result, ensure_snapshot()), \
            "A returned work violates the live snapshot, evidence or hard constraints"

    def health_and_capabilities() -> dict[str, Any]:
        health, _ = call("catalogue", "/api/v1/health")
        agent_health, _ = call("agent", "/health")
        assert health["status"] == agent_health["status"] == "ok", "Service is not healthy"
        assert health["profile"] == "postgresql", "This smoke must use the real PostgreSQL profile"
        cap = ensure_policy()
        assert cap["defaultStrategy"] == "baseline", "API backward-compatible default changed"
        assert cap["strategies"] == STRATEGIES, "The five strategies are not advertised"
        assert cap["metadataOnly"] is True and cap["denseRetrieval"] is False, "Capabilities overclaim"
        assert cap["reranker"] == "feature", "Reranker must be accurately labeled"
        assert cap["maxToolCalls"] == 8 and cap["maxModelCalls"] == 3, "Unexpected execution budgets"
        return {"profile": health["profile"], "capabilities": cap}

    def atomic_snapshot() -> dict[str, Any]:
        nonlocal snapshot
        first, headers = call("catalogue", "/api/v1/catalog/snapshot")
        second, _ = call("catalogue", "/api/v1/catalog/snapshot")
        stats, _ = call("catalogue", "/api/v1/catalog/stats")
        legacy, _ = call("catalogue", "/api/v1/works?limit=100")
        assert first == second, "Unchanged catalogue reads changed the snapshot"
        assert re.fullmatch(r"[0-9a-f]{64}", first["revision"]), "Revision is not a SHA-256"
        assert first["complete"] is True and first["total"] == len(first["works"]) \
            == stats["totalWorks"], "Snapshot was truncated or disagrees with live stats"
        assert "no-store" in headers.get("cache-control", ""), "Snapshot must not be cached"
        assert headers.get("x-request-id"), "Snapshot omitted request identification"
        assert first["datasetVersion"] == stats["datasetVersion"], "Snapshot metadata version differs"
        # Acceptance seed fits one legacy page; public legacy hydration must be the
        # same data used by the new retrieval path, not a different catalogue.
        assert {w["id"]: w for w in first["works"]} == {w["id"]: w for w in legacy["items"]}, \
            "Legacy catalogue and snapshot do not expose the same hydrated works"
        for work in first["works"]:
            assert not work["siteReadable"], "Unexpected full-text availability claim"
            assert all(all(key in relation for key in ("name", "englishName", "type"))
                       for relation in work["entities"]), "Snapshot relations are not hydrated"
        assert all(source["permissions"]["metadata"] is True
                   and not any(source["permissions"][key]
                               for key in ("embedding", "llmContext", "fullText"))
                   for source in first["sources"]), "Metadata source permissions changed"
        snapshot = first
        return {"revision": first["revision"], "works": first["total"],
                "entities": len(first["entities"]), "sources": len(first["sources"]),
                "stableRead": True, "legacyHydrationMatches": True}

    def all_strategies() -> dict[str, Any]:
        outputs = {}
        for strategy in STRATEGIES:
            result = recommend({"query": "30K 荷鲁斯，只要中文，最多一本", "category": "30k",
                                "excludeWorkIds": ["horus-rising"], "limit": 5,
                                "strategy": strategy})
            constrained(result, "30k", "horus-lupercal", True, ["horus-rising"], 1)
            assert len(result["items"]) == 1, "Known remaining constrained candidate was missed"
            assert result["items"][0]["work"]["id"] == "false-gods", "Unexpected remaining work"
            outputs[strategy] = {"workIds": [i["work"]["id"] for i in result["items"]],
                                 "toolCalls": result["toolCalls"], "execution": result["execution"]}
        return outputs

    def lexical_fields() -> dict[str, Any]:
        returned = {}
        for strategy in ("bm25", "hybrid", "rerank"):
            result = recommend({"query": "Plague Garden Josh Reynolds", "category": "aos",
                                "strategy": strategy, "limit": 3})
            constrained(result, "aos")
            assert result["items"] and result["items"][0]["work"]["id"] == "plague-garden", \
                "A title-and-author query did not retrieve its known book first"
            returned[strategy] = [item["work"]["id"] for item in result["items"]]
        return returned

    def unknown_and_chinese_empty() -> dict[str, Any]:
        count = 0
        for strategy in STRATEGIES:
            for request in ({"query": "40K 未收录的水晶树懒星团", "category": "40k"},
                            {"query": "40K 艾森霍恩，只要中文", "category": "40k"}):
                result = recommend({**request, "strategy": strategy})
                assert result["items"] == [], "Unsupported content or Chinese constraint was broadened"
                assert result["warnings"], "Empty results must explain their limitation"
                assert result["execution"]["stopReason"] in {"no_match", "clarification"}, \
                    "Empty results have an incorrect terminal state"
                count += 1
        return {"emptyChecks": count, "noSilentBroadening": True}

    def conditional_policy() -> dict[str, Any]:
        paths = []
        for request in ({"query": "City of the Damned", "category": "fantasy", "limit": 1},
                        {"query": "AOS 高崔克", "category": "aos", "limit": 5}):
            result = recommend({**request, "strategy": "agent"})
            constrained(result, request["category"], limit=request["limit"])
            assert result["items"], "Policy did not return existing catalogue candidates"
            paths.append(result["execution"]["retrievals"])
        assert paths[0] != paths[1], "Policy execution did not adapt to observed candidate counts"
        return {"observedPaths": paths, "planner": "policy", "modelCalls": 0}

    def clarification_and_contracts() -> dict[str, Any]:
        conflict = recommend({"query": "30K 小说", "category": "40k", "strategy": "agent"})
        negative = recommend({"query": "30K 不要荷鲁斯", "strategy": "rerank"})
        for result in (conflict, negative):
            assert not result["items"] and result["execution"]["stopReason"] == "clarification", \
                "Ambiguous or negated input must request clarification"
            assert result["toolCalls"] == 0, "Parse-time clarification consumed catalogue tools"
        bad, _ = call("agent", "/v1/recommendations", {"query": "30K", "strategy": "made-up"}, 422)
        assert bad["error"], "Invalid strategy did not return the error contract"
        default = recommend({"query": "30K 荷鲁斯"})
        assert default["strategy"] == "baseline", "Omitting strategy changed the legacy default"
        return {"clarificationBeforeTools": True, "invalidStrategyStatus": 422,
                "legacyDefault": "baseline"}

    def final_snapshot_unchanged() -> dict[str, Any]:
        final, _ = call("catalogue", "/api/v1/catalog/snapshot")
        assert final == ensure_snapshot(), "Read-only recommendation tests changed the catalogue"
        return {"revision": final["revision"], "readOnly": True}

    for name, operation in (
        ("postgresql_health_and_truthful_capabilities", health_and_capabilities),
        ("stable_complete_hydrated_snapshot", atomic_snapshot),
        ("five_strategies_preserve_hard_constraints", all_strategies),
        ("multi_field_lexical_retrieval", lexical_fields),
        ("unknown_and_unverified_chinese_stay_empty", unknown_and_chinese_empty),
        ("policy_path_depends_on_candidates", conditional_policy),
        ("clarification_invalid_strategy_and_legacy_default", clarification_and_contracts),
        ("read_only_catalogue_preserved", final_snapshot_unchanged),
    ):
        try:
            detail = operation()
            results.append({"name": name, "passed": True, "detail": detail})
            print("PASS", name, flush=True)
        except Exception as exc:  # noqa: BLE001 - finish all acceptance checks with sanitized failures.
            # HTTP transport exception strings can include complete requests.
            # Every assertion above is an explicit safe message, without payloads.
            message = str(exc) if isinstance(exc, AssertionError) else "The HTTP acceptance operation did not complete"
            results.append({"name": name, "passed": False, "errorType": type(exc).__name__,
                            "error": message})
            print("FAIL", name, message, flush=True)
    report = {"kind": "real-postgresql-http-retrieval-acceptance",
              "checkedAt": dt.datetime.now(dt.UTC).isoformat(),
              "scriptSha256": hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              "results": results, "requests": requests,
              "passed": all(result["passed"] for result in results),
              "limitations": "Runtime connectivity and contract acceptance only; not a retrieval-quality or production-latency benchmark."}
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
