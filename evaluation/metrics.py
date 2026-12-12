"""Conventional ranking measures and independent catalogue constraint checks.

No production parser, retrieval function or ranking score is imported here.
Expected constraints are frozen annotations rather than the service's own claims.
"""

from __future__ import annotations

import math
from collections.abc import Iterable
from typing import Any


def ranking_metrics(ranked_ids: Iterable[str], qrels: dict[str, int], k: int) -> dict[str, Any]:
    if k < 1:
        raise ValueError("k must be positive")
    relevant = {work_id: grade for work_id, grade in qrels.items() if grade > 0}
    if not relevant:
        return {"k": k, "ndcg": None, "recall": None, "mrr": None,
                "relevantTotal": 0, "relevantRetrieved": 0}
    # Duplicate results cannot inflate a measure. They are separately reported as
    # contract violations; their original ranks still occupy a result slot.
    seen: set[str] = set()
    grades = []
    for work_id in list(ranked_ids)[:k]:
        grades.append(0 if work_id in seen else relevant.get(work_id, 0))
        seen.add(work_id)
    dcg = sum((2 ** grade - 1) / math.log2(rank + 2)
              for rank, grade in enumerate(grades))
    ideal = sorted(relevant.values(), reverse=True)[:k]
    idcg = sum((2 ** grade - 1) / math.log2(rank + 2)
               for rank, grade in enumerate(ideal))
    retrieved = sum(grade > 0 for grade in grades)
    reciprocal = next((1 / (rank + 1) for rank, grade in enumerate(grades) if grade > 0), 0.0)
    return {"k": k, "ndcg": dcg / idcg, "recall": retrieved / len(relevant),
            "mrr": reciprocal, "relevantTotal": len(relevant),
            "relevantRetrieved": retrieved}


def check_constraints(case: dict[str, Any], result: dict[str, Any],
                      snapshot: dict[str, Any]) -> list[dict[str, str]]:
    """Check returned work IDs against the frozen corpus, not returned booleans."""
    works = {work["id"]: work for work in snapshot["works"]}
    sources = {source["id"]: source for source in snapshot["sources"]}
    expected = case["expectedConstraints"]
    violations: list[dict[str, str]] = []
    items = result.get("items", [])
    seen: set[str] = set()

    def flag(code: str, work_id: str = "") -> None:
        violations.append({"code": code, "workId": work_id})

    if len(items) > expected["maxItems"]:
        flag("limit_exceeded")
    for item in items:
        work_id = item.get("work", {}).get("id", "")
        if work_id in seen:
            flag("duplicate_work", work_id)
        seen.add(work_id)
        work = works.get(work_id)
        if work is None:
            flag("work_not_in_corpus", work_id)
            continue
        if expected["category"] and work["category"] != expected["category"]:
            flag("category_mismatch", work_id)
        if work_id in expected["excludeWorkIds"]:
            flag("excluded_work", work_id)
        available_sources = {sid for sid in work["sourceIds"] if sid in sources
                             and sources[sid]["permissions"]["metadata"] is True}
        evidence = set(item.get("evidenceIds", []))
        if not evidence or not evidence.issubset(available_sources):
            flag("invalid_evidence", work_id)
        if expected["chineseOnly"]:
            verified = any(edition["language"] == "zh-CN"
                           and edition["verification"] == "verified"
                           and set(edition["sourceIds"]) & available_sources
                           for edition in work["editions"])
            if not work["verifiedChinese"] or not verified:
                flag("unverified_chinese_edition", work_id)
        if expected["entityId"]:
            relations = [relation for relation in work["entities"]
                         if relation["entityId"] == expected["entityId"]
                         and relation["reviewStatus"] == "source_checked"]
            relation_evidence = {sid for rel in relations for sid in rel["evidenceIds"]}
            if not relation_evidence & available_sources:
                flag("unsupported_entity_relation", work_id)
            elif not evidence & relation_evidence:
                flag("entity_evidence_missing", work_id)
    # A service cannot mask an output violation by weakening its echoed constraints.
    echoed = result.get("constraints", {})
    for key in ("category", "entityId", "chineseOnly"):
        value = expected[key]
        # A clarification may precede entity resolution. Mandatory explicit
        # category/Chinese controls still must survive; entity is checked on items.
        if value and key != "entityId" and echoed.get(key) != value:
            flag("constraint_echo_" + key)
    if not set(expected["excludeWorkIds"]).issubset(echoed.get("excludeWorkIds", [])):
        flag("constraint_echo_exclusions")
    return violations


def behavior_result(case: dict[str, Any], result: dict[str, Any]) -> dict[str, Any]:
    expectation = case["expectation"]
    count = len(result.get("items", []))
    reason = result.get("execution", {}).get("stopReason")
    if expectation == "ranked":
        # Retrieval misses are measured by ranking metrics, not disguised as an
        # infrastructure failure, and not counted as empty-case successes.
        passed = None
    elif expectation == "clarification":
        passed = count == 0 and reason == "clarification"
    else:
        passed = count == 0 and reason in {"no_match", "clarification"}
    return {"expected": expectation, "returnedCount": count,
            "stopReason": reason, "passed": passed}
