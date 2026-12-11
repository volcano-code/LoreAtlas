"""Bounded NDJSON transport for the existing read-only graph.

The producer has one request slot, a two-frame queue and the workflow's original
deadline. Transport lifetime is also bounded, including a client that stops
reading. Closing a stream cancels the graph but deliberately does not release
the workflow's CPU tickets before the actual worker threads finish.
"""

import asyncio
import logging
import time
from collections.abc import Callable
from contextlib import suppress

import anyio
from starlette.requests import ClientDisconnect
from starlette.responses import StreamingResponse

from .catalogue import CatalogueUnavailable, ToolBudgetExceeded
from .models import (
    RecommendationRequest,
    StreamErrorFrame,
    StreamResultFrame,
    StreamTraceFrame,
    TraceEvent,
)
from .workflow import RecommendationWorkflow

MAX_TRACE_BYTES = 8 * 1024
MAX_RESULT_BYTES = 2 * 1024 * 1024
MAX_STREAM_BYTES = 3 * 1024 * 1024
TRANSPORT_GRACE_SECONDS = 2
logger = logging.getLogger("loreatlas.agent")

ERROR_MESSAGES = {
    "CATALOGUE_UNAVAILABLE": "书目服务暂时不可用，请稍后重试",
    "WORKFLOW_TIMEOUT": "本次检索已超时，请缩小条件后重试",
    "TOOL_BUDGET_EXCEEDED": "本次检索达到工具调用上限",
    "WORKFLOW_FAILED": "本次检索未能完成，请稍后重试",
    "RESULT_TOO_LARGE": "本次检索结果超过传输限制，请缩小条件后重试",
}


class StreamSizeExceeded(Exception):
    pass


class RecommendationEventStream:
    """One producer and bounded backpressure; no durable state lives in Python."""

    def __init__(self, workflow: RecommendationWorkflow, payload: RecommendationRequest):
        self.workflow = workflow
        self.payload = payload
        self.queue: asyncio.Queue[bytes | None] = asyncio.Queue(maxsize=2)
        self.task: asyncio.Task | None = None
        self.bytes_written = 0
        self.traces: list[TraceEvent] = []

    async def emit(self, frame: StreamTraceFrame | StreamResultFrame | StreamErrorFrame):
        data = (frame.model_dump_json() + "\n").encode("utf-8")
        limit = MAX_TRACE_BYTES if frame.type == "trace" else MAX_RESULT_BYTES
        # Leave room for a single bounded terminal error if a result is oversized.
        if len(data) > limit or self.bytes_written + len(data) > MAX_STREAM_BYTES - 4096:
            raise StreamSizeExceeded()
        await self.queue.put(data)
        self.bytes_written += len(data)

    async def on_trace(self, event: TraceEvent):
        if len(self.traces) >= 32 or event.sequence != len(self.traces) + 1:
            raise ValueError("Invalid execution trace")
        await self.emit(StreamTraceFrame(trace=event))
        self.traces.append(event)

    async def produce(self):
        try:
            result = await self.workflow.run(self.payload, on_trace=self.on_trace)
            if result.trace != self.traces:
                raise ValueError("Execution trace differs from emitted events")
            await self.emit(StreamResultFrame(result=result))
        except asyncio.CancelledError:
            # A disconnected or explicitly cancelled run has no synthetic final
            # result. Java owns the cancellation record and its terminal race.
            raise
        except Exception as exc:
            if isinstance(exc, CatalogueUnavailable):
                code = "CATALOGUE_UNAVAILABLE"
            elif isinstance(exc, TimeoutError):
                code = "WORKFLOW_TIMEOUT"
            elif isinstance(exc, ToolBudgetExceeded):
                code = "TOOL_BUDGET_EXCEEDED"
            elif isinstance(exc, StreamSizeExceeded):
                code = "RESULT_TOO_LARGE"
            else:
                code = "WORKFLOW_FAILED"
            # No exception text, provider response, query, credentials or internal
            # state crosses the transport boundary, including unexpected errors.
            await self.emit(StreamErrorFrame(error={"code": code, "message": ERROR_MESSAGES[code]}))
        await self.queue.put(None)

    async def frames(self):
        self.task = asyncio.create_task(self.produce(), name="loreatlas-ndjson-producer")
        try:
            while (frame := await self.queue.get()) is not None:
                yield frame
        finally:
            await self.close()

    def cancel(self):
        if self.task is not None and not self.task.done():
            self.task.cancel()

    async def close(self):
        self.cancel()
        if self.task is not None:
            with suppress(asyncio.CancelledError):
                await self.task


class RecommendationStreamingResponse(StreamingResponse):
    media_type = "application/x-ndjson"

    def __init__(
        self,
        workflow: RecommendationWorkflow,
        payload: RecommendationRequest,
        release: Callable[[], None],
        *,
        request_id: str | None = None,
    ):
        self.event_stream = RecommendationEventStream(workflow, payload)
        self.release = release
        self.closed = False
        self.request_id = request_id
        self.transport_timeout = workflow.timeout_seconds + TRANSPORT_GRACE_SECONDS
        super().__init__(
            self.event_stream.frames(),
            media_type=self.media_type,
            headers={"Cache-Control": "no-store", "X-Accel-Buffering": "no"},
        )

    async def __call__(self, scope, receive, send):
        started = time.monotonic()
        tasks: list[asyncio.Task] = []
        try:
            # Listen even on ASGI 2.4: while a tool is pending there may be no
            # further send() on which the server could signal the disconnect.
            tasks = [
                asyncio.create_task(self.stream_response(send)),
                asyncio.create_task(self.listen_for_disconnect(receive)),
            ]
            async with asyncio.timeout(self.transport_timeout):
                finished, _pending = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
                for task in finished:
                    task.result()
        except (ClientDisconnect, OSError, TimeoutError):
            # A broken/stalled transport cannot reliably receive a terminal
            # error. Its caller must treat missing terminal/EOF as a failure.
            pass
        finally:
            self.event_stream.cancel()
            for task in tasks:
                if not task.done():
                    task.cancel()
            if not self.closed:
                self.closed = True
                self.release()
            # Starlette's ASGI >= 2.4 send-error branch does not close its body
            # iterator. Older ASGI branches cancel through AnyIO; shield cleanup
            # there too so request slots and graph tasks cannot be stranded.
            with anyio.CancelScope(shield=True):
                await asyncio.gather(*tasks, return_exceptions=True)
                await self.event_stream.close()
                await self.body_iterator.aclose()
            logger.info(
                "stream_closed id=%s transport_elapsed_ms=%s",
                self.request_id,
                int((time.monotonic() - started) * 1000),
            )
