# M6 durable recommendation execution contract

Version 0.6.0. Extends the existing account and retrieval contracts. Java owns
account data, durable jobs and events; Python executes the existing read-only
bounded graph. This is execution history, not storage of hidden reasoning or
source-page text. The original synchronous APIs remain compatible.

## Account HTTP API

All paths below are under `/api/v1/me/recommendation-runs`. All responses are
private / no-store. Existing database sessions, owner isolation, Origin and
CSRF checks apply; mutations require Origin and X-CSRF-Token. Another owner's
ID returns 404.

- `POST /api/v1/me/recommendation-runs`: existing account RecommendationRequest plus required
  `Idempotency-Key` (1–128 `[A-Za-z0-9._:-]+`). Returns 202
  `{run: RunDetail, created: boolean}`. The key binds the normalized caller
  request, not subsequent shelf changes. Same owner/key/body returns the
  original run; changed body returns 409 IDEMPOTENCY_CONFLICT. The initial
  creation captures effective read exclusions from the database in the same
  account-locked transaction; retries do not recompute them.
- `GET /api/v1/me/recommendation-runs?limit=20&offset=0`: `{items: RunSummary[],total,limit,offset}`,
  newest first, limit 1–50, offset 0–100.
- `GET /{id}`: RunDetail.
- `POST /{id}/cancel`: RunDetail. Atomically changes queued/running to cancelled;
  terminal requests return their unchanged state. Cancellation does not undo
  completed reads or external calls already made.
- `DELETE /{id}`: 204 for terminal run deletion, 409 RUN_ACTIVE for active run.
  Events and result are deleted together. Its idempotency key is then reusable.
  A cancelled/interrupted run whose HTTP claim is still being released also
  returns RUN_ACTIVE until cleanup or claim expiry; deleting its lease early
  must not allow an additional concurrent external execution.
- `GET /{id}/events?after=0`: `{runId,items:RunEvent[],lastSequence,status}`;
  returns committed events after the cursor, at most 40. A cursor ahead of the
  run's latest event is invalid, never silently skipped.
- `GET /{id}/stream?after=0`: `text/event-stream`, a configured 20-second subscription timeout,
  comment heartbeats and `retry: 1000`. `Last-Event-ID` is also
  accepted; if both explicit cursors are present they must agree. Each committed
  event has `id: <sequence>`, `event: run`, and JSON RunEvent as `data`.
  Terminal delivery closes the stream; reconnecting at the terminal cursor
  closes without replay. The browser reconnects using its last accepted cursor.
  Disconnect stops this subscription only. It does not cancel the durable run.

Admission errors, including authentication, ownership and invalid cursors, use
the normal `application/json` error envelope and preserve their HTTP status even
when the request's Accept header is `text/event-stream`. After SSE headers have
been committed, revocation or delivery failure closes the subscription rather
than attempting to replace it with a JSON response.

`RunSummary`:

```text
{id,status,query,strategy,createdAt,startedAt,finishedAt,lastSequence,
 error:{code,message}|null}
```

`RunDetail` adds `request` (normalized original account request),
`effectiveExcludeWorkIds` (frozen server exclusions), and
`result: RecommendationResponse|null`. Nullable timestamps are explicit null.
The Java `id` and Python `result.runId` are different identifiers.
The result preserves the returned work metadata, reason, evidence IDs and
execution trace. It does not acquire or freeze source-page content or a new
independent source-metadata snapshot. A history view that resolves source links
from the live source endpoint must label those source records as current values.

`RunEvent`:

```text
{sequence,type,createdAt,data}
type = accepted | started | trace | terminal
accepted.data = {status:"queued"}
started.data = {status:"running"}
trace.data = existing TraceEvent
terminal.data = {status,error:{code,message}|null}
```

States: `queued`, `running`, `succeeded`, `failed`, `cancelled`, `interrupted`.
The final four are terminal. `succeeded` means a valid workflow response was
committed; empty results, clarification and a returned provider_error retain
their existing execution.stopReason and warnings. It is not a quality score or
proof of a successful external model call. Final results are fetched from the
detail endpoint rather than duplicated in every SSE frame.

## Persistence, concurrency and recovery

- Flyway V5 adds runs, events and one dispatch-lock row; existing tables remain
  intact. Run state changes and their events commit atomically. At most one
  terminal event wins a cancellation/completion race. Event sequence is strictly
  increasing and each run is bounded to 40 persisted events.
- At most 2 active runs per account, 100 retained runs per account, 20 globally
  queued runs and 2 globally running runs. Creation/claim serialize against the
  shared dispatch lock before the account/run row; remote I/O never holds a DB
  transaction or a connection. Queue admission/capacity errors are explicit.
  A terminal run still holding a live claim counts toward the global executing
  limit until its HTTP work exits or the deadline expires. Admission errors are
  429 RUN_ACCOUNT_BUSY, 422 RUN_HISTORY_LIMIT and 503 RUN_QUEUE_FULL.
- A claim assigns an instance owner and a bounded 30-second execution deadline.
  Workers use a bounded executor, never an unbounded per-request background
  task. No automatic retry of running work or model calls is claimed.
- Queued jobs can be claimed after restart. An expired running claim becomes
  interrupted with a durable terminal event; an unexpired job owned by another
  instance is not interrupted by startup. Late output cannot resurrect any
  terminal run. Graceful shutdown cancels owned work and records interruption
  when persistence is available; a hard crash relies on deadline recovery.
- Completed records, request exclusions, result and progress survive restart.
  History replays recorded facts; it does not reexecute the graph. A new run
  uses a new idempotency key and the current shelf/catalogue.
- Result size is at most 2 MiB; requests 64 KiB. There is no hidden unbounded
  retention: users can delete terminal records to free the 100-record quota.
  Global account/storage administration remains a deployment concern.
- SSE subscription count is bounded. Session validity is rechecked before
  data delivery and heartbeat; revocation closes a subscription. No DB
  transaction spans a wait. The deadline cancels the subscriber task; read-loop
  cleanup closes the emitter. Blocking socket-write behavior also depends on
  the Servlet container, so the configured timeout is not a verified worst-case
  resource-release SLA for an unresponsive peer.
  Each Java instance admits at most 16 simultaneous subscriptions; saturation
  returns 503 RUN_STREAM_LIMIT before headers. SSE events are small bounded
  records and do not carry the full 2 MiB final response.

## Python execution stream

`POST /v1/recommendations/stream` accepts the existing RecommendationRequest.
It returns `application/x-ndjson`. Each UTF-8 JSON line is one of:

```text
{type:"trace",trace:TraceEvent}
{type:"result",result:RecommendationResponse}
{type:"error",error:{code,message}}
```

At most 32 trace frames, one terminal frame. Trace sequences start at one and
are contiguous; the result trace must exactly match emitted trace objects.
Node events are yielded when the real graph node completes, not reconstructed
after the final result or emitted on an artificial timer. The same execution
supplies both trace and result; all existing limits and strategy semantics apply.
Java verifies frame type/order/size, final telemetry, trace agreement and hard
constraints before committing success. EOF without a terminal frame, duplicate
terminal/trace, unknown frame, oversized bytes or malformed JSON fail explicitly.
Each trace frame is at most 8 KiB, the complete result frame including its
wrapper is at most 2 MiB, and the stream total is at most 3 MiB. The transport
allows a 2-second grace beyond the configured workflow deadline. These are byte
and time ceilings, not measured throughput or latency guarantees.
Transport redirects are disabled and the configured Agent origin is fixed.
No account ID, cookie, CSRF value or browser-supplied URL reaches Python.

Validation and admission errors before streaming use the existing JSON error
envelope. Workflow errors after headers use a sanitized terminal error frame
when the transport remains writable. A disconnected or stalled transport can
end without a terminal frame; Java rejects that incomplete response. Stream
cleanup cancels the graph and returns the request slot even on send failure;
actual running CPU work keeps its ticket until the thread truly finishes.
The original 8 catalogue HTTP calls / 3 model calls / default 12-second overall
deadline and 2 actual CPU tasks per workflow remain in force.

## Browser contract

Existing synchronous recommendation remains available. Signed-in users can
explicitly choose a background execution and navigate to `/runs/{id}`. `/runs`
lists their retained history. Detail renders actual committed steps, terminal
warnings, immutable returned result, cancellation and confirmed deletion.
It does not invent completion percentages or label replay as a fresh model call.
Requests, streaming readers and visible data are bound to auth revision / owner;
logout or account switching aborts them and prevents late private data from
rendering. Private history, results and credentials are not written to
localStorage or sessionStorage. The existing session still uses its protected
HttpOnly cookie. SSE parsing and automatic retries are bounded; after retry
exhaustion an explicit reconnect action remains available.

## Acceptance boundary

Verify real progress before result, all five strategies, slot cleanup,
idempotency despite shelf changes, hard filters, cross-account denial,
cancel/complete races, bounded queue/history, malformed and stalled Agent
streams, cursor replay, revoked sessions, restart recovery and old-table
migration preservation. Report local synthetic protocol fault tests separately
from genuine service runs and provider canaries. This milestone does not claim
a live provider call, independent human review, indexing/outbox, Docker or public
deployment unless those were separately executed and observed.
