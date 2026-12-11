"""Real graph progress and synthetic transport faults, not provider qualification."""

import asyncio
import copy
import json
import threading
import time
from contextlib import suppress

import httpx
import pytest
from fastapi.testclient import TestClient
from test_adaptive_workflow import ScriptedPlanner
from test_retrieval import snapshot, work

from loreatlas_agent.api import create_app
from loreatlas_agent.catalogue import CatalogueUnavailable, ToolBudgetExceeded
from loreatlas_agent.models import RecommendationRequest, RecommendationResponse, TraceEvent
from loreatlas_agent.planner import PlannerUnavailable
from loreatlas_agent.streaming import (
    MAX_RESULT_BYTES,
    RecommendationEventStream,
    RecommendationStreamingResponse,
)
from loreatlas_agent.workflow import RecommendationWorkflow


@pytest.fixture(autouse=True)
def no_live_provider(monkeypatch):
    monkeypatch.setenv("LOREATLAS_PLANNER_ENABLED", "false")


class Catalogue:
    def __init__(self):
        self.data = snapshot(
            work("read", entity_id="test-reader", chinese=True),
            work("unread", entity_id="test-reader", chinese=True),
            work("not-chinese", entity_id="test-reader"),
            work("other-world", category="fantasy", entity_id="test-reader", chinese=True),
        )
        self.paths = []

    def __call__(self, request):
        self.paths.append(request.url.path)
        if request.url.path == "/api/v1/catalog/snapshot":
            return httpx.Response(200, json=self.data)
        if request.url.path == "/api/v1/entities":
            return httpx.Response(200, json={"items": self.data["entities"]})
        if request.url.path == "/api/v1/works":
            # Deliberately do not apply filters: the final verifier must still
            # enforce category, entity, Chinese edition and account exclusions.
            return httpx.Response(200, json={"items": self.data["works"], "total": 4})
        return httpx.Response(404)


def comparable(result):
    value = copy.deepcopy(result)
    value.pop("runId")
    value.pop("elapsedMs")
    for trace in value["trace"]:
        trace.pop("elapsedMs")
    return value


class ASGIRequest:
    """Observe chunks as the app sends them; HTTPX/TestClient buffer whole bodies."""

    def __init__(self, app, payload=None, *, spec="2.4", on_send=None):
        self.app = app
        self.payload = payload or {"query": "40K", "strategy": "agent"}
        self.disconnect = asyncio.Event()
        self.started = asyncio.Event()
        self.frames: list[dict] = []
        self.available: asyncio.Queue[dict] = asyncio.Queue()
        self.status = None
        self.headers = {}
        self.pending = b""
        self.body = bytearray()
        self.spec = spec
        self.on_send = on_send
        self.task = None

    def start(self):
        self.task = asyncio.create_task(self.invoke())
        return self

    async def invoke(self):
        content = json.dumps(self.payload).encode()
        received = False

        async def receive():
            nonlocal received
            if not received:
                received = True
                return {"type": "http.request", "body": content, "more_body": False}
            await self.disconnect.wait()
            return {"type": "http.disconnect"}

        async def send(message):
            if self.on_send is not None:
                await self.on_send(message)
            if message["type"] == "http.response.start":
                self.status = message["status"]
                self.headers = dict(message["headers"])
                self.started.set()
            elif message["type"] == "http.response.body":
                self.body.extend(message.get("body", b""))
                self.pending += message.get("body", b"")
                while b"\n" in self.pending:
                    line, self.pending = self.pending.split(b"\n", 1)
                    frame = json.loads(line)
                    self.frames.append(frame)
                    self.available.put_nowait(frame)

        scope = {
            "type": "http",
            "asgi": {"version": "3.0", "spec_version": self.spec},
            "http_version": "1.1",
            "method": "POST",
            "scheme": "http",
            "path": "/v1/recommendations/stream",
            "raw_path": b"/v1/recommendations/stream",
            "query_string": b"",
            "root_path": "",
            "headers": [
                (b"content-type", b"application/json"),
                (b"content-length", str(len(content)).encode()),
            ],
            "client": ("127.0.0.1", 12345),
            "server": ("agent.test", 80),
        }
        await self.app(scope, receive, send)

    async def close(self):
        self.disconnect.set()
        if self.task is not None:
            try:
                await asyncio.wait_for(self.task, timeout=2)
            except TimeoutError:
                self.task.cancel()
                with suppress(asyncio.CancelledError):
                    await self.task


@pytest.mark.parametrize("strategy", ["baseline", "bm25", "hybrid", "rerank", "agent"])
def test_stream_matches_sync_strategy_and_hard_constraints(strategy):
    catalogue = Catalogue()
    payload = {
        "query": "测试人物",
        "strategy": strategy,
        "category": "40k",
        "entityId": "test-reader",
        "chineseOnly": True,
        "excludeWorkIds": ["read"],
        "limit": 3,
    }
    with TestClient(create_app(httpx.MockTransport(catalogue))) as client:
        expected = client.post("/v1/recommendations", json=payload).json()
        response = client.post("/v1/recommendations/stream", json=payload)
    assert response.status_code == 200
    assert response.headers["content-type"].startswith("application/x-ndjson")
    assert response.headers["cache-control"] == "no-store"
    assert response.headers["x-accel-buffering"] == "no"
    frames = [json.loads(line) for line in response.iter_lines()]
    assert 1 < len(frames) <= 33 and frames[-1]["type"] == "result"
    traces = [frame["trace"] for frame in frames[:-1]]
    assert all(frame["type"] == "trace" for frame in frames[:-1])
    result = frames[-1]["result"]
    assert result["trace"] == traces
    assert [event["sequence"] for event in traces] == list(range(1, len(traces) + 1))
    assert comparable(expected) == comparable(result)
    assert [item["work"]["id"] for item in result["items"]] == ["unread"]
    assert result["execution"]["modelCalls"] == 0
    assert not result["execution"]["vectorUsed"]


async def test_first_real_node_is_delivered_while_snapshot_is_still_pending():
    gate = asyncio.Event()
    entered = asyncio.Event()
    catalogue = Catalogue()

    async def waiting(request):
        entered.set()
        await gate.wait()
        return catalogue(request)

    app = create_app(httpx.MockTransport(waiting))
    async with app.router.lifespan_context(app):
        request = ASGIRequest(app).start()
        try:
            first = await asyncio.wait_for(request.available.get(), 2)
            await asyncio.wait_for(entered.wait(), 2)
            assert first["type"] == "trace"
            assert first["trace"]["action"] == "parse_constraints"
            assert not gate.is_set() and not request.task.done()
            assert not any(frame["type"] == "result" for frame in request.frames)
            gate.set()
            await asyncio.wait_for(request.task, 2)
            assert request.frames[-1]["type"] == "result"
            assert request.frames[-1]["result"]["trace"] == [
                frame["trace"] for frame in request.frames[:-1]
            ]
            assert app.state.slots._value == 8
        finally:
            gate.set()
            await request.close()


@pytest.mark.parametrize("spec", ["2.3", "2.4"])
async def test_disconnect_cancels_pending_catalogue_read_and_returns_request_slot(spec):
    entered = asyncio.Event()
    cancelled = asyncio.Event()

    async def waiting(_request):
        entered.set()
        try:
            await asyncio.Event().wait()
        finally:
            cancelled.set()

    app = create_app(httpx.MockTransport(waiting))
    async with app.router.lifespan_context(app):
        request = ASGIRequest(app, spec=spec).start()
        try:
            await asyncio.wait_for(request.available.get(), 2)
            await asyncio.wait_for(entered.wait(), 2)
            assert app.state.slots._value == 7
            request.disconnect.set()
            await asyncio.wait_for(request.task, 2)
            assert cancelled.is_set()
            assert app.state.slots._value == 8
            assert all(frame["type"] == "trace" for frame in request.frames)
        finally:
            await request.close()


@pytest.mark.parametrize("spec", ["2.3", "2.4"])
@pytest.mark.parametrize("phase", ["headers", "body"])
async def test_response_send_failure_closes_graph_and_releases_exactly_once(spec, phase):
    entered = asyncio.Event()
    cancelled = asyncio.Event()
    releases = []

    async def waiting(_request):
        entered.set()
        try:
            await asyncio.Event().wait()
        finally:
            cancelled.set()

    async with httpx.AsyncClient(
        base_url="http://catalogue.test", transport=httpx.MockTransport(waiting)
    ) as client:
        workflow = RecommendationWorkflow(client)
        response = RecommendationStreamingResponse(
            workflow,
            RecommendationRequest(query="40K", strategy="agent"),
            lambda: releases.append(True),
        )

        async def receive():
            await asyncio.Event().wait()

        async def send(message):
            if phase == "headers" and message["type"] == "http.response.start":
                raise OSError("synthetic header transport failure")
            if message["type"] == "http.response.body":
                await entered.wait()
                raise OSError("synthetic disconnected transport")

        await asyncio.wait_for(
            response({"type": "http", "asgi": {"spec_version": spec}}, receive, send), 2
        )
        assert releases == [True]
        if phase == "body":
            assert cancelled.is_set()
            assert response.event_stream.task.done()
            assert response.event_stream.task.cancelled()
        else:
            assert response.event_stream.task is None


async def test_parent_task_cancellation_also_cleans_up():
    entered = asyncio.Event()
    cancelled = asyncio.Event()
    releases = []

    async def waiting(_request):
        entered.set()
        try:
            await asyncio.Event().wait()
        finally:
            cancelled.set()

    async with httpx.AsyncClient(
        base_url="http://catalogue.test", transport=httpx.MockTransport(waiting)
    ) as client:
        response = RecommendationStreamingResponse(
            RecommendationWorkflow(client),
            RecommendationRequest(query="40K", strategy="rerank"),
            lambda: releases.append(True),
        )

        async def receive():
            await asyncio.Event().wait()

        async def send(_message):
            pass

        task = asyncio.create_task(response({"type": "http"}, receive, send))
        await asyncio.wait_for(entered.wait(), 2)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
        assert cancelled.is_set() and releases == [True]
        assert response.event_stream.task.done()


async def test_stream_and_sync_share_admission_slots_and_busy_is_preheader_json(monkeypatch):
    monkeypatch.setenv("LOREATLAS_AGENT_CONCURRENCY", "1")
    entered = asyncio.Event()
    gate = asyncio.Event()
    catalogue = Catalogue()

    async def waiting(request):
        entered.set()
        await gate.wait()
        return catalogue(request)

    app = create_app(httpx.MockTransport(waiting))
    async with app.router.lifespan_context(app):
        first = ASGIRequest(app).start()
        try:
            await asyncio.wait_for(entered.wait(), 2)
            async with httpx.AsyncClient(
                transport=httpx.ASGITransport(app=app), base_url="http://agent.test"
            ) as client:
                for endpoint in ("/v1/recommendations", "/v1/recommendations/stream"):
                    busy = await client.post(endpoint, json={"query": "40K"})
                    assert busy.status_code == 429
                    assert busy.headers["content-type"].startswith("application/json")
                    assert busy.headers["retry-after"] == "2"
                    assert busy.json()["error"]["code"] == "BUSY"
            first.disconnect.set()
            await asyncio.wait_for(first.task, 2)
            assert app.state.slots._value == 1
            gate.set()
            next_request = ASGIRequest(app).start()
            await asyncio.wait_for(next_request.task, 2)
            assert next_request.status == 200 and next_request.frames[-1]["type"] == "result"
            assert app.state.slots._value == 1
        finally:
            gate.set()
            await first.close()


@pytest.mark.parametrize(
    "failure,code",
    [
        (CatalogueUnavailable("PRIVATE UPSTREAM"), "CATALOGUE_UNAVAILABLE"),
        (ToolBudgetExceeded("PRIVATE BUDGET"), "TOOL_BUDGET_EXCEEDED"),
        (RuntimeError("PRIVATE SECRET"), "WORKFLOW_FAILED"),
    ],
)
def test_after_header_errors_are_single_sanitized_terminal_frames(failure, code):
    def broken(_request):
        raise failure

    with TestClient(create_app(httpx.MockTransport(broken))) as client:
        response = client.post(
            "/v1/recommendations/stream", json={"query": "40K", "strategy": "agent"}
        )
    frames = [json.loads(line) for line in response.iter_lines()]
    assert response.status_code == 200
    assert frames[0]["type"] == "trace"
    assert frames[-1]["type"] == "error" and frames[-1]["error"]["code"] == code
    assert sum(frame["type"] != "trace" for frame in frames) == 1
    assert "PRIVATE" not in response.text


def test_workflow_timeout_is_an_error_frame_and_returns_slot(monkeypatch):
    monkeypatch.setenv("LOREATLAS_AGENT_TIMEOUT_SECONDS", "0.03")

    async def waiting(_request):
        await asyncio.Event().wait()

    app = create_app(httpx.MockTransport(waiting))
    with TestClient(app) as client:
        response = client.post(
            "/v1/recommendations/stream", json={"query": "40K", "strategy": "rerank"}
        )
        assert app.state.slots._value == 8
    frames = [json.loads(line) for line in response.iter_lines()]
    assert frames[-1]["error"]["code"] == "WORKFLOW_TIMEOUT"
    assert all(frame["type"] == "trace" for frame in frames[:-1])


async def test_stalled_consumer_is_bounded_and_releases_the_producer():
    releases = []
    first_body = asyncio.Event()
    async with httpx.AsyncClient(
        base_url="http://catalogue.test", transport=httpx.MockTransport(Catalogue())
    ) as client:
        response = RecommendationStreamingResponse(
            RecommendationWorkflow(client, timeout_seconds=0.04),
            RecommendationRequest(query="40K", strategy="agent"),
            lambda: releases.append(True),
        )
        # Shorten only the transport ceiling for the deterministic fault test.
        response.transport_timeout = 0.09

        async def receive():
            await asyncio.Event().wait()

        async def send(message):
            if message["type"] == "http.response.body":
                first_body.set()
                await asyncio.Event().wait()

        started = time.monotonic()
        await asyncio.wait_for(response({"type": "http"}, receive, send), 1)
        assert first_body.is_set() and time.monotonic() - started < 0.8
        assert releases == [True]
        assert response.event_stream.task.done()
        assert response.event_stream.queue.maxsize == 2
        assert response.event_stream.queue.qsize() <= 2


async def test_disconnect_does_not_release_active_cpu_work_tickets(monkeypatch):
    release_workers = threading.Event()
    lock = threading.Lock()
    both_started = asyncio.Event()
    loop = asyncio.get_running_loop()
    worker_count = 0

    def blocked_retrieval(*_args):
        nonlocal worker_count
        with lock:
            worker_count += 1
            if worker_count == 2:
                loop.call_soon_threadsafe(both_started.set)
        release_workers.wait(timeout=4)
        return []

    monkeypatch.setattr("loreatlas_agent.workflow.retrieve", blocked_retrieval)
    app = create_app(httpx.MockTransport(Catalogue()))
    async with app.router.lifespan_context(app):
        requests = [
            ASGIRequest(app, {"query": "40K", "strategy": "rerank"}).start()
            for _ in range(2)
        ]
        try:
            await asyncio.wait_for(both_started.wait(), 2)
            for request in requests:
                request.disconnect.set()
            await asyncio.wait_for(asyncio.gather(*(request.task for request in requests)), 2)
            assert worker_count == 2 and len(app.state.workflow._cpu_tasks) == 2
            assert app.state.slots._value == 8
            app.state.workflow.timeout_seconds = 0.04
            third = ASGIRequest(app, {"query": "40K", "strategy": "rerank"}).start()
            await asyncio.wait_for(third.task, 2)
            assert third.frames[-1]["error"]["code"] == "WORKFLOW_TIMEOUT"
            assert worker_count == 2 and len(app.state.workflow._cpu_tasks) == 2
        finally:
            release_workers.set()
            await asyncio.gather(*app.state.workflow._cpu_tasks, return_exceptions=True)
            for request in requests:
                await request.close()
        assert not app.state.workflow._cpu_tasks


def test_validation_and_body_limits_remain_json_before_streaming():
    app = create_app(httpx.MockTransport(Catalogue()))
    with TestClient(app) as client:
        for payload in (
            {"query": " "},
            {"query": "40K", "accountId": "forged"},
            {"query": "40K", "strategy": "invented"},
            {"query": "40K", "excludeWorkIds": ["../secret"]},
        ):
            response = client.post("/v1/recommendations/stream", json=payload)
            assert response.status_code == 422
            assert response.headers["content-type"].startswith("application/json")
            assert response.json()["error"]["code"] == "INVALID_REQUEST"
        oversized = client.post(
            "/v1/recommendations/stream",
            content=iter([b'{"query":"40K"}', b" " * 65536]),
            headers={"content-type": "application/json", "Transfer-Encoding": "chunked"},
        )
        assert oversized.status_code == 413
        assert oversized.json()["error"]["code"] == "BODY_TOO_LARGE"
        assert app.state.slots._value == 8


class SyntheticWorkflow:
    """Protocol-fault fixture. It is not a provider run or bibliographic claim."""

    timeout_seconds = 1

    def __init__(self, *, oversized=False, inconsistent=False, excessive=False):
        self.oversized = oversized
        self.inconsistent = inconsistent
        self.excessive = excessive

    async def run(self, payload, *, on_trace):
        events = []
        for number in range(1, 34 if self.excessive else 2):
            event = TraceEvent(
                sequence=number,
                action="synthetic",
                status="completed",
                detail="Synthetic transport test.",
                elapsedMs=0,
            )
            await on_trace(event)
            events.append(event)
        return RecommendationResponse(
            runId="synthetic",
            query=payload.query,
            constraints={},
            items=[],
            steps=[],
            warnings=["x" * MAX_RESULT_BYTES] if self.oversized else [],
            elapsedMs=0,
            toolCalls=0,
            trace=[] if self.inconsistent else events,
        )


@pytest.mark.parametrize(
    "options,expected_code,trace_count",
    [
        ({"oversized": True}, "RESULT_TOO_LARGE", 1),
        ({"inconsistent": True}, "WORKFLOW_FAILED", 1),
        ({"excessive": True}, "WORKFLOW_FAILED", 32),
    ],
)
async def test_output_size_trace_agreement_and_count_fail_closed(
    options, expected_code, trace_count
):
    stream = RecommendationEventStream(
        SyntheticWorkflow(**options), RecommendationRequest(query="Synthetic")
    )
    frames = [json.loads(frame) async for frame in stream.frames()]
    assert len(frames) == trace_count + 1
    assert all(frame["type"] == "trace" for frame in frames[:-1])
    assert frames[-1]["error"]["code"] == expected_code
    assert stream.task.done()


@pytest.mark.parametrize(
    "actions,expected_stop,expected_calls",
    [
        (("search_hybrid", PlannerUnavailable("PRIVATE PROVIDER")), "provider_error", 2),
        (("search_bm25", "search_hybrid", "rerank"), "budget", 3),
    ],
)
async def test_synthetic_planner_failure_and_budget_preserve_workflow_result_semantics(
    actions, expected_stop, expected_calls
):
    planner = ScriptedPlanner(*actions)
    async with httpx.AsyncClient(
        base_url="http://catalogue.test", transport=httpx.MockTransport(Catalogue())
    ) as client:
        stream = RecommendationEventStream(
            RecommendationWorkflow(client, planner=planner),
            RecommendationRequest(query="40K", strategy="agent"),
        )
        frames = [json.loads(frame) async for frame in stream.frames()]
    assert frames[-1]["type"] == "result"
    result = frames[-1]["result"]
    assert result["execution"]["stopReason"] == expected_stop
    assert result["execution"]["modelCalls"] == expected_calls
    assert result["execution"]["planner"] == "llm"
    assert result["trace"] == [frame["trace"] for frame in frames[:-1]]
    assert "PRIVATE PROVIDER" not in json.dumps(frames)
    assert len(planner.observations) == expected_calls


@pytest.mark.parametrize("query", ["30K 和 40K", "不要测试人物", "请推荐小说"])
def test_clarification_is_a_completed_response_with_no_model_calls(query):
    with TestClient(create_app(httpx.MockTransport(Catalogue()))) as client:
        response = client.post(
            "/v1/recommendations/stream", json={"query": query, "strategy": "agent"}
        )
    frames = [json.loads(line) for line in response.iter_lines()]
    assert frames[-1]["type"] == "result"
    result = frames[-1]["result"]
    assert result["execution"]["stopReason"] == "clarification"
    assert result["execution"]["modelCalls"] == 0 and result["items"] == []


def test_openapi_declares_each_ndjson_frame_and_actual_json_admission_errors():
    document = create_app().openapi()
    responses = document["paths"]["/v1/recommendations/stream"]["post"]["responses"]
    schema = responses["200"]["content"]["application/x-ndjson"]["schema"]
    assert "type" not in schema
    assert set(schema["discriminator"]["mapping"]) == {"trace", "result", "error"}
    assert len(schema["oneOf"]) == 3
    for code in ("400", "413", "422", "429"):
        content = responses[code]["content"]
        assert set(content) == {"application/json"}
        assert content["application/json"]["schema"]["$ref"].endswith("/ErrorEnvelope")
    assert document["components"]["schemas"]["StreamTraceFrame"]["additionalProperties"] is False
