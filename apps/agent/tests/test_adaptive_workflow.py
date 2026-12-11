"""Execution boundaries exercised through the real conditional LangGraph."""

import asyncio
import copy
import threading
import time

import httpx
import pytest
from fastapi.testclient import TestClient
from test_retrieval import entity, snapshot, work

from loreatlas_agent.api import create_app
from loreatlas_agent.catalogue import CatalogueUnavailable
from loreatlas_agent.models import RecommendationRequest
from loreatlas_agent.planner import PlannerUnavailable
from loreatlas_agent.workflow import RecommendationWorkflow


class SnapshotServer:
    def __init__(self, data):
        self.data = data
        self.paths = []

    def __call__(self, request):
        self.paths.append(request.url.path)
        assert request.url.path == "/api/v1/catalog/snapshot"
        return httpx.Response(200, json=self.data)


class ScriptedPlanner:
    def __init__(self, *actions):
        self.actions = iter(actions)
        self.observations = []

    async def choose(self, query, observation):
        self.observations.append((query, copy.deepcopy(observation)))
        action = next(self.actions)
        if isinstance(action, Exception):
            raise action
        return action


async def run(server, query="40K", strategy="rerank", planner=None, **constraints):
    async with httpx.AsyncClient(
        base_url="http://catalogue.test", transport=httpx.MockTransport(server)
    ) as client:
        return await RecommendationWorkflow(client, planner=planner).run(
            RecommendationRequest(query=query, strategy=strategy, **constraints)
        )


@pytest.mark.parametrize("strategy", ["bm25", "hybrid", "rerank"])
async def test_fixed_retrieval_uses_one_atomic_snapshot_and_no_model(strategy):
    server = SnapshotServer(snapshot(work("one", title="Uncommon Archive")))
    planner = ScriptedPlanner(AssertionError("Fixed strategies must not call a model"))
    result = await run(server, query="Uncommon Archive", strategy=strategy, planner=planner)
    assert [item.work["id"] for item in result.items] == ["one"]
    assert result.toolCalls == 1 and result.execution.modelCalls == 0
    assert result.execution.planner == "fixed"
    assert result.execution.corpusRevision == server.data["revision"]
    assert result.execution.candidateCount == 1
    assert result.mode == "hybrid_retrieval"
    assert result.items[0].retrieval is not None
    assert not result.execution.vectorUsed and not planner.observations
    assert [event.sequence for event in result.trace] == list(range(1, len(result.trace) + 1))


async def test_rule_policy_path_changes_with_observed_candidates():
    enough = await run(
        SnapshotServer(snapshot(work("one", title="Archive"))),
        query="Archive",
        strategy="agent",
        limit=1,
    )
    browse = await run(SnapshotServer(snapshot(work("one"), work("two"))), strategy="agent")
    assert enough.execution.retrievals == ["search_bm25"]
    assert browse.execution.retrievals == ["search_bm25", "search_hybrid", "rerank"]
    assert enough.execution.planner == browse.execution.planner == "policy"
    assert enough.execution.modelCalls == browse.execution.modelCalls == 0
    assert enough.mode == browse.mode == "adaptive_catalogue"
    assert browse.execution.reranker == "feature"


async def test_unknown_query_cannot_trigger_category_fallback():
    result = await run(
        SnapshotServer(snapshot(work("one"))), query="40K 未收录的测试对象", strategy="agent"
    )
    assert result.items == []
    assert result.execution.stopReason == "no_match"
    assert result.execution.retrievals == ["search_bm25", "search_hybrid"]


@pytest.mark.parametrize(
    "query,kwargs",
    [
        ("30K 和 40K", {}),
        ("40K", {"category": "30k"}),
        ("不要测试人物", {}),
    ],
)
async def test_ambiguous_or_negative_constraints_stop_before_http_or_model(query, kwargs):
    server = SnapshotServer(snapshot(work("one")))
    planner = ScriptedPlanner()
    result = await run(server, query=query, strategy="agent", planner=planner, **kwargs)
    assert result.items == [] and result.toolCalls == 0 and not server.paths
    assert result.execution.stopReason == "clarification"
    assert result.execution.modelCalls == 0 and not planner.observations


async def test_generic_query_requests_clarification_without_model():
    planner = ScriptedPlanner()
    result = await run(
        SnapshotServer(snapshot(work("one"))), query="请推荐小说", strategy="agent", planner=planner
    )
    assert result.execution.stopReason == "clarification"
    assert not result.items and not planner.observations


async def test_model_planner_sees_only_query_and_aggregate_observations():
    server = SnapshotServer(
        snapshot(
            work("one", entity_id="test-reader", chinese=True),
            work("two", entity_id="test-reader", chinese=True),
        )
    )
    planner = ScriptedPlanner("search_hybrid", "finish")
    result = await run(
        server,
        query="测试人物",
        strategy="agent",
        planner=planner,
        chineseOnly=True,
        excludeWorkIds=["one"],
        limit=1,
    )
    assert [item.work["id"] for item in result.items] == ["two"]
    assert result.execution.modelCalls == 2 and result.execution.planner == "llm"
    assert result.constraints["excludeWorkIds"] == ["one"]
    assert result.constraints["entityId"] == "test-reader"
    assert result.execution.stopReason == "completed"
    assert planner.observations[0] == (
        "测试人物",
        {
            "candidateCount": 0,
            "desiredCount": 1,
            "actions": [],
            "lastAction": None,
        },
    )
    assert planner.observations[1][1]["candidateCount"] == 1
    assert set(planner.observations[1][1]) == {
        "candidateCount",
        "desiredCount",
        "actions",
        "lastAction",
    }


@pytest.mark.parametrize(
    "actions",
    [
        ("finish",),
        ("rerank",),
        ("delete_database",),
        ("search_bm25", "search_bm25"),
        ("search_hybrid", "search_bm25"),
        ("search_hybrid", "rerank", "search_bm25"),
    ],
)
async def test_model_actions_are_checked_for_registration_order_and_repetition(actions):
    planner = ScriptedPlanner(*actions)
    result = await run(
        SnapshotServer(snapshot(work("one"), work("two"))), strategy="agent", planner=planner
    )
    assert result.execution.stopReason == "provider_error"
    assert result.execution.planner == "llm"
    assert result.execution.modelCalls == len(actions)
    assert not result.items and any(event.status == "blocked" for event in result.trace)


async def test_model_attempt_budget_is_enforced_with_explicit_partial_result():
    planner = ScriptedPlanner(
        "search_bm25", "search_hybrid", "rerank", AssertionError("Fourth model call must not occur")
    )
    result = await run(
        SnapshotServer(snapshot(work("one"), work("two"))), strategy="agent", planner=planner
    )
    assert result.execution.modelCalls == 3 and len(planner.observations) == 3
    assert result.execution.stopReason == "budget" and len(result.items) == 2
    assert len(result.trace) <= 32 and result.toolCalls == 1
    assert any("预算" in warning for warning in result.warnings)


async def test_provider_failure_is_sanitized_and_never_silently_replaced_by_policy():
    planner = ScriptedPlanner("search_hybrid", PlannerUnavailable("private-provider-detail"))
    result = await run(SnapshotServer(snapshot(work("one"))), strategy="agent", planner=planner)
    assert result.execution.planner == "llm" and result.execution.modelCalls == 2
    assert result.execution.stopReason == "provider_error" and not result.items
    assert "private-provider-detail" not in result.model_dump_json()


async def test_model_can_request_clarification_without_retrieval():
    result = await run(
        SnapshotServer(snapshot(work("one"))), strategy="agent", planner=ScriptedPlanner("clarify")
    )
    assert result.execution.stopReason == "clarification" and result.execution.modelCalls == 1
    assert result.execution.retrievals == [] and not result.items


async def test_every_run_observes_new_snapshot_without_stale_candidates():
    server = SnapshotServer(snapshot(work("old")))
    async with httpx.AsyncClient(
        base_url="http://catalogue.test", transport=httpx.MockTransport(server)
    ) as client:
        workflow = RecommendationWorkflow(client)
        payload = RecommendationRequest(query="40K", strategy="rerank")
        before = await workflow.run(payload)
        server.data = snapshot(work("new"))
        after = await workflow.run(payload)
    assert [item.work["id"] for item in before.items] == ["old"]
    assert [item.work["id"] for item in after.items] == ["new"]
    assert before.execution.corpusRevision != after.execution.corpusRevision
    assert len(server.paths) == 2


async def test_final_verifier_rejects_candidates_not_in_snapshot(monkeypatch):
    def altered_retrieval(data, query, constraints, strategy):
        return [{"work": work("forged"), "reason": "Untrusted", "evidenceIds": ["source-a"]}]

    monkeypatch.setattr("loreatlas_agent.workflow.retrieve", altered_retrieval)
    result = await run(SnapshotServer(snapshot(work("one"))))
    assert not result.items and any("核验" in event.detail for event in result.trace)
    assert any("排除" in warning for warning in result.warnings)


async def test_final_verifier_deduplicates_even_if_scoring_returns_duplicates(monkeypatch):
    def duplicate_retrieval(data, query, constraints, strategy):
        item = {"work": data["works"][0], "reason": "Synthetic", "evidenceIds": ["source-a"]}
        return [item, item]

    monkeypatch.setattr("loreatlas_agent.workflow.retrieve", duplicate_retrieval)
    result = await run(SnapshotServer(snapshot(work("one"))))
    assert [item.work["id"] for item in result.items] == ["one"]


async def test_cpu_deadline_preserves_actual_worker_slots_after_request_cancellation(monkeypatch):
    release = threading.Event()
    lock = threading.Lock()
    started_workers = 0

    def blocked_retrieval(*args):
        nonlocal started_workers
        with lock:
            started_workers += 1
        release.wait(timeout=2)
        return []

    monkeypatch.setattr("loreatlas_agent.workflow.retrieve", blocked_retrieval)
    server = SnapshotServer(snapshot(work("one")))
    async with httpx.AsyncClient(
        base_url="http://catalogue.test", transport=httpx.MockTransport(server)
    ) as client:
        workflow = RecommendationWorkflow(client, timeout_seconds=0.06)
        payload = RecommendationRequest(query="40K", strategy="rerank")
        started = time.monotonic()
        try:
            outcomes = await asyncio.gather(
                workflow.run(payload), workflow.run(payload), return_exceptions=True
            )
            assert all(isinstance(value, TimeoutError) for value in outcomes)
            assert time.monotonic() - started < 1
            assert started_workers == 2 and len(workflow._cpu_tasks) == 2
            with pytest.raises(TimeoutError):
                await workflow.run(payload)
            assert started_workers == 2  # Cancellation did not release an active worker slot.
        finally:
            release.set()
            await asyncio.gather(*workflow._cpu_tasks, return_exceptions=True)
        assert not workflow._cpu_tasks


async def test_invalid_or_incomplete_snapshot_is_upstream_failure():
    data = snapshot(work("one"))
    data["complete"] = False
    with pytest.raises(CatalogueUnavailable):
        await run(SnapshotServer(data))


async def test_unknown_entity_and_mismatched_category_are_not_relaxed():
    data = snapshot(
        work("one", entity_id="test-reader"), entities=[{**entity(), "categories": ["40k"]}]
    )
    result = await run(SnapshotServer(data), query="30K", entityId="test-reader")
    assert not result.items and result.execution.stopReason == "clarification"


def test_capability_api_reports_configuration_and_preserves_api_default(monkeypatch):
    monkeypatch.setenv("LOREATLAS_PLANNER_ENABLED", "false")
    data = snapshot(work("one"))
    with TestClient(create_app(httpx.MockTransport(SnapshotServer(data)))) as client:
        capabilities = client.get("/v1/capabilities")
        assert capabilities.status_code == 200
        body = capabilities.json()
        assert body["defaultStrategy"] == "baseline"
        assert body["strategies"] == ["baseline", "bm25", "hybrid", "rerank", "agent"]
        assert body["planner"] == "policy" and body["llmConfigured"] is False
        assert body["denseRetrieval"] is False and body["metadataOnly"] is True
        assert capabilities.headers["Cache-Control"] == "no-store"
        assert (
            client.post(
                "/v1/recommendations", json={"query": "40K", "strategy": "unknown"}
            ).status_code
            == 422
        )
        response = client.post("/v1/recommendations", json={"query": "40K", "strategy": "agent"})
        assert response.status_code == 200 and response.json()["execution"]["planner"] == "policy"
    assert RecommendationRequest(query="40K").strategy == "baseline"


def test_configured_provider_is_called_only_for_agent_requests(monkeypatch):
    monkeypatch.setenv("LOREATLAS_PLANNER_ENABLED", "true")
    monkeypatch.setenv("LOREATLAS_PLANNER_BASE_URL", "https://provider.test/v1")
    monkeypatch.setenv("LOREATLAS_PLANNER_MODEL", "synthetic-model")
    monkeypatch.setenv("LOREATLAS_PLANNER_API_KEY", "synthetic-secret")
    calls = []

    def model(request):
        calls.append(request)
        action = "search_hybrid" if len(calls) == 1 else "finish"
        return httpx.Response(
            200,
            json={
                "choices": [
                    {
                        "finish_reason": "tool_calls",
                        "message": {
                            "role": "assistant",
                            "tool_calls": [
                                {
                                    "type": "function",
                                    "id": "call-test",
                                    "function": {"name": action, "arguments": "{}"},
                                },
                            ],
                        },
                    }
                ]
            },
        )

    with TestClient(
        create_app(
            httpx.MockTransport(SnapshotServer(snapshot(work("one")))),
            planner_transport=httpx.MockTransport(model),
        )
    ) as client:
        assert client.get("/health").json()["llmEnabled"] is True
        assert client.get("/v1/capabilities").json()["llmConfigured"] is True
        assert calls == []
        assert (
            client.post(
                "/v1/recommendations", json={"query": "40K", "strategy": "rerank"}
            ).status_code
            == 200
        )
        assert calls == []
        response = client.post("/v1/recommendations", json={"query": "40K", "strategy": "agent"})
        assert response.status_code == 200
        assert response.json()["execution"]["modelCalls"] == 2
        assert len(calls) == 2 and "synthetic-secret" not in response.text
