#!/usr/bin/env python3
"""Reproduce one synthetic shared-entity capacity/deadline regression.

Run from the repository root:
    apps/agent/.venv/bin/python scripts/retrieval-capacity-probe.py

This invokes the actual workflow over an in-process HTTP transport. It is not a
load test, a throughput measurement or evidence of production scalability.
No evaluation queries, real catalogue facts, credentials or model calls are used.
"""

from __future__ import annotations

import argparse
import asyncio
import datetime as dt
import hashlib
import importlib.metadata
import json
import platform
import sys
import time
from pathlib import Path

import httpx

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "apps/agent/src"))


def canonical(value: object) -> bytes:
    return json.dumps(
        value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False
    ).encode("utf-8")


def digest(value: bytes) -> str:
    return hashlib.sha256(value).hexdigest()


def code_manifest() -> dict:
    paths = sorted((ROOT / "apps/agent/src/loreatlas_agent").glob("*.py"))
    paths.append(Path(__file__).resolve())
    files = {str(path.relative_to(ROOT)): digest(path.read_bytes()) for path in paths}
    return {"sha256": digest(canonical(files)), "files": files}


def build_snapshot() -> dict:
    source = {
        "id": "synthetic-source",
        "title": "Synthetic benchmark",
        "url": "https://example.com/synthetic",
        "sourceType": "publisher",
        "checkedAt": "2026-10-21",
        "permissions": {
            "metadata": True,
            "embedding": False,
            "llmContext": False,
            "fullText": False,
        },
        "notes": "Synthetic fixture",
    }
    entities = [
        {
            "id": f"entity-{index}",
            "name": f"Entity {index}",
            "englishName": f"Entity {index}",
            "type": "character",
            "categories": ["40k"],
            "aliases": [f"{alias:02d}" + "甲乙" * 99 for alias in range(50)],
        }
        for index in range(50)
    ]
    relations = [
        {
            "entityId": entity["id"],
            "name": entity["name"],
            "englishName": entity["englishName"],
            "type": entity["type"],
            "role": "setting",
            "reviewStatus": "source_checked",
            "evidenceIds": ["synthetic-source"],
        }
        for entity in entities
    ]
    works = [
        {
            "id": f"work-{index}",
            "title": f"Synthetic {index}",
            "chineseTitle": None,
            "chineseTitleStatus": "none",
            "category": "40k",
            "author": "Synthetic author",
            "series": None,
            "sequence": None,
            "kind": "novel",
            "year": 2020,
            "intro": "Original synthetic benchmark metadata.",
            "introStatus": "bibliographic",
            "aliases": [],
            "verifiedChinese": False,
            "siteReadable": False,
            "sourceIds": ["synthetic-source"],
            "entities": relations,
            "editions": [],
        }
        for index in range(200)
    ]
    snapshot = {
        "datasetVersion": "synthetic-perf-probe",
        "complete": True,
        "total": len(works),
        "works": works,
        "entities": entities,
        "sources": [source],
    }
    snapshot["revision"] = digest(canonical(snapshot))
    return snapshot


def earlier_observation() -> dict:
    # Reported by the application reviewer from its earlier independent execution.
    # There is no original stdout file or saved code/input hash; do not invent one.
    return {
        "status": "timeout",
        "configuredDeadlineSeconds": 1.0,
        "actualSeconds": 16.324742228000105,
        "inputShape": {"works": 200, "entities": 50, "snapshotBytes": 3305290},
        "provenance": "earlier_observed_from_session_tool_output",
        "observer": "m4_application",
        "sourceFile": None,
        "originalCodeSha256": None,
        "originalInputSha256": None,
        "toolSessionId": 22138,
        "inputChunkId": "9c2813",
        "completionChunkId": "366f50",
        "limitations": (
            "Earlier independent run, not a paired benchmark. The application reviewer "
            "retained the tool output in the development conversation, not a stdout file. "
            "This script reproduces its input structure, with a computed revision digest."
        ),
    }


async def run_probe(deadline: float) -> dict:
    from loreatlas_agent.models import RecommendationRequest
    from loreatlas_agent.retrieval import validate_snapshot
    from loreatlas_agent.workflow import RecommendationWorkflow

    manifest = code_manifest()
    snapshot = build_snapshot()
    encoded = canonical(snapshot)
    validation_started = time.perf_counter()
    validate_snapshot(snapshot)
    validation_seconds = time.perf_counter() - validation_started
    requests = []

    def handle(request: httpx.Request) -> httpx.Response:
        requests.append({"method": request.method, "path": request.url.path})
        if request.method != "GET" or request.url.path != "/api/v1/catalog/snapshot":
            return httpx.Response(404, json={"error": "Unregistered synthetic fixture path"})
        return httpx.Response(200, content=encoded, headers={"Content-Type": "application/json"})

    request = RecommendationRequest(query="甲乙", category="40k", strategy="bm25")
    async with httpx.AsyncClient(
        base_url="http://synthetic.test", transport=httpx.MockTransport(handle), trust_env=False
    ) as client:
        workflow = RecommendationWorkflow(client, timeout_seconds=deadline)
        started = time.perf_counter()
        try:
            response = await workflow.run(request)
            elapsed = time.perf_counter() - started
            execution = response.execution.model_dump(mode="json")
            result = {
                "status": "success",
                "actualSeconds": elapsed,
                "completedWithinDeadline": elapsed < deadline,
                "returnedWorkIds": [item.work["id"] for item in response.items],
                "itemCount": len(response.items),
                "httpToolCalls": response.toolCalls,
                "modelCalls": execution["modelCalls"],
                "execution": execution,
            }
        except TimeoutError:
            result = {
                "status": "timeout",
                "actualSeconds": time.perf_counter() - started,
                "completedWithinDeadline": False,
            }
        except Exception as exc:  # Keep a failed local probe reviewable without upstream text.
            result = {
                "status": "error",
                "errorType": type(exc).__name__,
                "actualSeconds": time.perf_counter() - started,
                "completedWithinDeadline": False,
            }
    stable = code_manifest() == manifest
    passed = (
        result["status"] == "success"
        and result["completedWithinDeadline"]
        and result["itemCount"] == 3
        and result["modelCalls"] == 0
        and stable
    )
    return {
        "reportVersion": 1,
        "generatedAtUtc": dt.datetime.now(dt.UTC).isoformat(),
        "kind": "synthetic_capacity_and_deadline_regression",
        "passed": passed,
        "runtime": {
            "python": platform.python_version(),
            "implementation": platform.python_implementation(),
            "platform": platform.platform(),
            "packages": {
                name: importlib.metadata.version(name)
                for name in ("httpx", "langgraph", "pydantic")
            },
            "transport": "httpx.MockTransport; actual RecommendationWorkflow.run",
        },
        "input": {
            "sha256": digest(encoded),
            "serializedBytes": len(encoded),
            "encoding": "UTF-8 compact JSON, sorted keys, ensure_ascii=False",
            "revision": snapshot["revision"],
            "works": 200,
            "entities": 50,
            "relationsPerWork": 50,
            "aliasesPerEntity": 50,
            "charactersPerAlias": 200,
            "construction": "Two-digit alias prefix followed by 99 repetitions of 甲乙.",
            "request": request.model_dump(mode="json"),
        },
        "schemaAndReferenceValidation": {
            "passed": True,
            "validator": "loreatlas_agent.retrieval.validate_snapshot",
            "scope": "M4 complete snapshot shape, bounds, permissions and references",
            "actualSeconds": validation_seconds,
        },
        "code": manifest,
        "codeUnchangedDuringRun": stable,
        "configuredDeadlineSeconds": deadline,
        "result": result,
        "observedHttpRequests": requests,
        "earlierObservation": earlier_observation(),
        "limitations": [
            "One synthetic shared-entity workload on this runtime; not a load or throughput test.",
            "Mock HTTP only; no PostgreSQL, real network, provider or production latency.",
            "Wall time covers the workflow call, excluding startup and dependency installation.",
            "No held-out evaluation query or relevance label is used by this probe.",
            "Current hashes describe this run. Original hashes for the earlier run were not saved.",
        ],
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--deadline-seconds", type=float, default=1.0)
    parser.add_argument("--output", type=Path, default=ROOT / "reports/retrieval-m4-capacity.json")
    args = parser.parse_args()
    if not 0 < args.deadline_seconds <= 30:
        parser.error("deadline must be greater than zero and at most 30 seconds")
    report = asyncio.run(run_probe(args.deadline_seconds))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    temporary = args.output.with_suffix(".tmp")
    temporary.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    temporary.replace(args.output)
    print(
        json.dumps(
            {
                "passed": report["passed"],
                "snapshotBytes": report["input"]["serializedBytes"],
                "result": report["result"],
                "report": str(args.output),
            },
            ensure_ascii=False,
        )
    )
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
