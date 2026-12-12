"""Offline review artifacts with complete candidate coverage and explicit provenance.

The software verifies declared identities are distinct, hashes are consistent,
and every judgment exists. It cannot authenticate a human or prove independence.
No template or implementation-team label is automatically promoted to human gold.
"""

from __future__ import annotations

import copy
import datetime as dt
import hashlib
import json
import re
from pathlib import Path
from typing import Any

from evaluation.catalogue_fixture import hydrated_snapshot

MAX_FILE_BYTES = 8 * 1024 * 1024
ID = re.compile(r"^[a-z0-9][a-z0-9-]{0,119}$")
CATEGORIES = {"fantasy", "aos", "30k", "40k"}
OUTCOMES = {"ranked", "empty", "clarification"}


class ReviewError(ValueError):
    """A bounded, public error without file contents or private reviewer notes."""


def canonical(value: Any) -> bytes:
    return json.dumps(value, ensure_ascii=False, sort_keys=True,
                      separators=(",", ":"), allow_nan=False).encode()


def digest(value: Any) -> str:
    return hashlib.sha256(canonical(value)).hexdigest()


def timestamp() -> str:
    return dt.datetime.now(dt.UTC).isoformat()


def _unique_pairs(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise ReviewError("Duplicate JSON keys are not permitted")
        result[key] = value
    return result


def read_json(path: Path) -> dict[str, Any]:
    with path.open("rb") as stream:
        raw = stream.read(MAX_FILE_BYTES + 1)
    if len(raw) > MAX_FILE_BYTES:
        raise ReviewError("Review artifact exceeds the 8 MiB limit")
    try:
        value = json.loads(raw, object_pairs_hook=_unique_pairs,
                           parse_constant=lambda _: (_ for _ in ()).throw(
                               ReviewError("Non-finite JSON numbers are not permitted")))
    except (UnicodeError, json.JSONDecodeError) as error:
        raise ReviewError("Invalid JSON review artifact") from error
    if not isinstance(value, dict):
        raise ReviewError("Review artifact must be an object")
    return value


def write_new(path: Path, value: dict[str, Any]) -> None:
    """Never silently replace a review, frozen benchmark, exposure or first report."""
    payload = json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
    if len(payload.encode()) > MAX_FILE_BYTES:
        raise ReviewError("Review artifact exceeds the 8 MiB limit")
    with path.open("x", encoding="utf-8") as stream:
        stream.write(payload)


def _slug(value: Any, field: str) -> str:
    if not isinstance(value, str) or not ID.fullmatch(value):
        raise ReviewError(f"Invalid {field}")
    return value


def _text(value: Any, maximum: int, field: str) -> str:
    if not isinstance(value, str) or not value.strip() or len(value) > maximum:
        raise ReviewError(f"Invalid {field}")
    return value.strip()


def _request(value: Any, entities: set[str]) -> dict[str, Any]:
    allowed = {"query", "category", "entityId", "chineseOnly", "excludeWorkIds", "limit"}
    if not isinstance(value, dict) or set(value) - allowed:
        raise ReviewError("Unsupported review request fields")
    request = copy.deepcopy(value)
    request["query"] = _text(request.get("query"), 500, "query")
    if request.get("category") is not None and request["category"] not in CATEGORIES:
        raise ReviewError("Unknown request category")
    if request.get("entityId") is not None:
        _slug(request["entityId"], "entityId")
        if request["entityId"] not in entities:
            raise ReviewError("Explicit request entity is absent from this corpus")
    if type(request.get("chineseOnly", False)) is not bool:
        raise ReviewError("chineseOnly must be a boolean")
    if type(request.get("limit", 3)) is not int or not 1 <= request.get("limit", 3) <= 5:
        raise ReviewError("limit must be an integer from 1 to 5")
    excluded = request.get("excludeWorkIds", [])
    if not isinstance(excluded, list) or len(excluded) > 500:
        raise ReviewError("Invalid exclusions")
    for work_id in excluded:
        _slug(work_id, "excluded work ID")
    if len(excluded) != len(set(excluded)):
        raise ReviewError("Duplicate exclusions")
    return request


def candidate_ids(dataset: dict[str, Any], request: dict[str, Any]) -> list[str]:
    """Full explicit-hard-filter pool, never a ranker's truncated top-k sample."""
    excluded = set(request.get("excludeWorkIds", []))
    return [work["id"] for work in dataset["works"]
            if (not request.get("category") or work["category"] == request["category"])
            and (not request.get("entityId")
                 or any(rel["entityId"] == request["entityId"] for rel in work["entities"]))
            and (not request.get("chineseOnly") or work["verifiedChinese"])
            and work["id"] not in excluded]


def prepare_round(dataset: dict[str, Any], intake: dict[str, Any]) -> dict[str, Any]:
    from loreatlas_agent.retrieval import validate_snapshot

    # Enforce the real metadata/source/bounds contract, without performing retrieval.
    validate_snapshot(hydrated_snapshot(dataset))
    if intake.get("schemaVersion") != 1:
        raise ReviewError("Unsupported intake schema")
    round_id = _slug(intake.get("roundId"), "round ID")
    provenance = intake.get("queryProvenance")
    if provenance not in {"developer_draft", "human_supplied"}:
        raise ReviewError("Query provenance must be explicitly declared")
    cases = intake.get("cases")
    if not isinstance(cases, list) or not 1 <= len(cases) <= 50:
        raise ReviewError("A review round requires 1 to 50 cases")
    seen: set[str] = set()
    result = []
    entities = {entity["id"] for entity in dataset["entities"]}
    for case in cases:
        if not isinstance(case, dict) or set(case) != {"id", "split", "request"}:
            raise ReviewError("Case fields must be id, split and request")
        case_id = _slug(case["id"], "case ID")
        if case_id in seen or case["split"] not in {"dev", "heldout"}:
            raise ReviewError("Duplicate case ID or invalid split")
        seen.add(case_id)
        request = _request(case["request"], entities)
        candidates = candidate_ids(dataset, request)
        candidates.sort(key=lambda work_id: digest([round_id, case_id, work_id]))
        result.append({"id": case_id, "split": case["split"], "request": request,
                       "candidateIds": candidates})
    return {"schemaVersion": 1, "kind": "unreviewed-catalogue-round", "roundId": round_id,
            "createdAt": timestamp(), "queryProvenance": provenance,
            "blindHoldoutVerified": False, "annotationStatus": "pending_human_review",
            "candidatePolicy": "all_explicit_hard_filter_matches_in_frozen_corpus",
            "orderingPolicy": "hash_order_without_strategy_rank_or_score",
            "corpusSha256": digest(dataset), "corpus": copy.deepcopy(dataset), "cases": result}


def validate_round(round_data: dict[str, Any]) -> None:
    if (round_data.get("schemaVersion") != 1
            or round_data.get("kind") != "unreviewed-catalogue-round"
            or round_data.get("annotationStatus") != "pending_human_review"
            or round_data.get("blindHoldoutVerified") is not False
            or round_data.get("corpusSha256") != digest(round_data.get("corpus"))):
        raise ReviewError("Round provenance or corpus hash mismatch")
    reconstructed = prepare_round(round_data["corpus"], {
        "schemaVersion": 1, "roundId": round_data.get("roundId"),
        "queryProvenance": round_data.get("queryProvenance"),
        "cases": [{key: case.get(key) for key in ("id", "split", "request")}
                  for case in round_data.get("cases", [])],
    })
    if (round_data.get("cases") != reconstructed["cases"]
            or round_data.get("candidatePolicy") != reconstructed["candidatePolicy"]
            or round_data.get("orderingPolicy") != reconstructed["orderingPolicy"]):
        raise ReviewError("Candidate universe or case definitions changed")


def review_template(round_data: dict[str, Any]) -> dict[str, Any]:
    validate_round(round_data)
    return {"schemaVersion": 1, "roundId": round_data["roundId"],
            "roundSha256": digest(round_data), "reviewerId": None,
            "attestation": {"reviewerType": "human", "independent": False,
                            "completed": False},
            "judgments": [{"caseId": case["id"], "outcome": None, "notes": "",
                           "labels": [{"workId": work_id, "grade": None,
                                       "rationale": "", "sourceIds": []}
                                      for work_id in case["candidateIds"]]}
                          for case in round_data["cases"]]}


def _label(label: dict[str, Any], work: dict[str, Any]) -> None:
    if (set(label) != {"workId", "grade", "rationale", "sourceIds"}
            or type(label.get("grade")) is not int or not 0 <= label["grade"] <= 3):
        raise ReviewError("Each label needs an integer grade from 0 to 3")
    _text(label.get("rationale"), 1000, "label rationale")
    sources = label.get("sourceIds")
    if (not isinstance(sources, list) or not all(isinstance(s, str) for s in sources)
            or len(sources) != len(set(sources))
            or not set(sources).issubset(work["sourceIds"])
            or (label["grade"] > 0 and not sources)):
        raise ReviewError("Positive labels require existing work-linked source evidence")


def validate_review(round_data: dict[str, Any], review: dict[str, Any]) -> dict[str, Any]:
    validate_round(round_data)
    if (review.get("schemaVersion") != 1 or review.get("roundId") != round_data["roundId"]
            or review.get("roundSha256") != digest(round_data)):
        raise ReviewError("Review belongs to a different or edited round")
    identity = review.get("reviewerId")
    if identity is not None:
        _slug(identity, "reviewer ID")
    attestation = review.get("attestation")
    if (not isinstance(attestation, dict)
            or set(attestation) != {"reviewerType", "independent", "completed"}
            or attestation["reviewerType"] != "human"
            or type(attestation["independent"]) is not bool
            or type(attestation["completed"]) is not bool):
        raise ReviewError("Human attestation must use explicit boolean fields")
    judgments = review.get("judgments")
    if not isinstance(judgments, list) or len(judgments) != len(round_data["cases"]):
        raise ReviewError("Every frozen case requires a judgment")
    works = {work["id"]: work for work in round_data["corpus"]["works"]}
    by_case = {case["id"]: case for case in round_data["cases"]}
    seen: set[str] = set()
    pending = 0
    normalized = {}
    for judgment in judgments:
        if not isinstance(judgment, dict) or set(judgment) != {"caseId", "outcome", "notes", "labels"}:
            raise ReviewError("Invalid judgment fields")
        case_id = judgment["caseId"]
        if not isinstance(case_id, str) or case_id not in by_case or case_id in seen:
            raise ReviewError("Unknown or duplicate judgment case")
        seen.add(case_id)
        outcome = judgment["outcome"]
        if outcome is not None and outcome not in OUTCOMES:
            raise ReviewError("Invalid expected outcome")
        if not isinstance(judgment["notes"], str) or len(judgment["notes"]) > 2000:
            raise ReviewError("Invalid case notes")
        if outcome is None:
            pending += 1
        elif not judgment["notes"].strip():
            raise ReviewError("Completed outcomes require a reviewer explanation")
        labels = judgment["labels"]
        if not isinstance(labels, list):
            raise ReviewError("Labels must be an array")
        label_map = {}
        for label in labels:
            if not isinstance(label, dict) or not isinstance(label.get("workId"), str):
                raise ReviewError("Invalid label object")
            work_id = label["workId"]
            if work_id not in by_case[case_id]["candidateIds"] or work_id in label_map:
                raise ReviewError("Labels must cover the frozen candidate universe exactly once")
            label_map[work_id] = label
            if label.get("grade") is None:
                if set(label) != {"workId", "grade", "rationale", "sourceIds"}:
                    raise ReviewError("Invalid pending label fields")
                if not isinstance(label["rationale"], str) or not isinstance(label["sourceIds"], list):
                    raise ReviewError("Invalid pending label types")
                pending += 1
            else:
                _label(label, works[work_id])
        if set(label_map) != set(by_case[case_id]["candidateIds"]):
            raise ReviewError("Unjudged candidates cannot be omitted from recall denominators")
        if all(label.get("grade") is not None for label in labels) and outcome is not None:
            has_positive = any(label["grade"] > 0 for label in labels)
            if has_positive != (outcome == "ranked"):
                raise ReviewError("Ranked cases require positives; empty/clarification require none")
        normalized[case_id] = {**judgment, "labelsById": label_map}
    if attestation["completed"] and (pending or identity is None or not attestation["independent"]):
        raise ReviewError("Incomplete or non-independent reviews cannot attest completion")
    complete = pending == 0 and identity is not None and all(
        attestation[key] for key in ("independent", "completed"))
    return {"status": "complete_self_attestation" if complete else "pending",
            "reviewerId": identity, "pendingJudgments": pending,
            "judgments": normalized, "reviewSha256": digest(review)}


def compare_reviews(round_data: dict[str, Any], first: dict[str, Any],
                    second: dict[str, Any]) -> dict[str, Any]:
    left, right = validate_review(round_data, first), validate_review(round_data, second)
    if left["reviewerId"] is not None and left["reviewerId"] == right["reviewerId"]:
        raise ReviewError("The two independent reviews must have distinct reviewer IDs")
    report = {"schemaVersion": 1, "roundId": round_data["roundId"],
              "roundSha256": digest(round_data), "status": "pending_human_review",
              "reviewerIds": [left["reviewerId"], right["reviewerId"]],
              "reviewSha256": [left["reviewSha256"], right["reviewSha256"]],
              "completedReviews": sum(r["status"] == "complete_self_attestation"
                                      for r in (left, right)),
              "pendingJudgments": left["pendingJudgments"] + right["pendingJudgments"],
              "disagreements": [], "humanIdentityVerified": False,
              "independenceVerified": False, "blindHoldoutVerified": False,
              "promotionGate": "blocked_pending_external_audit"}
    if report["completedReviews"] != 2:
        return report
    for case in round_data["cases"]:
        a, b = left["judgments"][case["id"]], right["judgments"][case["id"]]
        if a["outcome"] != b["outcome"]:
            report["disagreements"].append({"caseId": case["id"], "field": "outcome",
                                            "values": [a["outcome"], b["outcome"]]})
        for work_id in case["candidateIds"]:
            grades = [j["labelsById"][work_id]["grade"] for j in (a, b)]
            if grades[0] != grades[1]:
                report["disagreements"].append({"caseId": case["id"], "field": "grade",
                                                "workId": work_id, "values": grades})
    report["status"] = "needs_adjudication" if report["disagreements"] else "agreement_ready"
    return report


def adjudication_template(round_data: dict[str, Any], first: dict[str, Any],
                          second: dict[str, Any]) -> dict[str, Any]:
    check = compare_reviews(round_data, first, second)
    if check["completedReviews"] != 2:
        raise ReviewError("Finish both reviews before adjudication")
    template = review_template(round_data)
    template["reviewHashes"] = check["reviewSha256"]
    template["disagreements"] = check["disagreements"]
    # Third reviewer judges complete cases, including all negative candidates.
    return template


def freeze_benchmark(round_data: dict[str, Any], first: dict[str, Any],
                     second: dict[str, Any], adjudication: dict[str, Any] | None = None
                     ) -> dict[str, Any]:
    check = compare_reviews(round_data, first, second)
    if check["completedReviews"] != 2:
        raise ReviewError("Pending reviews cannot be frozen or scored")
    selected = validate_review(round_data, first)
    adjudicator_id = None
    if check["disagreements"]:
        if adjudication is None:
            raise ReviewError("Disagreements require a third adjudicator")
        selected = validate_review(round_data, adjudication)
        adjudicator_id = selected["reviewerId"]
        if (selected["status"] != "complete_self_attestation"
                or adjudicator_id in check["reviewerIds"]
                or adjudication.get("reviewHashes") != check["reviewSha256"]
                or adjudication.get("disagreements") != check["disagreements"]):
            raise ReviewError("Adjudication must be complete, independent and bind both reviews")
        agreed = validate_review(round_data, first)["judgments"]
        disputed = {(row["caseId"], row["field"], row.get("workId"))
                    for row in check["disagreements"]}
        for case in round_data["cases"]:
            case_id = case["id"]
            resolved = selected["judgments"][case_id]
            if ((case_id, "outcome", None) not in disputed
                    and resolved["outcome"] != agreed[case_id]["outcome"]):
                raise ReviewError("Adjudication cannot rewrite an agreed outcome")
            for work_id in case["candidateIds"]:
                if ((case_id, "grade", work_id) not in disputed
                        and resolved["labelsById"][work_id]["grade"]
                        != agreed[case_id]["labelsById"][work_id]["grade"]):
                    raise ReviewError("Adjudication cannot rewrite an agreed grade")
    elif adjudication is not None:
        raise ReviewError("Unnecessary adjudication cannot replace agreeing reviews")
    cases = []
    for case in round_data["cases"]:
        judgment = selected["judgments"][case["id"]]
        request = case["request"]
        cases.append({"id": case["id"], "split": case["split"], "request": request,
                      "tags": ["self-attested-review"], "expectation": judgment["outcome"],
                      "expectedConstraints": {"category": request.get("category"),
                                              "entityId": request.get("entityId"),
                                              "chineseOnly": request.get("chineseOnly", False),
                                              "excludeWorkIds": request.get("excludeWorkIds", []),
                                              "maxItems": request.get("limit", 3)},
                      "qrels": [copy.deepcopy(label) for label in judgment["labels"]
                                if label["grade"] > 0],
                      "judgedCandidateCount": len(case["candidateIds"])})
    return {"schemaVersion": 1, "kind": "reviewed-catalogue-benchmark",
            "roundId": round_data["roundId"], "roundSha256": digest(round_data),
            "corpusSha256": round_data["corpusSha256"], "frozenAt": timestamp(),
            "annotationStatus": "two_reviews_self_attested_human",
            "reviewerIds": check["reviewerIds"], "reviewSha256": check["reviewSha256"],
            "adjudicatorId": adjudicator_id,
            "adjudicationSha256": digest(adjudication) if adjudication else None,
            "disagreementCount": len(check["disagreements"]),
            "blindHoldoutVerified": False, "humanIdentityVerified": False,
            "promotionGate": "blocked_pending_external_audit", "cases": cases}
