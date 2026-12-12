"""Synthetic canary checks: no provider, credentials, catalogue, or user data required."""

from __future__ import annotations

import asyncio
import importlib.util
import json
import sys
from pathlib import Path

import httpx
import pytest

SPEC = importlib.util.spec_from_file_location(
    "planner_canary", Path(__file__).with_name("planner-canary.py")
)
assert SPEC is not None and SPEC.loader is not None
CANARY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CANARY)


def capabilities(configured: bool = True) -> dict:
    return {
        "llmConfigured": configured,
        "planner": "llm" if configured else "policy",
        "maxToolCalls": 8,
        "maxModelCalls": 3,
        "metadataOnly": True,
        "denseRetrieval": False,
    }


def execution(category: str) -> dict:
    actions = [
        "parse_constraints",
        "load_snapshot",
        "resolve_entity",
        "plan_action",
        "search_bm25",
        "plan_action",
        "verify",
    ]
    return {
        "strategy": "agent",
        "mode": "adaptive_catalogue",
        "execution": {
            "planner": "llm",
            "modelCalls": 2,
            "stopReason": "completed",
            "vectorUsed": False,
            "reranker": "none",
            "candidateCount": 2,
            "corpusRevision": "a" * 64,
            "retrievals": ["search_bm25"],
        },
        "toolCalls": 1,
        "elapsedMs": 20,
        "items": [
            {
                "work": {"category": category, "id": "private-work-id"},
                "evidenceIds": ["private-source-id"],
            }
        ],
        "trace": [
            {
                "sequence": index,
                "action": action,
                "status": "completed",
                "elapsedMs": 1,
                "detail": "private-provider-body",
            }
            for index, action in enumerate(actions, 1)
        ],
    }


def run(handler) -> dict:
    return asyncio.run(
        CANARY.run_canary("http://agent.invalid", transport=httpx.MockTransport(handler))
    )


def test_disabled_planner_stops_after_capabilities_without_recommendations():
    requests = []

    def handler(request):
        requests.append((request.method, request.url.path))
        return httpx.Response(200, json={**capabilities(False), "ignored": "private-provider-body"})

    report = run(handler)
    assert requests == [("GET", "/v1/capabilities")]
    assert report["status"] == "not_configured"
    assert report["modelCalls"] == 0
    assert report["cases"] == []
    assert "private-provider-body" not in json.dumps(report)


def test_two_real_execution_markers_pass_without_persisting_content_or_cookie():
    requests = []

    def handler(request):
        assert "cookie" not in request.headers and "authorization" not in request.headers
        requests.append(request)
        if request.method == "GET":
            return httpx.Response(
                200, json=capabilities(), headers={"Set-Cookie": "secret=private"}
            )
        body = json.loads(request.content)
        assert body["strategy"] == "agent" and body["limit"] == 1
        assert body["excludeWorkIds"] == []
        return httpx.Response(200, json=execution(body["category"]))

    report = run(handler)
    assert len(requests) == 3
    assert report["status"] == "passed"
    assert [case["modelCalls"] for case in report["cases"]] == [2, 2]
    encoded = json.dumps(report, ensure_ascii=False)
    assert all(
        marker not in encoded
        for marker in (
            "private",
            "荷鲁斯",
            "审判庭",
            "a" * 64,
        )
    )


@pytest.mark.parametrize(
    ("field", "value", "failure"),
    [
        ("planner", "policy", "MODEL_NOT_EXECUTED"),
        ("modelCalls", 0, "MODEL_NOT_EXECUTED"),
        ("stopReason", "provider_error", "EXECUTION_NOT_COMPLETED"),
        ("stopReason", "clarification", "EXECUTION_NOT_COMPLETED"),
        ("stopReason", "budget", "EXECUTION_NOT_COMPLETED"),
    ],
)
def test_configured_does_not_count_failed_or_rule_execution_as_model_success(field, value, failure):
    def handler(request):
        if request.method == "GET":
            return httpx.Response(200, json=capabilities())
        payload = execution(json.loads(request.content)["category"])
        payload["execution"][field] = value
        return httpx.Response(200, json=payload)

    report = run(handler)
    assert report["status"] == "failed"
    assert [case["failureCode"] for case in report["cases"]] == [failure, failure]
    assert "private-provider-body" not in json.dumps(report)


class BodyStream(httpx.AsyncByteStream):
    def __init__(self, *, oversized: bool = False):
        self.oversized = oversized
        self.closed = False

    async def __aiter__(self):
        yield b"{" * (65 if self.oversized else 1)
        await asyncio.sleep(1)
        yield b"}"

    async def aclose(self):
        self.closed = True


@pytest.mark.parametrize(
    ("oversized", "code"),
    [
        (True, "RESPONSE_TOO_LARGE"),
        (False, "REQUEST_TIMEOUT"),
    ],
)
def test_stream_limits_cover_complete_body_and_close_response(oversized, code):
    stream = BodyStream(oversized=oversized)

    async def check():
        transport = httpx.MockTransport(
            lambda _request: httpx.Response(
                200,
                headers={"Content-Type": "application/json"},
                stream=stream,
            )
        )
        async with httpx.AsyncClient(transport=transport) as client:
            with pytest.raises(CANARY.CanaryFailure, match=f"^{code}$"):
                await CANARY.request_json(
                    client,
                    "http://agent.invalid",
                    "/v1/capabilities",
                    deadline_seconds=0.02,
                    maximum=64,
                )

    asyncio.run(check())
    assert stream.closed


def test_redirect_does_not_follow_another_origin_or_echo_error_body():
    calls = []

    def handler(request):
        calls.append(str(request.url))
        return httpx.Response(
            302,
            text="private-provider-body",
            headers={"Location": "https://unrelated.invalid/private"},
        )

    report = run(handler)
    assert calls == ["http://agent.invalid/v1/capabilities"]
    assert report["failureCode"] == "HTTP_STATUS_FAILED"
    assert "private" not in json.dumps(report)


@pytest.mark.parametrize(
    "body",
    [
        b'{"llmConfigured":false,"llmConfigured":true}',
        b'{"llmConfigured":NaN}',
    ],
)
def test_ambiguous_or_nonfinite_json_cannot_enable_calls(body):
    calls = []

    def handler(request):
        calls.append(request.method)
        return httpx.Response(200, content=body, headers={"Content-Type": "application/json"})

    report = run(handler)
    assert report["failureCode"] == "INVALID_JSON_RESPONSE"
    assert calls == ["GET"]


def test_cli_not_configured_is_distinct_nonzero_and_saves_only_safe_result(
    monkeypatch, tmp_path, capsys
):
    async def unconfigured(_base):
        return {"schemaVersion": 1, "status": "not_configured", "modelCalls": 0, "cases": []}

    output = tmp_path / "report.json"
    monkeypatch.setattr(CANARY, "run_canary", unconfigured)
    monkeypatch.setattr(sys, "argv", ["planner-canary.py", "--output", str(output)])
    assert CANARY.main() == 2
    assert json.loads(output.read_text()) == json.loads(capsys.readouterr().out)


def test_provider_cli_reports_all_capabilities_without_credentials(monkeypatch, capsys):
    for name in ("PLANNER", "ANSWER", "TRANSLATE", "EMBED", "RERANK"):
        monkeypatch.setenv("LOREATLAS_" + name + "_ENABLED", "false")
    monkeypatch.setattr(sys, "argv", ["planner-canary.py", "--probe", "translate"])
    assert CANARY.main() == 2
    report = json.loads(capsys.readouterr().out)
    assert report["status"] == "not_configured"
    assert report["selected"] == ["translate"]
    assert len(report["capabilities"]) == 5
    for case in report["capabilities"].values():
        assert case["outcome"] == "not_configured"
        assert case["attempts"] == case["realSuccesses"] == 0
