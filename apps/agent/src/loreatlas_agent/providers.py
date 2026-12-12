"""A bounded, opt-in canary for each model purpose. No user-supplied probe content."""

from __future__ import annotations

import math
import os
import re
from collections.abc import Mapping
from dataclasses import dataclass
from datetime import UTC, datetime
from urllib.parse import urlsplit

import httpx

from .planner import (
    ModelPlanner,
    PlannerConfig,
    PlannerUnavailable,
    ProviderTimeout,
    chat_options,
    provider_json,
)

FALLBACKS = {
    "planner": "policy",
    "translate": "original",
    "embed": "lexical",
    "rerank": "feature",
    "answer": "unavailable",
}
LOCAL = {"localhost", "127.0.0.1", "::1"}


@dataclass(frozen=True, slots=True)
class Binding:
    config: PlannerConfig
    timeout: float
    protocol: str

    @classmethod
    def load(cls, env: Mapping[str, str], name: str) -> Binding | None:
        prefix = "LOREATLAS_" + name.upper() + "_"
        enabled = env.get(prefix + "ENABLED", "false").strip().lower()
        if enabled == "false":
            return None
        local = env.get(prefix + "ALLOW_LOCAL_HTTP", "false").strip().lower()
        if enabled != "true" or local not in ("true", "false"):
            raise ValueError
        values = [env.get(prefix + k, "") for k in ("BASE_URL", "MODEL", "API_KEY")]
        if not all(values):
            return None
        config = PlannerConfig(*values, allow_local_http=local == "true")
        timeout = float(env.get(prefix + "TIMEOUT_SECONDS", "3" if name == "planner" else "12"))
        if not 0.1 <= timeout <= 30 or config.api_key == config.model:
            raise ValueError
        protocol = {"embed": "embeddings", "rerank": "rerank", "planner": "tools"}.get(name, "chat")
        if name == "rerank":
            protocol = env.get(prefix + "PROTOCOL", "rerank")
            if protocol not in {"rerank", "chat"}:
                raise ValueError
        return cls(config, timeout, protocol)

    @property
    def scope(self) -> str:
        return "local" if urlsplit(self.config.base_url).hostname in LOCAL else "external"


def _body(name: str, model: str) -> tuple[str, dict]:
    if name == "embed":
        return "/embeddings", {"model": model, "input": ["The library opens at noon."]}
    if name == "rerank":
        return "/rerank", {
            "model": model,
            "query": "books",
            "documents": ["library", "lake"],
            "top_n": 1,
        }
    prompts = {
        "translate": (
            "Translate only this sentence into Simplified Chinese: The library has three books."
        ),
        "chat_rank": (
            "Rank the following two documents by relevance to 'books'. "
            "0: A lake. 1: A library. Return only the JSON array of document "
            "indices, most relevant first."
        ),
        "answer": "What is two plus two? Reply with the single digit only.",
    }
    return "/chat/completions", {
        "model": model,
        "stream": False,
        "temperature": 0,
        "max_tokens": 128,
        "messages": [{"role": "user", "content": prompts[name]}],
    }


def _finite(value: object) -> bool:
    return type(value) in (int, float) and math.isfinite(value)


def _valid(name: str, payload: dict) -> bool:
    if name == "embed":
        (row,) = payload["data"]
        vector = row["embedding"]
        return (
            isinstance(vector, list)
            and 1 <= len(vector) <= 8192
            and all(map(_finite, vector))
            and any(vector)
            and row.get("index", 0) == 0
        )
    if name == "rerank":
        (row,) = payload["results"]
        return type(row["index"]) is int and row["index"] == 0 and _finite(row["relevance_score"])
    (choice,) = payload["choices"]
    message = choice["message"]
    text = message["content"]
    if (
        choice["finish_reason"] != "stop"
        or message["role"] != "assistant"
        or message.get("tool_calls")
        or message.get("function_call")
        or not isinstance(text, str)
    ):
        return False
    if name == "chat_rank":
        return bool(re.fullmatch(r"\s*\[\s*1\s*,\s*0\s*\]\s*", text))
    if name == "answer":
        return text.strip() == "4"
    return bool(len(text) <= 80 and "图书馆" in text and re.search(r"[三3]本书", text))


async def _probe(client: httpx.AsyncClient, name: str, binding: Binding) -> bool:
    config = binding.config
    if name == "planner":
        planner = ModelPlanner(client, config, timeout=binding.timeout)
        action = await planner.choose(
            "荷鲁斯", {"candidateCount": 0, "desiredCount": 1, "actions": [], "lastAction": None}
        )
        return action == "search_bm25"
    if name == "rerank" and binding.protocol == "chat":
        name = "chat_rank"
    path, body = _body(name, config.model)
    if path == "/chat/completions":
        body.update(chat_options(config))
    payload = await provider_json(client, config, path, body, binding.timeout)
    return isinstance(payload, dict) and _valid(name, payload)


class ProviderPolicy:
    """One serial call per explicitly named capability. Injected transports are simulations."""

    def __init__(self, env: Mapping[str, str] | None = None):
        env = os.environ if env is None else env
        self.bindings: dict[str, Binding] = {}
        self._results: dict[str, dict] = {}
        for name, fallback in FALLBACKS.items():
            binding = None
            try:
                binding = Binding.load(env, name)
                outcome = "untested" if binding else "not_configured"
            except (ValueError, PlannerUnavailable):
                outcome = "invalid_config"
            if binding:
                self.bindings[name] = binding
            self._results[name] = {
                "configured": binding is not None,
                "model": binding.config.model if binding else None,
                "testedAt": None,
                "scope": binding.scope if binding else None,
                "protocol": binding.protocol if binding else None,
                "outcome": outcome,
                "fallback": fallback,
                "attempts": 0,
                "realSuccesses": 0,
            }

    def capabilities(self) -> dict[str, dict]:
        return {name: dict(result) for name, result in self._results.items()}

    async def probe(
        self, names: list[str], *, transport: httpx.AsyncBaseTransport | None = None
    ) -> dict[str, dict]:
        if not names or len(set(names)) != len(names) or not set(names) <= FALLBACKS.keys():
            raise ValueError("Specify each supported capability at most once")
        for name in names:
            binding = self.bindings.get(name)
            if binding is None:
                continue
            result = self._results[name]
            result.update(
                testedAt=datetime.now(UTC).isoformat(),
                attempts=1,
                realSuccesses=0,
                outcome="failed",
            )
            try:
                async with httpx.AsyncClient(
                    transport=transport, trust_env=False, follow_redirects=False
                ) as client:
                    if await _probe(client, name, binding):
                        if transport is None:
                            result.update(outcome="passed", realSuccesses=1)
                        else:
                            result["outcome"] = "simulated"
            except ProviderTimeout:
                result["outcome"] = "timeout"
            except (
                PlannerUnavailable,
                ValueError,
                TypeError,
                KeyError,
                IndexError,
                AttributeError,
                OverflowError,
            ):
                result["outcome"] = "failed"
        return self.capabilities()
