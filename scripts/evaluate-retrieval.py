#!/usr/bin/env python3
"""Run actual recommendation workflows against a frozen, common HTTP fixture.

This is a provisional, metadata-only comparison, not independent human gold and
not a network, PostgreSQL, model, production-latency or scalability benchmark.
"""

from __future__ import annotations

import argparse
import asyncio
import datetime as dt
import hashlib
import importlib.metadata
import json
import platform
import statistics
import subprocess
import sys
import time
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "apps/agent/src"))

import httpx
from loreatlas_agent.models import RecommendationRequest
from loreatlas_agent.workflow import RecommendationWorkflow

from evaluation.catalogue_fixture import CatalogueFixture, hydrated_snapshot
from evaluation.metrics import behavior_result, check_constraints, ranking_metrics

STRATEGIES = ("baseline", "bm25", "hybrid", "rerank", "agent")
FROZEN_QUERY_SHA256 = "2f531a8341cc09b07d9cff0a4d6c96fe0ccef8a5c369a00742fd26d67e9ad4bc"
FROZEN_CORPUS_PATH = ROOT / "evaluation/fixtures/catalogue.m4.json"


def sha256(content: bytes) -> str:
    return hashlib.sha256(content).hexdigest()


def code_manifest() -> dict[str, Any]:
    paths = sorted(set((ROOT / "apps/agent/src/loreatlas_agent").rglob("*.py"))
                   | set((ROOT / "evaluation").glob("*.py")) | {Path(__file__).resolve()})
    hashes = {str(path.relative_to(ROOT)): sha256(path.read_bytes()) for path in paths}
    return {"sha256": sha256(json.dumps(hashes, sort_keys=True).encode()), "files": hashes}


def load_frozen() -> tuple[dict[str, Any], dict[str, Any], str]:
    raw = (ROOT / "evaluation/queries.v1.json").read_bytes()
    if sha256(raw) != FROZEN_QUERY_SHA256:
        raise ValueError("Frozen benchmark hash differs; create a new version, do not edit heldout")
    benchmark = json.loads(raw)
    # M5 grows the live catalogue. Preserve the original M4 bytes separately;
    # the frozen query file and its original logical path remain untouched.
    dataset_raw = FROZEN_CORPUS_PATH.read_bytes()
    if sha256(dataset_raw) != benchmark["dataset"]["sha256"]:
        raise ValueError("Catalogue differs from frozen annotations; this version cannot be scored")
    if benchmark["annotationStatus"] != "provisional_not_independent_human_gold":
        raise ValueError("The provisional benchmark must not claim independent human review")
    snapshot = hydrated_snapshot(json.loads(dataset_raw))
    works = {work["id"]: work for work in snapshot["works"]}
    source_ids = {source["id"] for source in snapshot["sources"]}
    case_ids: set[str] = set()
    for case in benchmark["cases"]:
        if case["id"] in case_ids or case["split"] not in {"dev", "heldout"}:
            raise ValueError("Invalid frozen query identifiers or split")
        case_ids.add(case["id"])
        labeled: set[str] = set()
        if bool(case["qrels"]) != (case["expectation"] == "ranked"):
            raise ValueError("Empty/clarification cases must have no ranking denominator")
        for label in case["qrels"]:
            work = works.get(label["workId"])
            if (not work or label["workId"] in labeled or label["grade"] not in {1, 2, 3}
                    or not label["sourceIds"] or not label["rationale"]
                    or not set(label["sourceIds"]).issubset(set(work["sourceIds"]) & source_ids)):
                raise ValueError("A relevance label lacks existing bibliographic evidence")
            labeled.add(label["workId"])
    return benchmark, snapshot, sha256(raw)


def telemetry_errors(strategy: str, result: dict[str, Any], calls: int,
                     revision: str) -> list[str]:
    errors = []
    execution = result.get("execution", {})
    expected_mode = ("catalogue_workflow" if strategy == "baseline" else
                     "adaptive_catalogue" if strategy == "agent" else "hybrid_retrieval")
    if result.get("strategy") != strategy or result.get("mode") != expected_mode:
        errors.append("strategy_or_mode_mismatch")
    if execution.get("planner") != ("policy" if strategy == "agent" else "fixed"):
        errors.append("planner_is_not_requested_offline_policy")
    if execution.get("modelCalls") != 0:
        errors.append("offline_model_calls_must_be_zero")
    if result.get("toolCalls") != calls or not 0 <= calls <= 8:
        errors.append("incorrect_http_tool_count_or_budget")
    if execution.get("vectorUsed") is not False:
        errors.append("vector_claim")
    if execution.get("stopReason") not in {"completed", "no_match", "clarification"}:
        errors.append("unexpected_terminal_state")
    actual_revision = execution.get("corpusRevision")
    if actual_revision is not None and actual_revision != revision:
        errors.append("snapshot_revision_mismatch")
    if strategy != "baseline" and calls and actual_revision != revision:
        errors.append("missing_snapshot_revision")
    trace = result.get("trace")
    if not isinstance(trace, list) or not trace:
        errors.append("missing_execution_trace")
    elif [step.get("sequence") for step in trace] != list(range(1, len(trace) + 1)):
        errors.append("trace_sequence")
    return errors


async def run_one(case: dict[str, Any], strategy: str, snapshot: dict[str, Any],
                  k: int) -> dict[str, Any]:
    fixture = CatalogueFixture(snapshot)
    started = time.perf_counter_ns()
    try:
        async with httpx.AsyncClient(base_url="http://evaluation.catalogue",
                                     transport=httpx.MockTransport(fixture), timeout=12) as client:
            # This invokes the production graph/parser/planner/verification path.
            # Constructor default is the deterministic policy; no environment or
            # provider configuration is loaded by this evaluator.
            response = await RecommendationWorkflow(client).run(
                RecommendationRequest(**case["request"], strategy=strategy))
        result = response.model_dump(mode="json")
    except Exception as exc:  # noqa: BLE001 - retain a failed row for every strategy/query pair.
        return {"strategy": strategy, "completed": False, "errorType": type(exc).__name__,
                "error": "The actual workflow did not complete; inspect its unit tests/runtime.",
                "wallMs": round((time.perf_counter_ns() - started) / 1_000_000, 4),
                "httpRequests": fixture.requests}
    wall_ms = (time.perf_counter_ns() - started) / 1_000_000
    ids = [item["work"]["id"] for item in result["items"]]
    metrics = ranking_metrics(ids, {label["workId"]: label["grade"] for label in case["qrels"]},
                              min(k, case["expectedConstraints"]["maxItems"]))
    return {
        "strategy": strategy, "completed": True, "returnedWorkIds": ids,
        "metrics": metrics, "behavior": behavior_result(case, result),
        "constraintViolations": check_constraints(case, result, snapshot),
        "telemetryErrors": telemetry_errors(strategy, result, len(fixture.requests),
                                             snapshot["revision"]),
        "wallMs": round(wall_ms, 4), "reportedElapsedMs": result["elapsedMs"],
        "httpToolCalls": result["toolCalls"], "observedHttpCalls": len(fixture.requests),
        "modelCalls": result.get("execution", {}).get("modelCalls"),
        "execution": result.get("execution"), "trace": result.get("trace"),
        "constraints": result["constraints"], "warnings": result["warnings"],
        "httpRequests": fixture.requests,
        "evidence": [{"workId": item["work"]["id"], "sourceIds": item["evidenceIds"],
                      "retrieval": item.get("retrieval")} for item in result["items"]],
    }


def mean(values: list[float]) -> float | None:
    return statistics.fmean(values) if values else None


def aggregate(rows: list[dict[str, Any]]) -> dict[str, Any]:
    completed = [row for row in rows if row["completed"]]
    ranked = [row for row in completed if row["metrics"]["relevantTotal"] > 0]
    behavior = [row for row in completed if row["behavior"]["passed"] is not None]
    walls = sorted(row["wallMs"] for row in completed)
    return {
        "queries": len(rows), "completed": len(completed), "rankingQueries": len(ranked),
        "behaviorQueries": len(behavior),
        "meanNdcgAtEffectiveK": mean([row["metrics"]["ndcg"] for row in ranked]),
        "meanRecallAtEffectiveK": mean([row["metrics"]["recall"] for row in ranked]),
        "meanMrrAtEffectiveK": mean([row["metrics"]["mrr"] for row in ranked]),
        "behaviorPassed": sum(row["behavior"]["passed"] for row in behavior),
        "constraintViolationCount": sum(len(row["constraintViolations"]) for row in completed),
        "queriesWithConstraintViolations": sum(bool(row["constraintViolations"]) for row in completed),
        "telemetryErrorCount": sum(len(row["telemetryErrors"]) for row in completed),
        "meanHttpToolCalls": mean([row["httpToolCalls"] for row in completed]),
        "totalModelCalls": sum(row["modelCalls"] or 0 for row in completed),
        "wallMs": {"mean": mean(walls), "median": statistics.median(walls) if walls else None,
                   "min": walls[0] if walls else None, "max": walls[-1] if walls else None},
    }


async def evaluate(args: argparse.Namespace) -> dict[str, Any]:
    benchmark, snapshot, query_hash = load_frozen()
    exposure_path = ROOT / "evaluation/heldout-exposure.v1.json"
    exposure = json.loads(exposure_path.read_text()) if exposure_path.exists() else None
    if exposure is not None:
        initial_report = ROOT / exposure["firstReportPath"]
        if (exposure["querySha256"] != query_hash or not initial_report.exists()
                or sha256(initial_report.read_bytes()) != exposure["firstReportSha256"]):
            raise ValueError("The first held-out report no longer matches its exposure record")
    before = code_manifest()
    started = dt.datetime.now(dt.UTC).isoformat()
    selected = [case for case in benchmark["cases"]
                if args.split == "all" or case["split"] == args.split]
    paired = []
    for index, case in enumerate(selected):
        # Fixed rotation reduces the obvious first-strategy warmup advantage;
        # these single-process timings still have no production interpretation.
        offset = index % len(STRATEGIES)
        order = STRATEGIES[offset:] + STRATEGIES[:offset]
        runs = {}
        for strategy in order:
            runs[strategy] = await run_one(case, strategy, snapshot, args.k)
        baseline = runs["baseline"].get("metrics", {})
        deltas = {}
        for strategy in STRATEGIES[1:]:
            metrics = runs[strategy].get("metrics", {})
            deltas[strategy] = {
                key: (metrics[key] - baseline[key]
                      if metrics.get(key) is not None and baseline.get(key) is not None else None)
                for key in ("ndcg", "recall", "mrr")}
        paired.append({"id": case["id"], "split": case["split"], "tags": case["tags"],
                       "request": case["request"], "expectation": case["expectation"],
                       "executionOrder": list(order), "strategies": runs,
                       "pairedDeltaFromBaseline": deltas})
        print(f"EVALUATED {case['id']} ({case['split']})", flush=True)
    after = code_manifest()
    summaries = {
        split: {strategy: aggregate([query["strategies"][strategy] for query in paired
                                    if split == "all" or query["split"] == split])
                for strategy in STRATEGIES}
        for split in ("dev", "heldout", "all")}
    flat = [run for query in paired for run in query["strategies"].values()]
    complete = all(run["completed"] for run in flat)
    code_stable = before == after
    acceptance = complete and code_stable and all(
        not run["constraintViolations"] and not run["telemetryErrors"]
        and run["behavior"]["passed"] is not False for run in flat)
    try:
        revision = await asyncio.to_thread(subprocess.run, ["git", "rev-parse", "HEAD"],
                                           cwd=ROOT, check=True, capture_output=True, text=True)
        commit = revision.stdout.strip()
    except (subprocess.SubprocessError, OSError):
        commit = None
    return {
        "kind": "actual-workflow-offline-provisional-evaluation",
        "startedAt": started, "finishedAt": dt.datetime.now(dt.UTC).isoformat(),
        "benchmarkVersion": benchmark["benchmarkVersion"],
        "annotationStatus": benchmark["annotationStatus"], "frozenAt": benchmark["frozenAt"],
        "promotionGate": benchmark["promotionGate"],
        "heldoutProtocol": {
            "status": "exposed_regression_reexecution" if exposure else "initial_frozen_evaluation",
            "previouslyObserved": exposure is not None,
            "exposureRecord": exposure,
            "note": args.rerun_note if exposure else "Parameters fixed before first held-out execution",
        },
        "provenance": {"datasetSha256": benchmark["dataset"]["sha256"],
                       "datasetResolvedPath": str(FROZEN_CORPUS_PATH.relative_to(ROOT)),
                       "datasetOriginalLogicalPath": benchmark["dataset"]["path"],
                       "datasetVersion": snapshot["datasetVersion"],
                       "querySha256": query_hash, "fixtureCorpusRevision": snapshot["revision"],
                       "workCount": snapshot["total"], "gitHead": commit,
                       "executionCode": before, "codeStableDuringRun": code_stable},
        "runtime": {"python": platform.python_version(), "implementation": platform.python_implementation(),
                    "platform": platform.platform(), "machine": platform.machine(),
                    "httpx": importlib.metadata.version("httpx"),
                    "langgraph": importlib.metadata.version("langgraph"),
                    "network": "none: httpx.MockTransport over hydrated seed metadata",
                    "planner": "policy; zero provider/model calls",
                    "clock": "time.perf_counter_ns", "repeatsPerQueryStrategy": 1,
                    "strategyOrder": "deterministic rotation by query index", "concurrency": 1},
        "metricDefinitions": {
            "requestedK": args.k, "effectiveK": "min(requestedK, frozen expected maximum items)",
            "ndcg": "DCG uses (2^grade - 1) / log2(rank + 1); IDCG sorts all positive qrels",
            "recall": "distinct relevant work IDs in first k slots / all positive frozen qrels",
            "mrr": "reciprocal rank of first relevant work within first k slots, else zero",
            "duplicates": "duplicate IDs retain their slots but gain zero after their first occurrence",
            "emptyCases": "all ranking metrics null; excluded from ranking means; behavior reported separately",
            "constraintOracle": "frozen expected constraints and corpus facts, not echoed response booleans",
            "tools": "HTTP catalogue reads only; local retrieval actions separately in execution.retrievals",
        },
        "limitations": [
            "Labels are implementation-team provisional judgments, not independent human gold.",
            "Only 30 seeded works and 34 frozen queries; heldout is a procedural split, not population evidence.",
            "No score difference establishes real-world superiority or supports a promotion claim.",
            "Wall times include real Python workflow/client overhead over an in-memory HTTP fixture; no network or database latency.",
            "Single observations in one process are not service latency percentiles or a scalability benchmark.",
            "The separate live HTTP smoke is required to establish PostgreSQL/Java/Python runtime connectivity.",
        ],
        "completed": complete, "acceptancePassed": acceptance,
        "selectedSplit": args.split, "summary": summaries, "pairedQueries": paired,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", default=str(ROOT / "reports/retrieval-m7-regression.json"))
    parser.add_argument("--split", choices=("dev", "heldout", "all"), default="all")
    parser.add_argument("--k", type=int, choices=range(1, 6), default=3)
    parser.add_argument("--rerun-note", default="Repeated after initial held-out observation; no fresh blind holdout is claimed.")
    args = parser.parse_args()
    report = asyncio.run(evaluate(args))
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False) + "\n")
    print(json.dumps({"completed": report["completed"],
                      "acceptancePassed": report["acceptancePassed"],
                      "promotionGate": "blocked", "queries": len(report["pairedQueries"]),
                      "output": str(output)}, ensure_ascii=False))
    return 0 if report["acceptancePassed"] else 1


if __name__ == "__main__":
    sys.exit(main())
