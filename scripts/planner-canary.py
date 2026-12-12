#!/usr/bin/env python3
"""Verify an explicitly configured planner through the running agent, without storing content.

Run with the agent's Python environment (httpx is already a dependency). A disabled
planner produces not_configured / exit 2 and never sends recommendation requests.
The separate --probe mode reads server configuration locally and sends one fixed
sample per selected capability. No browser or account input is accepted.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import re
import sys
import time
from pathlib import Path
from urllib.parse import urlsplit

import httpx

CAPABILITY_TIMEOUT_SECONDS = 3
RECOMMENDATION_TIMEOUT_SECONDS = 15
TOTAL_TIMEOUT_SECONDS = 35
CAPABILITY_MAX_BYTES = 64 * 1024
RECOMMENDATION_MAX_BYTES = 2 * 1024 * 1024
TRACE_ACTIONS = frozenset(
    {
        "parse_constraints",
        "load_snapshot",
        "resolve_entity",
        "plan_action",
        "search_bm25",
        "search_hybrid",
        "rerank",
        "verify",
        "planner",
        "planner_budget",
    }
)
RETRIEVAL_ACTIONS = frozenset({"search_bm25", "search_hybrid", "rerank"})
CASES = (
    {"query": "荷鲁斯", "category": "30k"},
    {"query": "审判庭", "category": "40k"},
)


class CanaryFailure(Exception):
    """Only application-owned status codes cross this exception boundary."""


def origin(value: str) -> str:
    try:
        parsed = urlsplit(value)
        valid = (
            parsed.scheme in {"http", "https"}
            and parsed.hostname
            and parsed.username is None
            and parsed.password is None
            and not parsed.query
            and not parsed.fragment
            and parsed.path in {"", "/"}
            and parsed.port != 0
            and "\\" not in value
            and not any(character.isspace() or ord(character) < 32 for character in value)
        )
    except (ValueError, UnicodeError):
        valid = False
    if not valid:
        raise argparse.ArgumentTypeError("Use a bare HTTP(S) agent origin without credentials")
    return value.rstrip("/")


def bounded_int(value: object, minimum: int, maximum: int) -> bool:
    return type(value) is int and minimum <= value <= maximum


def require(condition: bool, code: str = "INVALID_EXECUTION") -> None:
    if not condition:
        raise CanaryFailure(code)


def unique_object(pairs: list[tuple[str, object]]) -> dict:
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate JSON key")
        result[key] = value
    return result


def invalid_constant(_value: str) -> None:
    raise ValueError("Non-finite JSON value")


async def request_json(
    client: httpx.AsyncClient,
    base: str,
    path: str,
    *,
    body: dict | None = None,
    deadline_seconds: float,
    maximum: int,
) -> dict:
    # Build an independent Request so a previous response cannot inject client cookies.
    request = httpx.Request(
        "POST" if body is not None else "GET",
        base + path,
        headers={"Accept": "application/json", "Accept-Encoding": "identity"},
        **({"json": body} if body is not None else {}),
    )
    try:
        async with asyncio.timeout(deadline_seconds):
            response = await client.send(request, stream=True, auth=None, follow_redirects=False)
            try:
                require(response.status_code == 200, "HTTP_STATUS_FAILED")
                require(
                    response.headers.get("content-type", "").split(";", 1)[0].strip()
                    == "application/json",
                    "INVALID_RESPONSE_TYPE",
                )
                raw = bytearray()
                async for chunk in response.aiter_bytes():
                    require(len(raw) + len(chunk) <= maximum, "RESPONSE_TOO_LARGE")
                    raw.extend(chunk)
                payload = json.loads(
                    raw, object_pairs_hook=unique_object, parse_constant=invalid_constant
                )
                require(isinstance(payload, dict), "INVALID_JSON_RESPONSE")
                return payload
            finally:
                await response.aclose()
    except TimeoutError:
        raise CanaryFailure("REQUEST_TIMEOUT") from None
    except (httpx.HTTPError, httpx.StreamError):
        raise CanaryFailure("TRANSPORT_UNAVAILABLE") from None
    except (ValueError, TypeError, UnicodeError, RecursionError):
        raise CanaryFailure("INVALID_JSON_RESPONSE") from None


def inspect_execution(payload: dict, case_number: int, category: str) -> dict:
    require(payload.get("strategy") == "agent" and payload.get("mode") == "adaptive_catalogue")
    execution = payload.get("execution")
    require(isinstance(execution, dict))
    require(execution.get("planner") == "llm", "MODEL_NOT_EXECUTED")
    require(bounded_int(execution.get("modelCalls"), 1, 3), "MODEL_NOT_EXECUTED")
    require(execution.get("stopReason") == "completed", "EXECUTION_NOT_COMPLETED")
    require(execution.get("vectorUsed") is False)
    require(
        isinstance(execution.get("reranker"), str) and execution["reranker"] in {"none", "feature"}
    )
    require(bounded_int(execution.get("candidateCount"), 1, 500))
    require(bounded_int(payload.get("toolCalls"), 1, 8))
    require(bounded_int(payload.get("elapsedMs"), 0, 60_000))
    require(
        isinstance(execution.get("corpusRevision"), str)
        and re.fullmatch(r"[a-f0-9]{64}", execution["corpusRevision"]) is not None
    )
    retrievals = execution.get("retrievals")
    require(
        isinstance(retrievals, list)
        and 1 <= len(retrievals) <= 3
        and all(isinstance(action, str) and action in RETRIEVAL_ACTIONS for action in retrievals)
        and len(set(retrievals)) == len(retrievals)
    )
    items = payload.get("items")
    require(isinstance(items, list) and len(items) == 1, "CANDIDATE_CHECK_FAILED")
    work = items[0].get("work") if isinstance(items[0], dict) else None
    require(isinstance(work, dict) and work.get("category") == category, "CANDIDATE_CHECK_FAILED")
    require(
        isinstance(items[0].get("evidenceIds"), list) and bool(items[0]["evidenceIds"]),
        "CANDIDATE_CHECK_FAILED",
    )
    trace = payload.get("trace")
    require(isinstance(trace, list) and 1 <= len(trace) <= 32)
    safe_trace = []
    for sequence, event in enumerate(trace, 1):
        require(isinstance(event, dict) and bounded_int(event.get("sequence"), sequence, sequence))
        require(isinstance(event.get("action"), str) and event["action"] in TRACE_ACTIONS)
        require(event.get("status") == "completed", "TRACE_NOT_COMPLETED")
        require(bounded_int(event.get("elapsedMs"), 0, 60_000))
        safe_trace.append({"action": event["action"], "status": "completed"})
    actions = [event["action"] for event in safe_trace]
    require("load_snapshot" in actions and "verify" in actions)
    require(actions.count("plan_action") == execution["modelCalls"])
    require([action for action in actions if action in RETRIEVAL_ACTIONS] == retrievals)
    return {
        "caseNumber": case_number,
        "status": "passed",
        "planner": "llm",
        "modelCalls": execution["modelCalls"],
        "toolCalls": payload["toolCalls"],
        "candidateCount": execution["candidateCount"],
        "itemCount": len(items),
        "elapsedMs": payload["elapsedMs"],
        "stopReason": "completed",
        "trace": safe_trace,
    }


async def run_canary(base: str, *, transport: httpx.AsyncBaseTransport | None = None) -> dict:
    report = {"schemaVersion": 1, "status": "failed", "cases": []}
    started = time.monotonic()
    try:
        async with asyncio.timeout(TOTAL_TIMEOUT_SECONDS):
            async with httpx.AsyncClient(
                transport=transport,
                trust_env=False,
                follow_redirects=False,
                timeout=httpx.Timeout(15, connect=2),
            ) as client:
                capabilities = await request_json(
                    client,
                    base,
                    "/v1/capabilities",
                    deadline_seconds=CAPABILITY_TIMEOUT_SECONDS,
                    maximum=CAPABILITY_MAX_BYTES,
                )
                require(
                    type(capabilities.get("llmConfigured")) is bool
                    and isinstance(capabilities.get("planner"), str)
                    and capabilities["planner"] in {"policy", "llm"},
                    "INVALID_CAPABILITIES",
                )
                if not capabilities["llmConfigured"]:
                    require(capabilities["planner"] == "policy", "INVALID_CAPABILITIES")
                    report.update(status="not_configured", modelCalls=0)
                    return report
                require(
                    capabilities["planner"] == "llm"
                    and bounded_int(capabilities.get("maxToolCalls"), 8, 8)
                    and bounded_int(capabilities.get("maxModelCalls"), 3, 3)
                    and capabilities.get("metadataOnly") is True
                    and capabilities.get("denseRetrieval") is False,
                    "INVALID_CAPABILITIES",
                )
                for number, case in enumerate(CASES, 1):
                    try:
                        payload = await request_json(
                            client,
                            base,
                            "/v1/recommendations",
                            body={
                                **case,
                                "strategy": "agent",
                                "limit": 1,
                                "chineseOnly": False,
                                "excludeWorkIds": [],
                            },
                            deadline_seconds=RECOMMENDATION_TIMEOUT_SECONDS,
                            maximum=RECOMMENDATION_MAX_BYTES,
                        )
                        result = inspect_execution(payload, number, case["category"])
                    except CanaryFailure as error:
                        result = {
                            "caseNumber": number,
                            "status": "failed",
                            "failureCode": str(error),
                        }
                    except (TypeError, ValueError, KeyError, OverflowError, RecursionError):
                        result = {
                            "caseNumber": number,
                            "status": "failed",
                            "failureCode": "INVALID_EXECUTION",
                        }
                    report["cases"].append(result)
                if all(case["status"] == "passed" for case in report["cases"]):
                    report["status"] = "passed"
    except CanaryFailure as error:
        report["failureCode"] = str(error)
    except TimeoutError:
        report["failureCode"] = "TOTAL_TIMEOUT"
    finally:
        report["elapsedMs"] = int((time.monotonic() - started) * 1000)
    return report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--agent", type=origin, default="http://127.0.0.1:18081")
    parser.add_argument(
        "--output", type=Path, help="Write only sanitized counts/actions/statuses as JSON"
    )
    parser.add_argument(
        "--probe",
        nargs="+",
        choices=("planner", "translate", "embed", "rerank", "answer"),
        help="Send a fixed live test to each selected server-side model binding",
    )
    args = parser.parse_args()
    if args.probe:
        from loreatlas_agent.providers import ProviderPolicy

        if len(set(args.probe)) != len(args.probe):
            parser.error("Duplicate capability")
        capabilities = asyncio.run(ProviderPolicy().probe(args.probe))
        outcomes = {capabilities[name]["outcome"] for name in args.probe}
        status = (
            "passed"
            if outcomes == {"passed"}
            else "not_configured"
            if outcomes == {"not_configured"}
            else "failed"
        )
        report = {
            "schemaVersion": 2,
            "status": status,
            "selected": args.probe,
            "capabilities": capabilities,
        }
    else:
        report = asyncio.run(run_canary(args.agent))
    encoded = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.output:
        try:
            args.output.parent.mkdir(parents=True, exist_ok=True)
            args.output.write_text(encoded, encoding="utf-8")
        except OSError:
            print('{"schemaVersion":1,"status":"failed","failureCode":"OUTPUT_UNAVAILABLE"}')
            return 1
    print(encoded, end="")
    return 0 if report["status"] == "passed" else 2 if report["status"] == "not_configured" else 1


if __name__ == "__main__":
    sys.exit(main())
