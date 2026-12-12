import json

import httpx
import pytest

from loreatlas_agent.providers import ProviderPolicy


def settings(*names):
    env = {}
    for name in names:
        prefix = "LOREATLAS_" + name.upper() + "_"
        env.update(
            {
                prefix + "ENABLED": "true",
                prefix + "BASE_URL": "https://gateway.example/v1",
                prefix + "MODEL": "fixture-" + name,
                prefix + "API_KEY": "private-" + name,
            }
        )
    return env


async def test_missing_key_and_disabled_do_not_borrow_credentials():
    env = settings("planner", "translate")
    del env["LOREATLAS_TRANSLATE_API_KEY"]
    env["LOREATLAS_PLANNER_ENABLED"] = "false"
    policy = ProviderPolicy(env)
    assert set(policy.capabilities()) == {"planner", "translate", "embed", "rerank", "answer"}
    for result in policy.capabilities().values():
        assert result["configured"] is False
        assert result["outcome"] == "not_configured"
        assert result["testedAt"] is None and result["realSuccesses"] == 0


async def test_protocols_are_isolated_and_mocks_never_count_as_live():
    policy = ProviderPolicy(settings("translate", "answer", "embed", "rerank"))
    called = []

    def handle(request):
        model = json.loads(request.content)["model"]
        name = model.removeprefix("fixture-")
        assert request.headers["authorization"] == "Bearer private-" + name
        assert "cookie" not in request.headers
        called.append(name)
        if name == "embed":
            assert request.url.path == "/v1/embeddings"
            return httpx.Response(200, json={"data": [{"embedding": [0.1, 0.3]}]})
        if name == "rerank":
            assert request.url.path == "/v1/rerank"
            return httpx.Response(200, json={"results": [{"index": 0, "relevance_score": 0.9}]})
        assert request.url.path == "/v1/chat/completions"
        message = {
            "role": "assistant",
            "content": "图书馆里有三本书。" if name == "translate" else "4",
        }
        return httpx.Response(
            200, json={"choices": [{"message": message, "finish_reason": "stop"}]}
        )

    report = await policy.probe(
        ["translate", "embed", "rerank", "answer"], transport=httpx.MockTransport(handle)
    )
    assert called == ["translate", "embed", "rerank", "answer"]
    assert "private-" not in json.dumps(report)
    for name in called:
        result = report[name]
        assert result["testedAt"] and result["outcome"] == "simulated"
        assert result["realSuccesses"] == 0
    assert report == policy.capabilities()


@pytest.mark.parametrize("failure", ["timeout", "invalid", "redirect", "oversize"])
async def test_failure_falls_back_without_replaying_or_leaking(failure):
    requests = []

    def handle(request):
        requests.append(request)
        if failure == "timeout":
            raise httpx.ReadTimeout("private detail")
        if failure == "redirect":
            return httpx.Response(302, headers={"location": "https://elsewhere.invalid"})
        if failure == "oversize":
            return httpx.Response(200, content=b"!" * 131073)
        function = {"name": "delete", "arguments": "{}"}
        return httpx.Response(
            200,
            json={
                "choices": [
                    {
                        "finish_reason": "tool_calls",
                        "message": {
                            "role": "assistant",
                            "tool_calls": [{"type": "function", "function": function}],
                        },
                    }
                ]
            },
        )

    policy = ProviderPolicy(settings("planner"))
    report = await policy.probe(["planner"], transport=httpx.MockTransport(handle))
    assert len(requests) == 1
    assert report["planner"]["outcome"] == ("timeout" if failure == "timeout" else "failed")
    assert report["planner"]["fallback"] == "policy"
    assert report["planner"]["realSuccesses"] == 0
    assert "private" not in json.dumps(report)


@pytest.mark.parametrize(
    "suffix,value",
    [
        ("BASE_URL", "http://remote.invalid"),
        ("TIMEOUT_SECONDS", "nan"),
        ("TIMEOUT_SECONDS", "90"),
        ("MODEL", "bad model"),
    ],
)
async def test_invalid_policy_isolated_and_duplicate_probes_rejected(suffix, value):
    env = settings("answer", "embed")
    env["LOREATLAS_ANSWER_" + suffix] = value
    policy = ProviderPolicy(env)
    assert policy.capabilities()["answer"]["outcome"] == "invalid_config"
    assert policy.capabilities()["embed"]["outcome"] == "untested"
    with pytest.raises(ValueError):
        await policy.probe(["embed", "embed"])


def test_browser_observes_configuration_only(monkeypatch):
    from fastapi.testclient import TestClient

    from loreatlas_agent.api import create_app

    for key, value in settings("translate").items():
        monkeypatch.setenv(key, value)
    with TestClient(create_app()) as client:
        response = client.get("/v1/providers")
        assert response.status_code == 200
        assert response.headers["Cache-Control"] == "no-store"
        assert "private-" not in response.text and "gateway.example" not in response.text
        data = response.json()
        assert data["translate"]["outcome"] == "untested"
        assert all(x["attempts"] == 0 for x in data.values())
        assert client.post("/v1/providers").status_code == 405


async def test_local_qwen_budget_and_chat_ranking_require_an_explicit_binding():
    env = settings("planner", "rerank")
    env["LOREATLAS_RERANK_PROTOCOL"] = "chat"
    for name in ("PLANNER", "RERANK"):
        env["LOREATLAS_" + name + "_MODEL"] = "qwen3:8b"
        env["LOREATLAS_" + name + "_BASE_URL"] = "http://127.0.0.1:11434/v1"
        env["LOREATLAS_" + name + "_ALLOW_LOCAL_HTTP"] = "true"

    def handle(request):
        body = json.loads(request.content)
        assert body.get("reasoning_effort") == "none"
        assert request.url.path == "/v1/chat/completions"
        if "tools" in body:
            function = {"name": "search_bm25", "arguments": "{}"}
            return httpx.Response(
                200,
                json={
                    "choices": [
                        {
                            "finish_reason": "tool_calls",
                            "message": {
                                "role": "assistant",
                                "tool_calls": [{"type": "function", "function": function}],
                            },
                        }
                    ]
                },
            )
        return httpx.Response(
            200,
            json={
                "choices": [
                    {"finish_reason": "stop", "message": {"role": "assistant", "content": "[1, 0]"}}
                ]
            },
        )

    report = await ProviderPolicy(env).probe(
        ["planner", "rerank"], transport=httpx.MockTransport(handle)
    )
    for key in ("planner", "rerank"):
        assert report[key]["outcome"] == "simulated"
        assert report[key]["realSuccesses"] == 0
        assert report[key]["scope"] == "local"


@pytest.mark.parametrize(
    "capability,payload",
    [
        ("embed", {"data": [{"embedding": [0.0, 0.0]}]}),
        ("embed", {"data": [{"embedding": [True, False]}]}),
        ("rerank", {"results": [{"index": 1, "relevance_score": 0.8}]}),
        (
            "answer",
            {
                "choices": [
                    {"finish_reason": "length", "message": {"role": "assistant", "content": "4"}}
                ]
            },
        ),
        (
            "translate",
            {
                "choices": [
                    {"finish_reason": "stop", "message": {"role": "assistant", "content": "ok"}}
                ]
            },
        ),
    ],
)
async def test_http_success_without_valid_result_fails(capability, payload):
    policy = ProviderPolicy(settings(capability))

    def handle(request):
        return httpx.Response(200, json=payload)

    report = await policy.probe([capability], transport=httpx.MockTransport(handle))
    assert report[capability]["outcome"] == "failed"
    assert report[capability]["realSuccesses"] == 0
