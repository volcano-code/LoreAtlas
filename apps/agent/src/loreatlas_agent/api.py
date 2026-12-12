import asyncio
import logging
import os
import time
from contextlib import AsyncExitStack, asynccontextmanager
from uuid import uuid4

import httpx
from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from . import __version__
from .catalogue import CatalogueUnavailable, ToolBudgetExceeded
from .models import (
    CapabilitiesResponse,
    ErrorEnvelope,
    HealthResponse,
    ReadinessResponse,
    RecommendationRequest,
    RecommendationResponse,
    RecommendationStreamFrame,
)
from .planner import ModelPlanner, PlannerConfig
from .providers import ProviderPolicy
from .readiness import ProviderCapabilities, catalogue_ready
from .streaming import RecommendationStreamingResponse
from .workflow import RecommendationWorkflow

logger = logging.getLogger("loreatlas.agent")


class BodyLimitMiddleware:
    """Bound actual bytes, including chunked requests without Content-Length."""

    def __init__(self, app, limit: int = 65_536):
        self.app = app
        self.limit = limit

    async def __call__(self, scope, receive, send):
        if scope["type"] != "http" or scope["method"] not in {"POST", "PUT", "PATCH"}:
            await self.app(scope, receive, send)
            return

        async def reject(status, code, message):
            request_id = str(uuid4())
            response = JSONResponse(
                status_code=status,
                content={"error": {"code": code, "message": message}, "requestId": request_id},
                headers={
                    "X-Request-Id": request_id,
                    "X-Content-Type-Options": "nosniff",
                    "Cache-Control": "no-store",
                },
            )
            await response(scope, receive, send)

        length = dict(scope["headers"]).get(b"content-length")
        if length:
            try:
                value = int(length)
                if value < 0:
                    raise ValueError()
                if value > self.limit:
                    await reject(413, "BODY_TOO_LARGE", "请求体超过限制")
                    return
            except ValueError:
                await reject(400, "INVALID_LENGTH", "请求体长度无效")
                return
        messages = []
        size = 0
        while True:
            message = await receive()
            if message["type"] == "http.disconnect":
                return
            size += len(message.get("body", b""))
            if size > self.limit:
                await reject(413, "BODY_TOO_LARGE", "请求体超过限制")
                return
            messages.append(message)
            if not message.get("more_body", False):
                break
        iterator = iter(messages)

        async def bounded_receive():
            try:
                return next(iterator)
            except StopIteration:
                return await receive()

        await self.app(scope, bounded_receive, send)


def error_response(request: Request, status: int, code: str, message: str):
    return JSONResponse(
        status_code=status,
        content={
            "error": {"code": code, "message": message},
            "requestId": getattr(request.state, "request_id", str(uuid4())),
        },
    )


def create_app(
    transport: httpx.AsyncBaseTransport | None = None,
    *,
    planner_transport: httpx.AsyncBaseTransport | None = None,
) -> FastAPI:
    @asynccontextmanager
    async def lifespan(app: FastAPI):
        base_url = os.getenv("LOREATLAS_CATALOGUE_URL", "http://127.0.0.1:18080")
        deadline = float(os.getenv("LOREATLAS_AGENT_TIMEOUT_SECONDS", "12"))
        concurrent = int(os.getenv("LOREATLAS_AGENT_CONCURRENCY", "8"))
        if not 1 <= concurrent <= 64 or not 0 < deadline <= 120:
            raise ValueError("Invalid agent runtime limits")
        url = httpx.URL(base_url)
        if (
            url.scheme not in {"http", "https"}
            or not url.host
            or url.username
            or url.password
            or url.query
            or url.fragment
            or url.path not in {"", "/"}
        ):
            raise ValueError("Invalid catalogue URL")
        planner_config = PlannerConfig.from_env()
        app.state.providers = ProviderPolicy()
        async with AsyncExitStack() as resources:
            client = await resources.enter_async_context(
                httpx.AsyncClient(
                    base_url=base_url,
                    timeout=httpx.Timeout(5, connect=2),
                    transport=transport,
                    follow_redirects=False,
                    trust_env=False,
                    limits=httpx.Limits(max_connections=16, max_keepalive_connections=8),
                )
            )
            planner = None
            if planner_config is not None:
                provider_client = await resources.enter_async_context(
                    httpx.AsyncClient(
                        timeout=httpx.Timeout(3, connect=1.5),
                        transport=planner_transport,
                        follow_redirects=False,
                        trust_env=False,
                        limits=httpx.Limits(max_connections=8, max_keepalive_connections=4),
                    )
                )
                binding = app.state.providers.bindings.get("planner")
                if binding is None:
                    raise ValueError("Invalid planner settings")
                # Never expand the live workflow's three-second model budget.
                planner = ModelPlanner(
                    provider_client, planner_config, timeout=min(3.0, binding.timeout)
                )
            app.state.llm_configured = planner is not None
            app.state.workflow = RecommendationWorkflow(
                client, timeout_seconds=deadline, planner=planner
            )
            app.state.slots = asyncio.Semaphore(concurrent)
            app.state.readiness_client = client
            app.state.readiness_slots = asyncio.Semaphore(2)
            yield

    app = FastAPI(
        title="LoreAtlas Catalogue Workflow",
        version=__version__,
        lifespan=lifespan,
        description=(
            "Bounded metadata retrieval and conditional planning. "
            "Optional model planning is disabled by default; "
            "source content is never sent to the model."
        ),
    )

    @app.middleware("http")
    async def request_context(request: Request, call_next):
        request.state.request_id = str(uuid4())
        started = time.monotonic()
        response = await call_next(request)
        response.headers["X-Request-Id"] = request.state.request_id
        response.headers["X-Content-Type-Options"] = "nosniff"
        response.headers["Cache-Control"] = "no-store"
        if request.url.path == "/v1/recommendations/stream":
            logger.info(
                "response_started id=%s status=%s headers_ms=%s",
                request.state.request_id,
                response.status_code,
                int((time.monotonic() - started) * 1000),
            )
        else:
            logger.info(
                "request_completed id=%s status=%s elapsed_ms=%s",
                request.state.request_id,
                response.status_code,
                int((time.monotonic() - started) * 1000),
            )
        return response

    @app.exception_handler(RequestValidationError)
    async def validation_error(request: Request, _exc):
        return error_response(request, 422, "INVALID_REQUEST", "请检查查询、分类、数量和作品 ID")

    @app.exception_handler(CatalogueUnavailable)
    async def upstream_error(request: Request, _exc):
        return error_response(
            request, 503, "CATALOGUE_UNAVAILABLE", "书目服务暂时不可用，请稍后重试"
        )

    @app.exception_handler(TimeoutError)
    async def timeout_error(request: Request, _exc):
        return error_response(request, 504, "WORKFLOW_TIMEOUT", "本次检索已超时，请缩小条件后重试")

    @app.exception_handler(ToolBudgetExceeded)
    async def budget_error(request: Request, _exc):
        return error_response(request, 503, "TOOL_BUDGET_EXCEEDED", "本次检索达到工具调用上限")

    @app.get("/health", response_model=HealthResponse)
    async def health():
        return {
            "status": "ok",
            "version": __version__,
            "mode": "catalogue_workflow",
            "llmEnabled": app.state.llm_configured,
            "generationEnabled": False,
        }

    @app.get(
        "/ready",
        response_model=ReadinessResponse,
        responses={
            503: {
                "model": ReadinessResponse,
                "description": "Dependency is unavailable or probe slots are busy",
            }
        },
        description=(
            "Bounded catalogue readiness check; does not execute a recommendation or call a model."
        ),
    )
    async def ready():
        def response(state: str):
            healthy = state == "up"
            return JSONResponse(
                status_code=200 if healthy else 503,
                content={
                    "status": "ok" if healthy else "unavailable",
                    "service": "agent",
                    "version": __version__,
                    "checks": {"catalogue": state},
                },
            )

        try:
            await asyncio.wait_for(app.state.readiness_slots.acquire(), timeout=0.05)
        except TimeoutError:
            return response("busy")
        try:
            return response("up" if await catalogue_ready(app.state.readiness_client) else "down")
        finally:
            app.state.readiness_slots.release()

    @app.get("/v1/providers", response_model=ProviderCapabilities)
    async def provider_capabilities():
        """Configuration only. Health checks and browser calls never initiate probes."""
        return app.state.providers.capabilities()

    @app.get("/v1/capabilities", response_model=CapabilitiesResponse)
    async def capabilities():
        return {
            "version": __version__,
            "defaultStrategy": "baseline",
            "strategies": ["baseline", "bm25", "hybrid", "rerank", "agent"],
            "planner": "llm" if app.state.llm_configured else "policy",
            "llmConfigured": app.state.llm_configured,
            "denseRetrieval": False,
            "reranker": "feature",
            "metadataOnly": True,
            "maxToolCalls": 8,
            "maxModelCalls": 3,
        }

    @app.post(
        "/v1/recommendations",
        response_model=RecommendationResponse,
        responses={
            400: {"model": ErrorEnvelope, "description": "Invalid Content-Length"},
            413: {"model": ErrorEnvelope, "description": "Actual request body exceeds 64 KiB"},
            422: {
                "model": ErrorEnvelope,
                "description": "Invalid query, category, count or work IDs",
            },
            429: {
                "model": ErrorEnvelope,
                "description": "Concurrency slots are occupied; retry later",
            },
            503: {
                "model": ErrorEnvelope,
                "description": "Catalogue unavailable or tool budget exhausted",
            },
            504: {"model": ErrorEnvelope, "description": "Workflow deadline exceeded"},
        },
    )
    async def recommend(payload: RecommendationRequest, request: Request):
        try:
            await asyncio.wait_for(request.app.state.slots.acquire(), timeout=0.05)
        except TimeoutError:
            response = error_response(request, 429, "BUSY", "推荐请求较多，请稍后重试")
            response.headers["Retry-After"] = "2"
            return response
        try:
            return await request.app.state.workflow.run(payload)
        finally:
            request.app.state.slots.release()

    @app.post(
        "/v1/recommendations/stream",
        status_code=200,
        response_class=RecommendationStreamingResponse,
        responses={
            200: {
                "model": RecommendationStreamFrame,
                "description": (
                    "UTF-8 NDJSON: one typed frame per line, at most 32 completed-node trace "
                    "frames followed by exactly one result or sanitized error. Result.trace "
                    "equals the emitted traces. A dropped connection has no terminal guarantee."
                ),
            },
            400: {"model": ErrorEnvelope, "description": "Invalid Content-Length"},
            413: {"model": ErrorEnvelope, "description": "Actual request body exceeds 64 KiB"},
            422: {"model": ErrorEnvelope, "description": "Invalid request fields"},
            429: {"model": ErrorEnvelope, "description": "Concurrency slots are occupied"},
        },
    )
    async def recommend_stream(payload: RecommendationRequest, request: Request):
        try:
            await asyncio.wait_for(request.app.state.slots.acquire(), timeout=0.05)
        except TimeoutError:
            response = error_response(request, 429, "BUSY", "推荐请求较多，请稍后重试")
            response.headers["Retry-After"] = "2"
            return response
        try:
            return RecommendationStreamingResponse(
                request.app.state.workflow,
                payload,
                request.app.state.slots.release,
                request_id=request.state.request_id,
            )
        except BaseException:
            request.app.state.slots.release()
            raise

    app.add_middleware(BodyLimitMiddleware)
    default_openapi = app.openapi

    def documented_openapi():
        document = default_openapi()
        responses = document["paths"]["/v1/recommendations/stream"]["post"]["responses"]
        # FastAPI assumes non-JSON response classes are unstructured strings,
        # while all extra responses inherit their media type. NDJSON has typed
        # individual frames, and admission failures still use ordinary JSON.
        responses["200"]["content"]["application/x-ndjson"]["schema"].pop("type", None)
        for code in ("400", "413", "422", "429"):
            content = responses[code]["content"]
            if "application/x-ndjson" in content:
                content["application/json"] = content.pop("application/x-ndjson")
        return document

    app.openapi = documented_openapi
    return app


app = create_app()
