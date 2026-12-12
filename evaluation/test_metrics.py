"""Small hand-computed cases test the evaluator, not its production ranker."""

import copy
import json
import math
from pathlib import Path

import httpx
import pytest

from evaluation.catalogue_fixture import CatalogueFixture, hydrated_snapshot
from evaluation.metrics import behavior_result, check_constraints, ranking_metrics

ROOT = Path(__file__).resolve().parents[1]


def test_hand_computed_graded_dcg_recall_and_reciprocal_rank():
    actual = ranking_metrics(["miss", "b", "a"], {"a": 3, "b": 1, "c": 2}, 3)
    dcg = 1 / math.log2(3) + 7 / math.log2(4)
    ideal = 7 + 3 / math.log2(3) + 1 / math.log2(4)
    assert actual["ndcg"] == pytest.approx(dcg / ideal)
    assert actual["recall"] == pytest.approx(2 / 3)
    assert actual["mrr"] == 0.5


def test_empty_labels_are_not_perfect_ranking_scores():
    actual = ranking_metrics([], {}, 3)
    assert actual["ndcg"] is actual["recall"] is actual["mrr"] is None
    assert ranking_metrics([], {"a": 1}, 3)["ndcg"] == 0


def test_duplicate_result_occupies_rank_without_inflating_recall():
    actual = ranking_metrics(["a", "a", "b"], {"a": 1, "b": 1}, 2)
    assert actual["recall"] == 0.5
    assert actual["ndcg"] == pytest.approx(1 / (1 + 1 / math.log2(3)))


def fixture():
    return hydrated_snapshot(json.loads((ROOT / "data/catalogue.v1.json").read_text()))


def test_hard_constraints_use_corpus_not_forged_response_booleans():
    snapshot = fixture()
    xenos = next(work for work in snapshot["works"] if work["id"] == "xenos")
    returned = copy.deepcopy(xenos)
    returned.update(category="30k", verifiedChinese=True)
    case = {"expectedConstraints": {"category": "30k", "entityId": "horus-lupercal",
            "chineseOnly": True, "excludeWorkIds": ["xenos"], "maxItems": 1}}
    result = {"constraints": {"category": "30k", "chineseOnly": True,
                              "excludeWorkIds": ["xenos"]},
              "items": [{"work": returned, "evidenceIds": ["ss-eisenhorn-omnibus"]}]}
    codes = {item["code"] for item in check_constraints(case, result, snapshot)}
    assert {"category_mismatch", "excluded_work", "unverified_chinese_edition",
            "unsupported_entity_relation"}.issubset(codes)


def test_empty_and_clarification_are_checked_separately():
    no_match = {"items": [], "execution": {"stopReason": "no_match"}}
    assert behavior_result({"expectation": "empty"}, no_match)["passed"] is True
    assert behavior_result({"expectation": "clarification"}, no_match)["passed"] is False
    assert behavior_result({"expectation": "ranked"}, no_match)["passed"] is None


def test_fixture_uses_one_snapshot_and_legacy_literal_and_filters():
    snapshot = fixture()
    transport = CatalogueFixture(snapshot)
    with httpx.Client(transport=httpx.MockTransport(transport),
                      base_url="http://evaluation.catalogue") as client:
        live_snapshot = client.get("/api/v1/catalog/snapshot").json()
        literal = client.get("/api/v1/works", params={"q": "Plague Garden Josh Reynolds"})
        assert literal.json()["total"] == 0  # Multi-field BM25 is not emulated here.
        subset = client.get("/api/v1/works", params={"category": "30k", "entity":
                            "horus-lupercal", "chineseOnly": "true", "limit": 100}).json()
        assert {work["id"] for work in subset["items"]} == {"horus-rising", "false-gods"}
        for work in subset["items"]:
            assert work == next(w for w in live_snapshot["works"] if w["id"] == work["id"])
            assert all("name" in relation for relation in work["entities"])
        assert client.get("/api/v1/works", params={"q": "%"}).json()["total"] == 0
