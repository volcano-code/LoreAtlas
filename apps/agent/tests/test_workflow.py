import copy

import httpx
import pytest
from fastapi.testclient import TestClient

from loreatlas_agent.api import create_app
from loreatlas_agent.catalogue import CatalogueTools, CatalogueUnavailable, ToolBudgetExceeded
from loreatlas_agent.models import RecommendationRequest
from loreatlas_agent.workflow import RecommendationWorkflow, includes_name

# These are explicitly synthetic, project-owned test fixtures, not Warhammer bibliography.
ENTITIES = [
    {"id": "test-reader", "name": "测试人物", "englishName": "Test Reader",
     "aliases": ["读者甲"], "categories": ["30k"]},
    {"id": "test-faction", "name": "测试派系", "englishName": "Test Faction",
     "aliases": [], "categories": ["40k"]},
]


def make_work(work_id="test-first", category="30k", chinese=True):
    return {
        "id": work_id, "title": "Synthetic First Work", "category": category,
        "author": "Test Author", "verifiedChinese": chinese, "siteReadable": False,
        "sourceIds": ["test-source"],
        "entities": [{"entityId": "test-reader", "role": "protagonist",
                      "evidenceIds": ["test-source"], "reviewStatus": "source_checked"}],
        "editions": [{"id": "test-zh", "language": "zh-CN", "verification": "verified",
                      "sourceIds": ["test-source"]}] if chinese else [],
    }


class Upstream:
    def __init__(self, works=None, honor_filters=True):
        self.works = works if works is not None else [make_work()]
        self.honor_filters = honor_filters
        self.requests = []

    def __call__(self, request):
        self.requests.append(request)
        if request.url.path == "/api/v1/entities":
            category = request.url.params.get("category")
            items = [e for e in ENTITIES if not category or category in e["categories"]]
            return httpx.Response(200, json={"items": items})
        if request.url.path == "/api/v1/works":
            items = self.works
            if self.honor_filters:
                category = request.url.params.get("category")
                q = request.url.params.get("q", "")
                items = [w for w in items if not category or w["category"] == category]
                if q:
                    items = [w for w in items if q.casefold() in w["title"].casefold()]
            return httpx.Response(200, json={"items": items, "total": len(items)})
        return httpx.Response(404)


async def run(payload, upstream):
    async with httpx.AsyncClient(
        base_url="http://catalogue.test", transport=httpx.MockTransport(upstream)
    ) as client:
        return await RecommendationWorkflow(client).run(RecommendationRequest(**payload))


async def test_alias_resolves_with_source_evidence():
    source = Upstream()
    result = await run({"query": "我想看30K读者甲相关小说"}, source)
    assert result.constraints["category"] == "30k"
    assert result.constraints["entityId"] == "test-reader"
    assert [item.work["id"] for item in result.items] == ["test-first"]
    assert result.items[0].evidenceIds == ["test-source"]
    assert result.mode == "catalogue_workflow" and result.toolCalls == 2
    assert len(result.steps) == 4


async def test_explicit_category_conflict_calls_no_tools():
    source = Upstream()
    result = await run({"query": "30K小说", "category": "40k"}, source)
    assert result.items == [] and result.toolCalls == 0
    assert "冲突" in result.warnings[0]


async def test_multiple_categories_require_clarification():
    result = await run({"query": "推荐30K和40K小说"}, Upstream())
    assert not result.items and result.toolCalls == 0


async def test_multiple_entities_require_clarification():
    result = await run({"query": "测试人物和测试派系"}, Upstream())
    assert not result.items and result.toolCalls == 1
    assert any("多个对象" in value for value in result.warnings)


async def test_unknown_entity_does_not_relax_filter():
    result = await run({"query": "推荐30K小说", "entityId": "missing"}, Upstream())
    assert not result.items and result.toolCalls == 1


async def test_unknown_query_does_not_fall_back_to_all_works():
    source = Upstream()
    result = await run({"query": "不存在的宇宙之王"}, source)
    assert not result.items
    assert source.requests[-1].url.params["q"] == "不存在的宇宙之王"


async def test_exclusions_and_chinese_requirement_are_combined():
    works = [make_work(), make_work("test-second", chinese=False)]
    result = await run({"query": "测试人物", "chineseOnly": True,
                        "excludeWorkIds": ["test-first"]}, Upstream(works))
    assert not result.items


async def test_malicious_or_broken_upstream_cannot_break_category_filter():
    result = await run({"query": "30K小说"}, Upstream([make_work(category="40k")], False))
    assert not result.items


async def test_claimed_chinese_flag_without_verified_edition_is_rejected():
    work = make_work()
    work["editions"][0]["verification"] = "unverified"
    result = await run({"query": "30K小说", "chineseOnly": True}, Upstream([work]))
    assert not result.items


async def test_missing_relation_evidence_is_rejected():
    work = make_work()
    work["entities"][0]["evidenceIds"] = ["not-a-source"]
    result = await run({"query": "测试人物"}, Upstream([work]))
    assert not result.items


async def test_duplicate_work_and_missing_source_are_removed():
    work = make_work()
    missing = make_work("test-missing")
    missing["sourceIds"] = []
    result = await run({"query": "30K小说"}, Upstream([work, copy.deepcopy(work), missing]))
    assert len(result.items) == 1


async def test_result_limit_is_enforced_independently():
    result = await run({"query": "30K小说", "limit": 2},
                       Upstream([make_work(f"test-{i}") for i in range(8)]))
    assert len(result.items) == 2


async def test_only_generic_recommendation_requests_more_information():
    result = await run({"query": "请推荐小说"}, Upstream())
    assert not result.items and result.toolCalls == 1


async def test_upstream_failure_is_not_presented_as_empty_success():
    def fail(_request):
        return httpx.Response(500, text="private server details")
    with pytest.raises(CatalogueUnavailable):
        await run({"query": "30K小说"}, fail)


async def test_tool_budget_and_path_allowlist():
    async with httpx.AsyncClient(
        base_url="http://catalogue.test", transport=httpx.MockTransport(Upstream())
    ) as client:
        tools = CatalogueTools(client, max_calls=1)
        with pytest.raises(ValueError):
            await tools.get("http://untrusted.example/secrets")
        await tools.get("/api/v1/entities")
        with pytest.raises(ToolBudgetExceeded):
            await tools.get("/api/v1/entities")
        assert tools.calls == 1


def test_short_aliases_do_not_match_inside_other_words():
    assert not includes_name("chaos novels", "aos")
    assert includes_name("aos 小说", "aos")


async def test_plain_chinese_constraint_is_not_discarded_after_entity_match():
    result = await run({"query": "30k 测试人物，只要中文"}, Upstream([make_work(chinese=False)]))
    assert result.constraints["chineseOnly"] is True
    assert not result.items


async def test_natural_language_maximum_one_is_hard_constraint():
    result = await run({"query": "30k 测试人物，最多一本"},
                       Upstream([make_work("test-a"), make_work("test-b")]))
    assert result.constraints["limit"] == 1
    assert len(result.items) == 1


async def test_negative_entity_request_is_not_inverted_into_recommendation():
    result = await run({"query": "30k 不要测试人物"}, Upstream())
    assert not result.items and result.toolCalls == 0
    assert any("否定条件" in warning for warning in result.warnings)


async def test_no_spoilers_is_supported_without_false_negative_constraint():
    result = await run({"query": "30k 测试人物，不要剧透"}, Upstream())
    assert len(result.items) == 1


def test_api_validates_and_redacts_upstream_errors():
    with TestClient(
        create_app(httpx.MockTransport(lambda request: httpx.Response(500, text="secret")))
    ) as client:
        assert client.get("/health").json()["llmEnabled"] is False
        invalid = client.post("/v1/recommendations", json={"query": " ", "category": "wrong"})
        assert invalid.status_code == 422
        failed = client.post("/v1/recommendations", json={"query": "30K小说"})
        assert failed.status_code == 503
        assert "secret" not in failed.text
        assert failed.json()["error"]["code"] == "CATALOGUE_UNAVAILABLE"
        assert failed.headers["X-Request-Id"]


def test_api_rejects_unbounded_requests_and_unknown_parameters():
    with TestClient(create_app(httpx.MockTransport(Upstream()))) as client:
        for body in [{"query": "30K", "limit": 6}, {"query": "30K", "userId": "other-user"},
                     {"query": "x" * 501}, {"query": "30K", "excludeWorkIds": ["../secret"]}]:
            assert client.post("/v1/recommendations", json=body).status_code == 422


def test_api_success_contains_real_source_ids_and_no_generated_claims():
    with TestClient(create_app(httpx.MockTransport(Upstream()))) as client:
        response = client.post("/v1/recommendations", json={"query": "测试人物"})
        assert response.status_code == 200
        result = response.json()
        assert result["mode"] == "catalogue_workflow"
        assert result["items"][0]["evidenceIds"] == ["test-source"]


def test_chunked_body_cannot_bypass_request_size_limit():
    with TestClient(create_app(httpx.MockTransport(Upstream()))) as client:
        response = client.post("/v1/recommendations",
                               content=iter([b'{"query":"30K"}', b" " * 65_536]),
                               headers={"Transfer-Encoding": "chunked"})
        assert "content-length" not in response.request.headers
        assert response.status_code == 413
        assert response.json()["error"]["code"] == "BODY_TOO_LARGE"


def test_full_account_shelf_exclusions_fit_the_bounded_api():
    # A full shelf of maximum-length catalogue IDs still fits the HTTP byte bound.
    ids = [f"work-{index:03d}-" + "x" * 111 for index in range(500)]
    upstream = Upstream([make_work(ids[0]), make_work("test-unread")])
    with TestClient(create_app(httpx.MockTransport(upstream))) as client:
        response = client.post("/v1/recommendations", json={
            "query": "测试人物", "excludeWorkIds": ids,
        })
        assert response.status_code == 200
        assert len(response.json()["constraints"]["excludeWorkIds"]) == 500
        assert [item["work"]["id"] for item in response.json()["items"]] == ["test-unread"]
        assert client.post("/v1/recommendations", json={
            "query": "测试人物", "excludeWorkIds": [*ids, "one-too-many"],
        }).status_code == 422


async def test_maximum_length_catalogue_id_is_valid_in_verified_results():
    work_id = "w" * 120
    result = await run({"query": "测试人物"}, Upstream([make_work(work_id)]))
    assert [item.work["id"] for item in result.items] == [work_id]


def test_total_deadline_returns_explicit_timeout(monkeypatch):
    import asyncio

    monkeypatch.setenv("LOREATLAS_AGENT_TIMEOUT_SECONDS", "0.03")
    async def slow(_request):
        await asyncio.sleep(0.2)
        return httpx.Response(200, json={"items": []})
    with TestClient(create_app(httpx.MockTransport(slow))) as client:
        response = client.post("/v1/recommendations", json={"query": "30K"})
        assert response.status_code == 504
        assert response.json()["error"]["code"] == "WORKFLOW_TIMEOUT"
