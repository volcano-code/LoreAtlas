import asyncio
import json

import httpx
import pytest

from loreatlas_agent import __version__
from loreatlas_agent.api import create_app
from loreatlas_agent.readiness import MAX_READINESS_BYTES, catalogue_ready


def healthy(**changes):
    return {
        "status": "ok",
        "service": "catalogue",
        "version": __version__,
        "checks": {
            "startup": "ready",
            "database": "up",
            "schema": "ready",
            "backgroundWorker": "enabled",
            "agentStartup": "waiting",
        },
        **changes,
    }


@pytest.mark.asyncio
async def test_ready_probes_fixed_dependency_without_identity_workflow_or_model(monkeypatch):
    monkeypatch.setenv("LOREATLAS_PLANNER_ENABLED", "false")
    captured = []

    def upstream(request):
        captured.append(request)
        return httpx.Response(200, json=healthy())

    app = create_app(httpx.MockTransport(upstream))
    async with app.router.lifespan_context(app):

        async def no_graph(*_args, **_kwargs):
            pytest.fail("Health probes must not execute the recommendation workflow")

        app.state.workflow.run = no_graph
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app), base_url="http://agent.test"
        ) as client:
            response = await client.get(
                "/ready",
                headers={
                    "Cookie": "private-fixture",
                    "Authorization": "private-fixture",
                    "X-CSRF-Token": "private-fixture",
                },
            )
            assert response.status_code == 200
            assert response.json() == {
                "status": "ok",
                "service": "agent",
                "version": __version__,
                "checks": {"catalogue": "up"},
            }
            assert response.headers["cache-control"] == "no-store"
            assert response.headers["x-request-id"]
        assert app.state.slots._value == 8
        assert app.state.readiness_slots._value == 2
    assert len(captured) == 1
    assert captured[0].method == "GET"
    assert captured[0].url.path == "/api/v1/health/ready"
    assert captured[0].content == b""
    assert captured[0].headers["accept-encoding"] == "identity"
    assert all(
        name not in captured[0].headers for name in ("cookie", "authorization", "x-csrf-token")
    )


@pytest.mark.asyncio
async def test_live_stays_up_when_dependency_fails_and_readiness_hides_peer_text(monkeypatch):
    monkeypatch.setenv("LOREATLAS_PLANNER_ENABLED", "false")
    captured = []

    def upstream(request):
        captured.append(request)
        return httpx.Response(503, text="private-database-url-and-password")

    app = create_app(httpx.MockTransport(upstream))
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app), base_url="http://agent.test"
        ) as client:
            live = await client.get("/health")
            assert live.status_code == 200
            assert live.json()["status"] == "ok"
            assert captured == []
            ready = await client.get("/ready")
            assert ready.status_code == 503
            assert ready.json()["checks"] == {"catalogue": "down"}
            assert "private" not in ready.text
            assert ready.headers["cache-control"] == "no-store"
    assert len(captured) == 1


@pytest.mark.parametrize(
    "payload",
    [
        healthy(status="unavailable"),
        healthy(service="other-service"),
        healthy(version="0.6.0"),
        healthy(checks={"startup": "starting", "database": "up", "schema": "ready"}),
        healthy(checks={"startup": "ready", "database": "down", "schema": "ready"}),
        healthy(checks={"startup": "ready", "database": "up", "schema": "unavailable"}),
        healthy(checks="untrusted"),
        ["ok"],
        None,
    ],
)
@pytest.mark.asyncio
async def test_success_http_cannot_mask_wrong_release_or_unready_dependency(payload):
    async with httpx.AsyncClient(
        base_url="http://catalogue.test",
        transport=httpx.MockTransport(
            lambda _request: httpx.Response(
                200, content=json.dumps(payload), headers={"Content-Type": "application/json"}
            )
        ),
    ) as client:
        assert await catalogue_ready(client) is False


@pytest.mark.parametrize(
    "body,headers",
    [
        (b'{"status":"down","status":"ok"}', {"Content-Type": "application/json"}),
        (b'{"status":NaN}', {"Content-Type": "application/json"}),
        (b"\xff", {"Content-Type": "application/json"}),
        (b"{} trailing", {"Content-Type": "application/json"}),
        (b"[" * 1500 + b"]" * 1500, {"Content-Type": "application/json"}),
        (json.dumps(healthy()).encode(), {"Content-Type": "text/html"}),
        (
            json.dumps(healthy()).encode(),
            {"Content-Type": "application/json", "Content-Length": "invalid"},
        ),
        (
            json.dumps(healthy()).encode(),
            {"Content-Type": "application/json", "Content-Length": str(MAX_READINESS_BYTES + 1)},
        ),
    ],
)
@pytest.mark.asyncio
async def test_malformed_media_and_size_fail_closed(body, headers):
    async with httpx.AsyncClient(
        base_url="http://catalogue.test",
        transport=httpx.MockTransport(
            lambda _request: httpx.Response(200, content=body, headers=headers)
        ),
    ) as client:
        assert await catalogue_ready(client) is False


class ObservedStream(httpx.AsyncByteStream):
    def __init__(self, *, stall=False, oversized=False):
        self.stall, self.oversized = stall, oversized
        self.started = asyncio.Event()
        self.closed = False
        self.chunks = 0

    async def __aiter__(self):
        self.started.set()
        if self.stall:
            await asyncio.Event().wait()
        for data in [b" " * 2048] * 4 if self.oversized else [json.dumps(healthy()).encode()]:
            self.chunks += 1
            yield data

    async def aclose(self):
        self.closed = True


@pytest.mark.asyncio
async def test_compressed_health_body_is_rejected_before_decompression():
    stream = ObservedStream(oversized=True)
    async with httpx.AsyncClient(
        base_url="http://catalogue.test",
        transport=httpx.MockTransport(
            lambda _request: httpx.Response(
                200,
                stream=stream,
                headers={"Content-Type": "application/json", "Content-Encoding": "gzip"},
            )
        ),
    ) as client:
        assert await catalogue_ready(client) is False
    assert stream.closed and stream.chunks == 0


@pytest.mark.asyncio
async def test_chunked_oversize_is_bounded_and_response_closed():
    stream = ObservedStream(oversized=True)
    async with httpx.AsyncClient(
        base_url="http://catalogue.test",
        transport=httpx.MockTransport(
            lambda _request: httpx.Response(
                200, stream=stream, headers={"Content-Type": "application/json"}
            )
        ),
    ) as client:
        assert await catalogue_ready(client) is False
    assert stream.closed and stream.chunks == 3


@pytest.mark.asyncio
async def test_stalled_body_obeys_total_deadline_and_closes(monkeypatch):
    monkeypatch.setattr("loreatlas_agent.readiness.READINESS_DEADLINE_SECONDS", 0.05)
    stream = ObservedStream(stall=True)
    async with httpx.AsyncClient(
        base_url="http://catalogue.test",
        transport=httpx.MockTransport(
            lambda _request: httpx.Response(
                200, stream=stream, headers={"Content-Type": "application/json"}
            )
        ),
    ) as client:
        assert await asyncio.wait_for(catalogue_ready(client), timeout=1) is False
    assert stream.closed


@pytest.mark.asyncio
async def test_cancellation_propagates_and_closes_upstream():
    stream = ObservedStream(stall=True)
    async with httpx.AsyncClient(
        base_url="http://catalogue.test",
        transport=httpx.MockTransport(
            lambda _request: httpx.Response(
                200, stream=stream, headers={"Content-Type": "application/json"}
            )
        ),
    ) as client:
        task = asyncio.create_task(catalogue_ready(client))
        await asyncio.wait_for(stream.started.wait(), timeout=1)
        task.cancel()
        with pytest.raises(asyncio.CancelledError):
            await task
    assert stream.closed


@pytest.mark.asyncio
async def test_redirect_is_not_followed_and_network_errors_are_sanitized():
    calls = []

    def redirect(request):
        calls.append(request)
        return httpx.Response(302, headers={"Location": "http://untrusted.invalid/private"})

    async with httpx.AsyncClient(
        base_url="http://catalogue.test",
        follow_redirects=False,
        transport=httpx.MockTransport(redirect),
    ) as client:
        assert await catalogue_ready(client) is False
    assert len(calls) == 1

    def broken(_request):
        raise httpx.ConnectError("private-connection-details")

    async with httpx.AsyncClient(
        base_url="http://catalogue.test", transport=httpx.MockTransport(broken)
    ) as client:
        assert await catalogue_ready(client) is False


@pytest.mark.asyncio
async def test_probe_slots_are_separate_bounded_and_returned(monkeypatch):
    monkeypatch.setenv("LOREATLAS_PLANNER_ENABLED", "false")
    entered = asyncio.Event()
    release = asyncio.Event()
    count = 0

    async def upstream(_request):
        nonlocal count
        count += 1
        if count == 2:
            entered.set()
        await release.wait()
        return httpx.Response(200, json=healthy())

    app = create_app(httpx.MockTransport(upstream))
    async with app.router.lifespan_context(app):
        async with httpx.AsyncClient(
            transport=httpx.ASGITransport(app), base_url="http://agent.test"
        ) as client:
            tasks = [asyncio.create_task(client.get("/ready")) for _ in range(2)]
            try:
                await asyncio.wait_for(entered.wait(), timeout=1)
                busy = await client.get("/ready")
                assert busy.status_code == 503 and busy.json()["checks"]["catalogue"] == "busy"
                assert app.state.slots._value == 8
                assert count == 2
            finally:
                release.set()
                completed = await asyncio.gather(*tasks)
            assert all(response.status_code == 200 for response in completed)
            assert app.state.readiness_slots._value == 2


@pytest.mark.parametrize(
    "origin",
    [
        "http://name:secret@localhost:18080",
        "http://localhost:18080/prefix",
        "http://localhost:18080?secret=value",
        "http://localhost:18080#fragment",
    ],
)
@pytest.mark.asyncio
async def test_catalogue_setting_must_be_a_fixed_origin(monkeypatch, origin):
    monkeypatch.setenv("LOREATLAS_CATALOGUE_URL", origin)
    app = create_app(httpx.MockTransport(lambda _request: httpx.Response(200)))
    with pytest.raises(ValueError, match="Invalid catalogue URL"):
        async with app.router.lifespan_context(app):
            pytest.fail("Invalid origin was accepted")
