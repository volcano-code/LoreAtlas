"""Synthetic reviewers test gates only; these are not human relevance judgments."""
from __future__ import annotations

import argparse
import copy
import importlib.util
import json
from pathlib import Path

import pytest

from evaluation.review import (
    ReviewError,
    adjudication_template,
    compare_reviews,
    digest,
    freeze_benchmark,
    prepare_round,
    read_json,
    review_template,
    validate_review,
    validate_round,
    write_new,
)

ROOT = Path(__file__).resolve().parents[1]


@pytest.fixture
def dataset():
    source = json.loads((ROOT / "evaluation/fixtures/catalogue.m4.json").read_text())
    source["works"] = [work for work in source["works"]
                       if work["id"] in {"horus-rising", "false-gods", "galaxy-in-flames"}]
    return source


@pytest.fixture
def round_data(dataset):
    return prepare_round(dataset, {"schemaVersion": 1, "roundId": "synthetic-review-test",
                                  "queryProvenance": "developer_draft",
                                  "cases": [{"id": "test-case", "split": "dev",
                                             "request": {"query": "30K 荷鲁斯", "category": "30k", "limit": 3}}]})


def completed(round_data, reviewer_id):
    form = review_template(round_data)
    form["reviewerId"] = reviewer_id
    form["attestation"].update(independent=True, completed=True)
    works = {work["id"]: work for work in round_data["corpus"]["works"]}
    for case in form["judgments"]:
        case["outcome"] = "ranked"
        case["notes"] = "Synthetic test fixture only; not a human review."
        for label in case["labels"]:
            label.update(grade=3, rationale="Synthetic fixture, not literary assessment.",
                         sourceIds=[works[label["workId"]]["sourceIds"][0]])
    return form


@pytest.fixture
def pair(round_data):
    return completed(round_data, "fixture-a"), completed(round_data, "fixture-b")


def test_templates_do_not_infer_labels_and_pending_cannot_freeze(round_data):
    template = review_template(round_data)
    assert template["reviewerId"] is None
    assert all(label["grade"] is None for label in template["judgments"][0]["labels"])
    check = compare_reviews(round_data, template, copy.deepcopy(template))
    assert check["completedReviews"] == 0
    assert check["status"] == "pending_human_review"
    assert check["promotionGate"] == "blocked_pending_external_audit"
    with pytest.raises(ReviewError, match="Pending"):
        freeze_benchmark(round_data, template, template)


def test_full_candidate_universe_not_top_k(round_data):
    round_data["cases"][0]["request"]["limit"] = 1
    validate_round(round_data)
    assert len(round_data["cases"][0]["candidateIds"]) == 3
    review = completed(round_data, "fixture-a")
    review["judgments"][0]["labels"].pop()
    with pytest.raises(ReviewError, match="omitted"):
        validate_review(round_data, review)


def test_tampered_corpus_and_candidate_order_rejected(round_data):
    changed = copy.deepcopy(round_data)
    changed["corpus"]["works"][0]["title"] += " changed"
    with pytest.raises(ReviewError, match="hash"):
        validate_round(changed)
    changed = copy.deepcopy(round_data)
    changed["cases"][0]["candidateIds"].reverse()
    with pytest.raises(ReviewError, match="universe"):
        validate_round(changed)


def test_changed_round_cannot_reuse_a_review(round_data, pair):
    round_data["cases"][0]["request"]["query"] = "30K 小说"
    with pytest.raises(ReviewError, match="edited round"):
        validate_review(round_data, pair[0])


@pytest.mark.parametrize("grade", [True, -1, 4, 1.5, "3"])
def test_invalid_relevance_grades_are_rejected(round_data, pair, grade):
    pair[0]["judgments"][0]["labels"][0]["grade"] = grade
    with pytest.raises(ReviewError, match="integer grade"):
        validate_review(round_data, pair[0])


@pytest.mark.parametrize("sources", [[], ["fabricated-source"], ["ss-soul-wars"]])
def test_positive_labels_must_use_work_linked_evidence(round_data, pair, sources):
    pair[0]["judgments"][0]["labels"][0]["sourceIds"] = sources
    with pytest.raises(ReviewError, match="source evidence"):
        validate_review(round_data, pair[0])


def test_duplicate_labels_and_reviewers_rejected(round_data, pair):
    form = copy.deepcopy(pair[0])
    form["judgments"][0]["labels"].append(copy.deepcopy(form["judgments"][0]["labels"][0]))
    with pytest.raises(ReviewError, match="exactly once"):
        validate_review(round_data, form)
    pair[1]["reviewerId"] = pair[0]["reviewerId"]
    with pytest.raises(ReviewError, match="distinct"):
        compare_reviews(round_data, *pair)


def test_claiming_completion_with_null_label_is_invalid(round_data, pair):
    pair[0]["judgments"][0]["labels"][0]["grade"] = None
    with pytest.raises(ReviewError, match="attest completion"):
        validate_review(round_data, pair[0])


def test_empty_outcome_cannot_hide_positive_labels(round_data, pair):
    pair[0]["judgments"][0]["outcome"] = "empty"
    with pytest.raises(ReviewError, match="require none"):
        validate_review(round_data, pair[0])


def test_agreement_remains_self_attested_not_proven_gold(round_data, pair):
    result = freeze_benchmark(round_data, *pair)
    assert result["annotationStatus"] == "two_reviews_self_attested_human"
    assert result["humanIdentityVerified"] is False
    assert result["blindHoldoutVerified"] is False
    assert result["promotionGate"] == "blocked_pending_external_audit"
    assert len(result["cases"][0]["qrels"]) == 3


def test_disagreement_requires_bound_third_adjudicator(round_data, pair):
    pair[1]["judgments"][0]["labels"][0]["grade"] = 2
    assert compare_reviews(round_data, *pair)["status"] == "needs_adjudication"
    with pytest.raises(ReviewError, match="third adjudicator"):
        freeze_benchmark(round_data, *pair)
    template = adjudication_template(round_data, *pair)
    adjudication = completed(round_data, "fixture-c")
    adjudication.update({key: template[key] for key in ("reviewHashes", "disagreements")})
    result = freeze_benchmark(round_data, *pair, adjudication)
    assert result["adjudicatorId"] == "fixture-c"
    assert result["disagreementCount"] == 1
    adjudication["reviewerId"] = "fixture-a"
    with pytest.raises(ReviewError, match="independent"):
        freeze_benchmark(round_data, *pair, adjudication)


def test_adjudicator_cannot_rewrite_agreed_grade_or_different_reviews(round_data, pair):
    pair[1]["judgments"][0]["labels"][0]["grade"] = 2
    template = adjudication_template(round_data, *pair)
    adjudication = completed(round_data, "fixture-c")
    adjudication.update({key: template[key] for key in ("reviewHashes", "disagreements")})
    adjudication["judgments"][0]["labels"][1]["grade"] = 1
    with pytest.raises(ReviewError, match="agreed grade"):
        freeze_benchmark(round_data, *pair, adjudication)
    adjudication["judgments"][0]["labels"][1]["grade"] = 3
    adjudication["reviewHashes"].reverse()
    with pytest.raises(ReviewError, match="bind both reviews"):
        freeze_benchmark(round_data, *pair, adjudication)


@pytest.mark.parametrize("raw", ['{"x": 1, "x": 2}', '{"x": NaN}', '[]'])
def test_ambiguous_json_is_rejected(tmp_path, raw):
    path = tmp_path / "invalid.json"
    path.write_text(raw)
    with pytest.raises(ReviewError):
        read_json(path)


def test_artifact_writes_do_not_overwrite_first_result(tmp_path):
    path = tmp_path / "first.json"
    write_new(path, {"result": 1})
    with pytest.raises(FileExistsError):
        write_new(path, {"result": 2})
    assert read_json(path) == {"result": 1}


@pytest.fixture
def cli():
    spec = importlib.util.spec_from_file_location("review_cli_test", ROOT / "scripts/review-benchmark.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def scoring_args(tmp_path, round_data, pair):
    for name, value in [("round.json", round_data), ("a.json", pair[0]), ("b.json", pair[1])]:
        write_new(tmp_path / name, value)
    benchmark = freeze_benchmark(round_data, *pair)
    write_new(tmp_path / "benchmark.json", benchmark)
    return argparse.Namespace(round=tmp_path / "round.json", review_a=tmp_path / "a.json",
                              review_b=tmp_path / "b.json", adjudication=None,
                              benchmark=tmp_path / "benchmark.json", output=tmp_path / "first.json")


def test_actual_workflow_scoring_is_audited_and_reruns_are_exposed(cli, tmp_path, round_data, pair):
    args = scoring_args(tmp_path, round_data, pair)
    result = cli.score_with_audit(args)
    assert result["completed"] and result["acceptancePassed"]
    assert result["modelCalls"] == 0 and result["blindHoldoutVerified"] is False
    assert len(result["pairedQueries"][0]["strategies"]) == 5
    first_hash = digest(read_json(args.output))
    args.output = tmp_path / "second.json"
    repeated = cli.score_with_audit(args)
    assert repeated["executionAudit"]["attempt"] == 2
    assert repeated["executionAudit"]["previouslyExecuted"] is True
    assert digest(read_json(tmp_path / "first.json")) == first_hash
    assert len((tmp_path / "execution-log.jsonl").read_text().splitlines()) == 4


def test_edited_benchmark_is_rejected_before_execution(cli, tmp_path, round_data, pair):
    args = scoring_args(tmp_path, round_data, pair)
    benchmark = read_json(args.benchmark)
    benchmark["cases"][0]["qrels"][0]["grade"] = 1
    args.benchmark.write_text(json.dumps(benchmark))
    with pytest.raises(ReviewError, match="no longer matches"):
        cli.score_with_audit(args)
    assert not (tmp_path / "execution-log.jsonl").exists()


def test_failed_attempt_is_recorded_before_retry(cli, tmp_path, round_data, pair, monkeypatch):
    args = scoring_args(tmp_path, round_data, pair)
    real_score = cli.score

    async def fail(*_):
        raise RuntimeError("synthetic failure")

    monkeypatch.setattr(cli, "score", fail)
    with pytest.raises(RuntimeError, match="synthetic failure"):
        cli.score_with_audit(args)
    rows = [json.loads(line) for line in (tmp_path / "execution-log.jsonl").read_text().splitlines()]
    assert [row["event"] for row in rows] == ["started", "failed"]
    monkeypatch.setattr(cli, "score", real_score)
    assert cli.score_with_audit(args)["executionAudit"]["attempt"] == 2
