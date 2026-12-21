"""Run as a separate local worker process, never mounted on the public Agent."""

from __future__ import annotations

import asyncio
import os
import re
import secrets
from collections.abc import Mapping
from contextlib import asynccontextmanager
from dataclasses import asdict

import httpx
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse
from starlette.requests import ClientDisconnect

from .planner import PlannerUnavailable, _json
from .providers import Binding
from .translation import (
    InvalidTranslation,
    ModelNotConnected,
    PreflightFailure,
    RequestBatch,
    translate,
)

MAX_BODY = 512 * 1024
BODY_TIMEOUT = 5
OLLAMA = "http://127.0.0.1:11434/v1"
LOCAL_MODELS = frozenset({"qwen3:8b-q4_K_M"})
HEADERS = {"Cache-Control": "no-store", "X-Content-Type-Options": "nosniff"}


def _reply(status: int, **content):
    return JSONResponse(content, status_code=status, headers=HEADERS)


class _LoopbackTransport(httpx.AsyncBaseTransport):
    """Only connection setup failures prove a POST was never sent."""

    def __init__(self, transport):
        self.transport = transport or httpx.AsyncHTTPTransport(trust_env=False, retries=0)

    async def handle_async_request(self, request):
        try:
            return await self.transport.handle_async_request(request)
        except (httpx.ConnectError, httpx.ConnectTimeout, httpx.PoolTimeout):
            raise ModelNotConnected from None

    async def aclose(self):
        await self.transport.aclose()


def create_app(
    env: Mapping[str, str] | None = None, *, transport: httpx.AsyncBaseTransport | None = None
):
    @asynccontextmanager
    async def lifespan(app):
        settings = os.environ if env is None else env
        secret = settings.get("LOREATLAS_TRANSLATION_SECRET", "")
        try:
            binding = Binding.load(settings, "translate")
        except (ValueError, PlannerUnavailable):
            binding = None
        if (
            not re.fullmatch("[!-~]{32,512}", secret)
            or not binding
            or binding.config.base_url != OLLAMA
            or binding.config.model not in LOCAL_MODELS
            or binding.config.api_key != "local-only"
        ):
            binding = None
        app.state.binding = binding
        app.state.token = ("Bearer " + secret).encode("ascii") if binding else b""
        app.state.lock = asyncio.Lock()
        async with httpx.AsyncClient(
            transport=_LoopbackTransport(transport), trust_env=False, follow_redirects=False
        ) as client:
            app.state.inference = client
            yield

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    @app.post("/internal/v1/translate")
    async def private_translate(request: Request):
        binding = app.state.binding
        if not binding:
            return _reply(503, code="NOT_DISPATCHED")
        auth = request.headers.getlist("authorization")
        if len(auth) != 1 or not secrets.compare_digest(auth[0].encode("latin1"), app.state.token):
            return _reply(401, code="NOT_DISPATCHED")
        if "origin" in request.headers or "cookie" in request.headers:
            return _reply(403, code="NOT_DISPATCHED")
        if (
            request.headers.get("content-type", "").split(";")[0].strip().lower()
            != "application/json"
        ):
            return _reply(415, code="NOT_DISPATCHED")
        data = bytearray()
        try:
            async with asyncio.timeout(BODY_TIMEOUT):
                async for part in request.stream():
                    if len(data) + len(part) > MAX_BODY:
                        return _reply(413, code="NOT_DISPATCHED")
                    data.extend(part)
            batch = RequestBatch.model_validate(_json(data))
        except (
            ClientDisconnect,
            TimeoutError,
            ValueError,
            OverflowError,
            RecursionError,
            TypeError,
        ):
            return _reply(400, code="NOT_DISPATCHED")
        if binding.config.model != batch.model:
            return _reply(400, code="NOT_DISPATCHED", requestId=batch.requestId)
        if app.state.lock.locked():
            return _reply(429, code="NOT_DISPATCHED", requestId=batch.requestId)
        async with app.state.lock:
            try:
                rows, usage = await translate(app.state.inference, binding, batch)
            except InvalidTranslation as error:
                return _reply(
                    422,
                    code="INVALID_TRANSLATION",
                    usage=asdict(error.usage),
                    requestId=batch.requestId,
                )
            except PreflightFailure:
                return _reply(400, code="NOT_DISPATCHED", requestId=batch.requestId)
            except ModelNotConnected:
                return _reply(503, code="NOT_DISPATCHED", requestId=batch.requestId)
            except (TimeoutError, PlannerUnavailable, RuntimeError, ValueError):
                return _reply(502, code="INDETERMINATE", requestId=batch.requestId)
        return _reply(200, translations=rows, usage=asdict(usage), requestId=batch.requestId)

    return app


app = create_app()
