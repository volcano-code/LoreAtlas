#!/usr/bin/env python3
"""Prepare, review, freeze and score a complete-candidate offline benchmark.

Human identity and independence are self-attestations, never software guarantees.
Templates contain no inferred relevance labels, ranker scores or model outputs.
"""

from __future__ import annotations

import argparse
import asyncio
import importlib.util
import json
import os
import sys
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(ROOT / "apps/agent/src"))

from evaluation.catalogue_fixture import hydrated_snapshot
from evaluation.review import (
    ReviewError,
    adjudication_template,
    compare_reviews,
    digest,
    freeze_benchmark,
    prepare_round,
    read_json,
    review_template,
    timestamp,
    write_new,
)


def load_inputs(args: argparse.Namespace) -> tuple[dict, dict, dict, dict | None]:
    return (read_json(args.round), read_json(args.review_a), read_json(args.review_b),
            read_json(args.adjudication) if getattr(args, "adjudication", None) else None)


def verified_benchmark(round_data: dict, first: dict, second: dict,
                       adjudication: dict | None, benchmark: dict) -> None:
    expected = freeze_benchmark(round_data, first, second, adjudication)
    frozen_at = benchmark.get("frozenAt")
    if not isinstance(frozen_at, str) or len(frozen_at) > 50:
        raise ReviewError("The frozen benchmark is missing its timestamp")
    expected["frozenAt"] = frozen_at
    if benchmark != expected:
        raise ReviewError("The frozen benchmark no longer matches the reviewed artifacts")


def evaluator_module():
    spec = importlib.util.spec_from_file_location("review_evaluator", ROOT / "scripts/evaluate-retrieval.py")
    if spec is None or spec.loader is None:
        raise ReviewError("The workflow evaluator is unavailable")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


async def score(round_data: dict, benchmark: dict) -> dict:
    evaluator = evaluator_module()
    snapshot = hydrated_snapshot(round_data["corpus"])
    before = evaluator.code_manifest()
    results = []
    async with asyncio.timeout(120):
        for case in benchmark["cases"]:
            runs = {}
            for strategy in evaluator.STRATEGIES:
                runs[strategy] = await evaluator.run_one(case, strategy, snapshot, 3)
            results.append({"id": case["id"], "split": case["split"], "strategies": runs})
    after = evaluator.code_manifest()
    flat = [run for case in results for run in case["strategies"].values()]
    passed = before == after and all(run["completed"] and not run["constraintViolations"]
                                   and not run["telemetryErrors"]
                                   and run["behavior"]["passed"] is not False for run in flat)
    return {"schemaVersion": 1, "kind": "actual-workflow-reviewed-offline-evaluation",
            "roundId": round_data["roundId"], "roundSha256": digest(round_data),
            "benchmarkSha256": digest(benchmark), "corpusSha256": round_data["corpusSha256"],
            "annotationStatus": benchmark["annotationStatus"],
            "humanIdentityVerified": False, "independenceVerified": False,
            "blindHoldoutVerified": False, "promotionGate": "blocked_pending_external_audit",
            "codeStableDuringRun": before == after, "executionCode": before,
            "network": "none: fixed metadata HTTP fixture; policy planner only",
            "modelCalls": 0, "completed": all(run["completed"] for run in flat),
            "acceptancePassed": passed,
            "summary": {strategy: evaluator.aggregate([case["strategies"][strategy] for case in results])
                        for strategy in evaluator.STRATEGIES},
            "pairedQueries": results,
            "limitations": ["Reviewers self-attest humanity and independence; software cannot prove either.",
                            "The frozen, explicitly filtered catalogue is the recall universe, not all published novels.",
                            "Heldout names and first recorded executions do not establish a blind experiment.",
                            "Offline timings are not production latency or throughput measurements."]}


def score_with_audit(args: argparse.Namespace) -> dict[str, Any]:
    round_data, first, second, adjudication = load_inputs(args)
    benchmark = read_json(args.benchmark)
    verified_benchmark(round_data, first, second, adjudication, benchmark)
    if args.output.exists():
        raise ReviewError("Use a new output path; previous reports cannot be overwritten")
    directory = args.round.resolve().parent
    log_path = directory / "execution-log.jsonl"
    lock_path = directory / ".review-scoring.lock"
    try:
        descriptor = os.open(lock_path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    except FileExistsError as error:
        raise ReviewError("A scoring run is active or was interrupted; inspect its audit log first") from error
    os.close(descriptor)
    try:
        prior = []
        if log_path.exists():
            if log_path.stat().st_size > 256 * 1024:
                raise ReviewError("Execution history limit reached; preserve this round")
            prior = [json.loads(line) for line in log_path.read_text().splitlines() if line.strip()]
            if any(row.get("roundSha256") != digest(round_data)
                   or row.get("benchmarkSha256") != digest(benchmark) for row in prior):
                raise ReviewError("Execution history belongs to a different review or benchmark")
        attempt = 1 + sum(row.get("event") == "started" for row in prior)
        if attempt > 100:
            raise ReviewError("At most 100 recorded executions are allowed per round")
        event = {"roundSha256": digest(round_data), "benchmarkSha256": digest(benchmark),
                 "attempt": attempt, "event": "started", "at": timestamp(),
                 "blindHoldoutVerified": False}

        def append(value: dict) -> None:
            with log_path.open("a", encoding="utf-8") as stream:
                stream.write(json.dumps(value, sort_keys=True, allow_nan=False) + "\n")
                stream.flush()
                os.fsync(stream.fileno())

        # An attempt is recorded before any ranker observes a query, even on failure.
        append(event)
        try:
            report = asyncio.run(score(round_data, benchmark))
            report["executionAudit"] = {"attempt": attempt, "previouslyExecuted": attempt > 1,
                                         "status": "recorded_exposed_evaluation"}
            report["finishedAt"] = timestamp()
            write_new(args.output, report)
        except BaseException:
            append({**event, "event": "failed", "at": timestamp()})
            raise
        append({**event, "event": "completed", "at": timestamp(), "reportSha256": digest(report)})
        return report
    finally:
        lock_path.unlink(missing_ok=True)


def parser() -> argparse.ArgumentParser:
    main = argparse.ArgumentParser(description=__doc__)
    commands = main.add_subparsers(dest="command", required=True)
    prepare = commands.add_parser("prepare", help="Create an immutable round and two blank forms")
    prepare.add_argument("--dataset", type=Path, default=ROOT / "data/catalogue.v1.json")
    prepare.add_argument("--intake", type=Path, required=True)
    prepare.add_argument("--output", type=Path, required=True, help="New directory, must not exist")
    for command in ("check", "adjudication-template", "freeze", "score"):
        sub = commands.add_parser(command)
        sub.add_argument("--round", type=Path, required=True)
        sub.add_argument("--review-a", type=Path, required=True)
        sub.add_argument("--review-b", type=Path, required=True)
        sub.add_argument("--output", type=Path, required=True)
        if command in {"freeze", "score"}:
            sub.add_argument("--adjudication", type=Path)
        if command == "score":
            sub.add_argument("--benchmark", type=Path, required=True)
    return main


def main() -> int:
    args = parser().parse_args()
    if args.command == "prepare":
        round_data = prepare_round(read_json(args.dataset), read_json(args.intake))
        template = review_template(round_data)
        args.output.mkdir(parents=True, exist_ok=False)
        write_new(args.output / "round.json", round_data)
        write_new(args.output / "review-a.json", template)
        write_new(args.output / "review-b.json", template)
        print(json.dumps({"status": "pending_human_review", "cases": len(round_data["cases"]),
                          "candidateJudgmentsPerReviewer": sum(len(c["candidateIds"]) for c in round_data["cases"]),
                          "completedReviews": 0, "modelCalls": 0}))
        return 0
    if args.command == "score":
        result = score_with_audit(args)
        print(json.dumps({"completed": result["completed"], "acceptancePassed": result["acceptancePassed"],
                          "promotionGate": result["promotionGate"], "modelCalls": 0}))
        return 0 if result["acceptancePassed"] else 1
    round_data, first, second, adjudication = load_inputs(args)
    if args.command == "check":
        result = compare_reviews(round_data, first, second)
        write_new(args.output, result)
        print(json.dumps({key: result[key] for key in ("status", "completedReviews", "pendingJudgments", "promotionGate")}))
        return 0 if result["status"] == "agreement_ready" else 2
    if args.command == "adjudication-template":
        result = adjudication_template(round_data, first, second)
    else:
        result = freeze_benchmark(round_data, first, second, adjudication)
    write_new(args.output, result)
    print(json.dumps({"status": "written", "command": args.command, "blindHoldoutVerified": False}))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except ReviewError as error:
        print(json.dumps({"error": str(error)}), file=sys.stderr)
        sys.exit(1)
    except (OSError, ValueError, KeyError, TypeError, TimeoutError):
        print(json.dumps({"error": "Invalid or inaccessible review artifact, or evaluation deadline exceeded"}), file=sys.stderr)
        sys.exit(1)
