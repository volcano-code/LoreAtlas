"""Bounded dependency checks that never run the recommendation graph or a model."""

import asyncio
import json
from typing import Literal

import httpx
from pydantic import BaseModel, ConfigDict

from . import __version__

MAX_READINESS_BYTES = 4096
READINESS_DEADLINE_SECONDS = 1.5


def _unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("Duplicate health field")
        result[key] = value
    return result


def _invalid_constant(_value):
    raise ValueError("Non-JSON health value")


async def catalogue_ready(client: httpx.AsyncClient) -> bool:
    """A dependency observation, not a provider canary or an execution slot."""
    try:
        async with asyncio.timeout(READINESS_DEADLINE_SECONDS):
            async with client.stream(
                "GET",
                "/api/v1/health/ready",
                headers={"Accept": "application/json", "Accept-Encoding": "identity"},
                timeout=httpx.Timeout(1.0, connect=0.5, pool=0.25),
            ) as response:
                if response.status_code != 200:
                    return False
                if (
                    response.headers.get("content-encoding", "identity").strip().lower()
                    != "identity"
                ):
                    return False
                if (
                    response.headers.get("content-type", "").split(";", 1)[0].strip().lower()
                    != "application/json"
                ):
                    return False
                length = response.headers.get("content-length")
                if length is not None and not 0 <= int(length) <= MAX_READINESS_BYTES:
                    return False
                payload = bytearray()
                async for chunk in response.aiter_bytes():
                    if len(chunk) > MAX_READINESS_BYTES - len(payload):
                        return False
                    payload.extend(chunk)
                value = json.loads(
                    payload.decode("utf-8"),
                    object_pairs_hook=_unique_object,
                    parse_constant=_invalid_constant,
                )
                if not isinstance(value, dict):
                    return False
                checks = value.get("checks")
                return (
                    value.get("status") == "ok"
                    and value.get("service") == "catalogue"
                    and value.get("version") == __version__
                    and isinstance(checks, dict)
                    and checks.get("startup") == "ready"
                    and checks.get("database") == "up"
                    and checks.get("schema") == "ready"
                )
    except (TimeoutError, httpx.HTTPError, ValueError, UnicodeError, RecursionError):
        # Never expose URLs, credentials, database errors or upstream response text.
        return False


class ProviderState(BaseModel):
    model_config = ConfigDict(extra="forbid")
    configured: bool
    model: str | None
    testedAt: str | None
    protocol: Literal["chat", "tools", "embeddings", "rerank"] | None
    scope: Literal["local", "external"] | None
    outcome: Literal[
        "untested", "not_configured", "invalid_config", "timeout", "failed", "passed", "simulated"
    ]
    fallback: Literal["policy", "original", "lexical", "feature", "unavailable"]
    attempts: int
    realSuccesses: int


class ProviderCapabilities(BaseModel):
    model_config = ConfigDict(extra="forbid")
    planner: ProviderState
    translate: ProviderState
    embed: ProviderState
    rerank: ProviderState
    answer: ProviderState
