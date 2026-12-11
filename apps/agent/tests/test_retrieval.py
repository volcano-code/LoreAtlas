"""Synthetic bibliographic fixtures for the deterministic retrieval boundary."""

from __future__ import annotations

import copy
import hashlib
import json
import math
import random
from collections import Counter
from pathlib import Path

import pytest

import loreatlas_agent.retrieval as retrieval_module
from loreatlas_agent.catalogue import CatalogueUnavailable
from loreatlas_agent.retrieval import _bm25_scores, retrieve, tokenize, validate_snapshot


def source(identifier="source-a"):
    return {
        "id": identifier,
        "title": "Synthetic metadata source",
        "url": "https://example.org/metadata",
        "sourceType": "publisher",
        "checkedAt": "2026-10-20",
        "permissions": {
            "metadata": True,
            "embedding": False,
            "llmContext": False,
            "fullText": False,
        },
        "notes": "Test fixture; no source content is supplied.",
    }


def entity(identifier="test-reader"):
    return {
        "id": identifier,
        "name": "测试人物",
        "englishName": "Test Reader",
        "type": "character",
        "aliases": ["合成人物", "Fixture Reader"],
        "categories": ["fantasy", "aos", "30k", "40k"],
    }


def work(
    identifier,
    title="Archive",
    *,
    category="40k",
    entity_id=None,
    role="protagonist",
    chinese=False,
    aliases=None,
):
    return {
        "id": identifier,
        "title": title,
        "chineseTitle": None,
        "chineseTitleStatus": "none",
        "category": category,
        "author": "Test Author",
        "series": None,
        "sequence": None,
        "kind": "novel",
        "year": None,
        "intro": "Synthetic bibliographic fixture.",
        "introStatus": "bibliographic",
        "aliases": aliases or [],
        "verifiedChinese": chinese,
        "siteReadable": False,
        "sourceIds": ["source-a"],
        "entities": [
            {
                "entityId": entity_id,
                "role": role,
                "reviewStatus": "source_checked",
                "evidenceIds": ["source-a"],
            }
        ]
        if entity_id
        else [],
        "editions": [
            {
                "id": f"{identifier}-zh",
                "language": "zh-CN",
                "title": "测试版本",
                "publisher": "Synthetic Publisher",
                "translator": None,
                "isbn": None,
                "verification": "verified",
                "sourceIds": ["source-a"],
                "access": "external",
                "url": "https://example.org/edition",
            }
        ]
        if chinese
        else [],
    }


def snapshot(*works, entities=None, sources=None):
    result = {
        "datasetVersion": "synthetic-m4",
        "complete": True,
        "total": len(works),
        "works": list(works),
        "entities": entities or [entity()],
        "sources": sources or [source()],
    }
    result["revision"] = hashlib.sha256(
        json.dumps(result, sort_keys=True, ensure_ascii=False).encode()
    ).hexdigest()
    return result


def constraints(**values):
    return {
        "category": None,
        "entityId": None,
        "chineseOnly": False,
        "excludeWorkIds": [],
        "limit": 3,
        "spoilerPolicy": "none",
        **values,
    }


def ids(results):
    return [item["work"]["id"] for item in results]


def test_real_seed_is_accepted_without_changing_source_permissions():
    seed_path = Path(__file__).resolve().parents[3] / "data" / "catalogue.v1.json"
    seed = json.loads(seed_path.read_text())
    data = snapshot(*seed["works"], entities=seed["entities"], sources=seed["sources"])
    original = copy.deepcopy(data)
    validate_snapshot(data)
    matches = retrieve(
        data, "Gotrek", constraints(category="fantasy", entityId="gotrek-gurnisson"), "rerank"
    )
    assert matches
    assert data == original
    assert all(
        not row["permissions"][permission]
        for row in data["sources"]
        for permission in ("embedding", "llmContext", "fullText")
    )


def test_tokenizer_normalizes_unicode_and_preserves_chinese_bigrams():
    assert tokenize("ＴＨＥ Ｈｏｒｕｓ 赫鲁斯帝国") == ["horus", "赫鲁", "鲁斯", "斯帝", "帝国"]
    assert tokenize("刃") == ["刃"]
    assert tokenize("chaos") == ["chaos"]


def test_bm25_matches_hand_calculated_frequency_and_length_normalization():
    # Three documents of length 4, 2 and 3 give average length 3. The query
    # appears in two documents, so IDF is log(1 + 1.5/2.5).
    scores = _bm25_scores(
        {
            "long": Counter({"ash": 2, "other": 2}),
            "short": Counter({"ash": 1, "other": 1}),
            "absent": Counter({"different": 3}),
        },
        {"ash"},
    )
    inverse = math.log(1.6)
    assert scores["long"] == pytest.approx(inverse * 4.4 / 3.5)
    assert scores["short"] == pytest.approx(inverse * 2.2 / 1.9)
    assert scores["long"] > scores["short"]
    assert "absent" not in scores


@pytest.mark.parametrize("query", ["The Silver Lantern", "推荐 The Silver Lantern 小说"])
def test_multiword_title_has_lexical_recall_without_whole_query_substring(query):
    data = snapshot(work("wanted", "The Silver Lantern"), work("unrelated", "Copper Tower"))
    matches = retrieve(data, query, constraints(), "bm25")
    assert ids(matches) == ["wanted"]
    assert matches[0]["retrieval"]["channels"] == ["lexical"]
    assert matches[0]["retrieval"]["bm25Score"] > 0
    assert matches[0]["retrieval"]["rrfScore"] == 0


def test_chinese_work_and_entity_aliases_recall_metadata():
    data = snapshot(
        work("alias", "Silver Lantern", aliases=["银色灯塔"]),
        work("entity", "Bronze Map", entity_id="test-reader"),
    )
    assert ids(retrieve(data, "想了解银色灯塔的故事", constraints(), "bm25")) == ["alias"]
    assert ids(retrieve(data, "合成人物", constraints(), "bm25")) == ["entity"]


def test_fusion_uses_independent_ranked_channels_and_preserves_explanation():
    # The lexical title is stronger on one work; verified role is stronger on
    # the other. The two rank contributions therefore tie deterministically.
    data = snapshot(
        work("a-title", "Lantern", entity_id="test-reader", role="setting"),
        work("b-role", "Unrelated", entity_id="test-reader", role="protagonist"),
    )
    scope = constraints(entityId="test-reader")
    assert ids(retrieve(data, "Lantern Reader", scope, "bm25")) == ["a-title", "b-role"]
    matches = retrieve(data, "Lantern Reader", scope, "hybrid")
    assert ids(matches) == ["a-title", "b-role"]
    assert matches[0]["retrieval"]["rrfScore"] == pytest.approx(1 / 61 + 1 / 62, abs=1e-8)
    assert matches[1]["retrieval"]["rrfScore"] == pytest.approx(1 / 61 + 1 / 62, abs=1e-8)
    assert matches[0]["retrieval"]["channels"] == ["lexical", "entity"]
    assert matches[1]["retrieval"]["channels"] == ["lexical", "entity"]
    assert "BM25" in matches[0]["reason"]
    assert "背景关联" in matches[0]["reason"]
    assert "主角关联" in matches[1]["reason"]
    assert matches[1]["evidenceIds"] == ["source-a"]


def test_explicit_verified_entity_can_recall_when_words_do_not_match():
    data = snapshot(work("a", "Lantern", entity_id="test-reader"))
    scope = constraints(entityId="test-reader")
    assert retrieve(data, "Unsupportedword", scope, "bm25") == []
    matches = retrieve(data, "Unsupportedword", scope, "hybrid")
    assert ids(matches) == ["a"]
    assert matches[0]["retrieval"]["channels"] == ["entity"]
    assert matches[0]["retrieval"]["bm25Score"] == 0


def test_feature_rerank_prioritizes_exact_alias_then_verified_role():
    data = snapshot(
        work("a-setting", "Other Title", aliases=["银灯"], entity_id="test-reader", role="setting"),
        work("b-hero", "银灯序章", entity_id="test-reader", role="protagonist"),
    )
    matches = retrieve(data, "银灯", constraints(entityId="test-reader"), "rerank")
    assert ids(matches) == ["a-setting", "b-hero"]
    assert matches[0]["retrieval"]["featureScore"] == 13
    assert matches[1]["retrieval"]["featureScore"] == 7
    assert "书名／别名、角色关联和词项覆盖重排" in matches[0]["reason"]
    role_only = retrieve(data, "合成人物", constraints(entityId="test-reader"), "rerank")
    assert ids(role_only) == ["b-hero", "a-setting"]


@pytest.mark.parametrize("strategy", ["bm25", "hybrid", "rerank"])
def test_contentful_unknown_query_cannot_fall_back_to_category(strategy):
    data = snapshot(work("a", "Lantern"), work("b", "Tower"))
    assert retrieve(data, "40k 量子仙人掌纪事", constraints(category="40k"), strategy) == []
    assert retrieve(data, "chaosquasars", constraints(category="aos"), strategy) == []


@pytest.mark.parametrize("strategy", ["bm25", "hybrid", "rerank"])
@pytest.mark.parametrize("query", ["虚构星鹿档案", "Archive unknownsyntheticword"])
def test_partial_generic_word_match_does_not_hide_unsupported_query_terms(strategy, query):
    data = snapshot(work("archive", "Archive", aliases=["银灯档案"]))
    # The familiar word 档案 / Archive is supported, while the requested subject
    # is absent. The closed metadata vocabulary must not drop the unknown terms.
    assert retrieve(data, query, constraints(category="40k"), strategy) == []


@pytest.mark.parametrize("strategy", ["bm25", "hybrid", "rerank"])
def test_supported_terms_may_come_from_different_fields_or_eligible_works(strategy):
    first = work("first", "Silver Lantern")
    first["author"] = "Obsidian"
    first["series"] = "Copper"
    second = work("second", "Tower")
    data = snapshot(first, second)
    assert ids(retrieve(data, "Silver Obsidian Copper", constraints(), strategy)) == ["first"]
    # Vocabulary support is corpus-wide, not a new all-terms-per-work filter.
    assert set(ids(retrieve(data, "Silver Tower", constraints(), strategy))) == {"first", "second"}


def test_vocabulary_support_uses_only_hard_filtered_metadata():
    data = snapshot(
        work("first", "Lantern"),
        work("other-category", "Obsidian", category="fantasy", entity_id="test-reader"),
    )
    assert retrieve(data, "Lantern Obsidian", constraints(category="40k"), "hybrid") == []
    assert (
        retrieve(data, "Lantern Obsidian", constraints(excludeWorkIds=["other-category"]), "hybrid")
        == []
    )
    # An unassociated entity's alias is not evidence in the eligible corpus.
    assert retrieve(data, "Lantern 合成人物", constraints(category="40k"), "hybrid") == []


@pytest.mark.parametrize("strategy", ["hybrid", "rerank"])
def test_explicit_entity_keeps_verified_relation_recall_despite_unknown_terms(strategy):
    data = snapshot(work("archive", "Archive", entity_id="test-reader"))
    matches = retrieve(
        data, "Archive unknownsyntheticword", constraints(entityId="test-reader"), strategy
    )
    assert ids(matches) == ["archive"]
    assert "entity" in matches[0]["retrieval"]["channels"]
    assert matches[0]["evidenceIds"] == ["source-a"]


def _naive_document(row, entities):
    """Independent full-vocabulary reference for the statistics optimization."""
    fields = [
        row["title"],
        row["chineseTitle"] or "",
        *row["aliases"],
        row["author"],
        row["series"] or "",
        row["intro"],
    ]
    for relation in row["entities"]:
        linked = entities[relation["entityId"]]
        fields += [linked["name"], linked["englishName"], *linked["aliases"]]
    return Counter(token for field in fields for token in tokenize(field))


@pytest.mark.parametrize("strategy", ["bm25", "hybrid", "rerank"])
def test_query_projected_statistics_match_naive_full_counters_and_ranking(strategy, monkeypatch):
    rng = random.Random(20261021)
    entity_rows = []
    for index in range(6):
        linked = entity(f"reader-{index}")
        linked["aliases"] = [
            f"marker-{index}",
            rng.choice(["银色灯塔", "星港行记"]),
            rng.choice(["Alpha Alpha", "Lantern", "Ember"]),
        ]
        entity_rows.append(linked)
    entities = {row["id"]: row for row in entity_rows}
    rows = []
    for index in range(15):
        row = work(
            f"work-{index}",
            rng.choice(["Alpha Lantern", "Ember", "银色灯塔"]),
            aliases=["Alpha Lantern 银色灯塔"] if index == 0 else [],
        )
        row["author"] = rng.choice(["Alpha", "Synthetic Writer"])
        row["series"] = rng.choice([None, "Lantern Lantern", "星港行记"])
        row["entities"] = [
            {
                "entityId": linked["id"],
                "role": "setting",
                "reviewStatus": "source_checked",
                "evidenceIds": ["source-a"],
            }
            for linked in rng.sample(entity_rows, rng.randint(0, 6))
        ]
        rows.append(row)
    data = snapshot(*rows, entities=entity_rows)
    query = "Alpha Lantern 银色灯塔"
    terms = set(tokenize(query))
    entity_stats = {
        key: retrieval_module._metadata_stats(
            [value["name"], value["englishName"], *value["aliases"]], terms
        )
        for key, value in entities.items()
    }
    naive = {row["id"]: _naive_document(row, entities) for row in rows}
    projected = {row["id"]: retrieval_module._document(row, entity_stats, terms) for row in rows}
    for key, stats in projected.items():
        assert stats.length == sum(naive[key].values())
        assert stats.frequencies == Counter(
            {term: naive[key][term] for term in terms if naive[key][term]}
        )
    assert _bm25_scores(naive, terms) == _bm25_scores(
        {key: value.frequencies for key, value in projected.items()},
        terms,
        lengths={key: value.length for key, value in projected.items()},
    )
    optimized = retrieve(data, query, constraints(), strategy)

    def full_counter_document(row, entity_statistics, query_terms):
        complete = _naive_document(row, entities)
        return retrieval_module._DocumentStats(complete, sum(complete.values()))

    monkeypatch.setattr(retrieval_module, "_document", full_counter_document)
    assert retrieve(data, query, constraints(), strategy) == optimized


def test_shared_entity_is_tokenized_once_per_run_without_persistent_cache(monkeypatch):
    linked = entity()
    linked["aliases"] = ["SharedObservatory"]
    data = snapshot(
        *(work(f"work-{index}", "Lantern", entity_id="test-reader") for index in range(30)),
        entities=[linked],
    )
    calls = Counter()
    original_tokenize = tokenize

    def counted_tokenize(value):
        calls[value] += 1
        return original_tokenize(value)

    monkeypatch.setattr(retrieval_module, "tokenize", counted_tokenize)
    assert len(retrieve(data, "Lantern", constraints(), "bm25")) == 30
    assert calls["SharedObservatory"] == 1
    assert calls[linked["name"]] == 1
    changed_entity = copy.deepcopy(linked)
    changed_entity["aliases"] = ["FreshObservatory"]
    changed = snapshot(*data["works"], entities=[changed_entity])
    assert changed["revision"] != data["revision"]
    assert len(retrieve(changed, "FreshObservatory", constraints(), "bm25")) == 30
    # The normalized query and the new entity field are each tokenized once.
    assert calls["freshobservatory"] == 1
    assert calls["FreshObservatory"] == 1
    assert calls[linked["name"]] == 2


def test_category_only_browsing_is_explicit_and_does_not_claim_lexical_match():
    data = snapshot(work("a", "Lantern"), work("b", "Tower", category="fantasy"))
    scope = constraints(category="40k")
    assert retrieve(data, "推荐 40k 小说", scope, "bm25") == []
    matches = retrieve(data, "推荐 40k 小说", scope, "hybrid")
    assert ids(matches) == ["a"]
    assert matches[0]["retrieval"]["channels"] == ["category"]
    assert matches[0]["retrieval"]["bm25Score"] == 0


@pytest.mark.parametrize("strategy", ["bm25", "hybrid", "rerank"])
def test_all_hard_constraints_are_applied_before_retrieval(strategy):
    data = snapshot(
        work("valid", "Lantern", entity_id="test-reader", chinese=True),
        work("excluded", "Lantern Lantern", entity_id="test-reader", chinese=True),
        work("no-chinese", "Lantern", entity_id="test-reader"),
        work(
            "wrong-category", "Lantern", category="fantasy", entity_id="test-reader", chinese=True
        ),
        work("wrong-entity", "Lantern", chinese=True),
    )
    scope = constraints(
        category="40k", entityId="test-reader", chineseOnly=True, excludeWorkIds=["excluded"]
    )
    matches = retrieve(data, "Lantern", scope, strategy)
    assert ids(matches) == ["valid"]
    # Excluded high-frequency documents cannot influence the scoped BM25 score.
    one = snapshot(copy.deepcopy(data["works"][0]))
    expected = retrieve(one, "Lantern", scope, strategy)
    assert matches[0]["retrieval"] == expected[0]["retrieval"]


def test_explicit_entity_scope_never_relaxes_when_it_has_no_eligible_work():
    data = snapshot(work("a", "Lantern", category="fantasy", entity_id="test-reader"))
    assert (
        retrieve(data, "Lantern", constraints(category="40k", entityId="test-reader"), "hybrid")
        == []
    )
    assert retrieve(data, "Lantern", constraints(entityId="missing-entity"), "hybrid") == []


def test_evidence_uses_distinct_verified_relation_sources():
    row = work("a", "Lantern", entity_id="test-reader")
    row["sourceIds"] = ["source-a", "source-b"]
    data = snapshot(row, sources=[source(), source("source-b")])
    match = retrieve(data, "Lantern", constraints(entityId="test-reader"), "hybrid")[0]
    assert match["evidenceIds"] == ["source-a"]
    assert data["sources"][0]["permissions"] == {
        "metadata": True,
        "embedding": False,
        "llmContext": False,
        "fullText": False,
    }


def test_new_snapshot_is_used_without_stale_index_and_inputs_are_unchanged():
    first = snapshot(work("a", "Lantern"))
    original = copy.deepcopy(first)
    assert retrieve(first, "Obsidian", constraints(), "rerank") == []
    changed = snapshot(work("a", "Lantern"), work("new", "Obsidian"))
    assert changed["revision"] != first["revision"]
    assert ids(retrieve(changed, "Obsidian", constraints(), "rerank")) == ["new"]
    assert first == original


def test_equal_scores_are_deterministic_and_candidates_are_bounded_before_limit():
    data = snapshot(*(work(f"work-{index:03}", "Lantern") for index in range(120)))
    result = retrieve(data, "Lantern", constraints(limit=1), "rerank")
    data["works"].reverse()
    assert len(result) == 100
    assert ids(result) == ids(retrieve(data, "Lantern", constraints(limit=1), "rerank"))
    assert ids(result) == [f"work-{index:03}" for index in range(100)]


@pytest.mark.parametrize(
    "change",
    [
        lambda data: data.update(complete=False),
        lambda data: data.update(total=2),
        lambda data: data.update(total=True),
        lambda data: data.update(revision="not-a-revision"),
        lambda data: data["works"].append(copy.deepcopy(data["works"][0])),
        lambda data: data["entities"].append(copy.deepcopy(data["entities"][0])),
        lambda data: data["sources"].append(copy.deepcopy(data["sources"][0])),
        lambda data: data["works"][0].update(sourceIds=["missing-source"]),
        lambda data: data["works"][0].update(sourceIds=["source-a", "source-a"]),
        lambda data: data["works"][0].update(siteReadable=True),
        lambda data: data["works"][0].update(verifiedChinese=True),
        lambda data: data["works"][0].update(sequence=float("nan")),
        lambda data: data["works"][0].update(fullText="Unexpected private content"),
        lambda data: data["sources"][0]["permissions"].update(metadata=False),
        lambda data: data["sources"][0]["permissions"].update(metadata="true"),
        lambda data: data["sources"][0].update(url="https://user:password@example.org"),
        lambda data: data["sources"][0].update(checkedAt="2026-02-30"),
    ],
)
def test_malformed_or_unpermitted_snapshot_fails_closed_without_upstream_text(change):
    data = snapshot(work("a", "Untrusted title must not leak"))
    change(data)
    with pytest.raises(CatalogueUnavailable, match="^Invalid catalogue snapshot$"):
        retrieve(data, "Lantern", constraints(), "rerank")


@pytest.mark.parametrize(
    "change",
    [
        lambda row: row["entities"][0].update(entityId="missing-entity"),
        lambda row: row["entities"][0].update(evidenceIds=["missing-source"]),
        lambda row: row["entities"][0].update(name="Unverified display name"),
        lambda row: row["entities"][0].update(reviewStatus="unreviewed"),
        lambda row: row["entities"].append(copy.deepcopy(row["entities"][0])),
        lambda row: row["editions"][0].update(sourceIds=["missing-source"]),
        lambda row: row["editions"][0].update(url="http://example.org"),
        lambda row: row["editions"][0].update(language="other"),
        lambda row: row["editions"][0].update(verification="unverified"),
    ],
)
def test_dangling_inconsistent_relation_and_edition_evidence_is_rejected(change):
    row = work("a", entity_id="test-reader", chinese=True)
    change(row)
    with pytest.raises(CatalogueUnavailable):
        validate_snapshot(snapshot(row))


def test_edition_ids_are_globally_unique():
    first, second = work("a", chinese=True), work("b", chinese=True)
    second["editions"][0]["id"] = first["editions"][0]["id"]
    with pytest.raises(CatalogueUnavailable):
        validate_snapshot(snapshot(first, second))


def test_snapshot_size_and_collection_bounds_are_enforced():
    data = snapshot(*(work(f"work-{index:03}") for index in range(501)))
    with pytest.raises(CatalogueUnavailable):
        validate_snapshot(data)
    data = snapshot(work("a"))
    data["unexpected"] = "x" * (4 * 1024 * 1024)
    with pytest.raises(CatalogueUnavailable):
        validate_snapshot(data)


def test_malicious_query_is_treated_only_as_text(tmp_path):
    target = tmp_path / "must-not-exist"
    query = f"__import__('pathlib').Path('{target}').write_text('owned')"
    matches = retrieve(snapshot(work("a", "Lantern")), query, constraints(category="40k"), "hybrid")
    # A path may contain a word such as "test" from the synthetic author;
    # literal keyword matches are allowed, query execution or category fallback is not.
    assert all(row["retrieval"]["channels"] == ["lexical"] for row in matches)
    assert not target.exists()


@pytest.mark.parametrize("invalid", [[], None, "40k", 1])
def test_invalid_constraint_container_does_not_reach_scoring(invalid):
    with pytest.raises(ValueError, match="Invalid retrieval input"):
        retrieve(snapshot(work("a")), "Lantern", invalid, "bm25")
