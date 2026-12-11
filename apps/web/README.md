# LoreAtlas Web

Next.js App Router + React + TypeScript. The interface uses original CSS/SVG ornaments and metadata cover labels, not publisher cover images. All catalogue data comes from the business API; network failures produce visible error states and never substitute mocked book records.

## Run

Use Node.js 22 LTS or a compatible newer version.

```bash
npm ci
npm run dev
```

The default URL is `http://localhost:3000`. Start the business API on port `18080` and the recommendation service on port `18081`.

```bash
npm run build
npm run start
```

`build` performs the normal Next.js TypeScript checks and prepares the standalone output including public assets. `start` runs that output, binding to `0.0.0.0`; set `LOREATLAS_WEB_HOST=127.0.0.1` to bind only to loopback. Do not run the build and development server against the same `.next` directory concurrently.

`CATALOGUE_API_URL` and `AGENT_API_URL` configure same-origin proxies; production rewrites are resolved at build time. Docker build arguments set them to `http://api:18080` and `http://agent:18081`. These are internal service origins, not browser-exposed credentials.

## Checks

```bash
npm run typecheck
npm test
npm run build
```

The 53 unit tests cover catalogue filtering and safe links, local shelf recovery, account request isolation and HTTP error handling, bounded request deadlines, correction field/evidence validation, nullable edits and safe idempotent retries. M4 coverage also checks strategy forwarding, honest legacy/policy/model labels, configuration-versus-live-call distinctions and finite ranking-score presentation. M5 adds guest/account reading-state separation, save preconditions, invalid progress/evidence rejection, selection invalidation and delayed private-response isolation. M6 adds 14 checks for SSE framing and UTF-8 boundaries, early delivery, cursor integrity, memory limits, stream cancellation, owner invalidation, synchronous result visibility before account-transition effects and truthful terminal states. Cross-service browser tests are maintained at the repository level.

## Pages

| Route | Behaviour |
|---|---|
| `/` | Live catalogue totals, four world entrances, catalogue records |
| `/catalog` | Search, category/entity/verified-Chinese filters, shareable URL state, pagination |
| `/works/[id]` | Source-linked work/edition/entity information, paginated approved change history |
| `/works/[id]/correct` | Authenticated evidence-backed correction form; content precondition and idempotent retries |
| `/recommend` | Five strategies and actual telemetry; synchronous by default, with an explicit account background-run option |
| `/runs` | Account-owned retained runs, status, pagination and links to saved execution records |
| `/runs/[id]` | Real committed progress, bounded SSE resume, immutable returned result, cancellation and confirmed deletion |
| `/routes` | Source-backed route catalogue with world and character/faction filters |
| `/routes/[id]` | Target-prefix preview, explicit Chinese-version gaps, guest/account bookshelf progress and save after preview |
| `/plans` | Account-isolated saved snapshots, current progress, stale-source disclosure, re-preview and explicit deletion |
| `/shelf` | Local or account bookshelf; want/reading/read states; explicit local import |
| `/account` | Registration, login, logout and links to the account bookshelf and corrections |
| `/corrections` | Active reader's paginated proposals, field differences, evidence and review decisions |
| `/admin` | In-memory administrator token, JSON import, content-based idempotency, import history |
| `/admin/reviews` | In-memory administrator credential, filtered review queue, current/proposed differences, evidence snapshots and review decisions |

M3 preserves M2 accounts and server-persisted bookshelves. Corrections can edit six bibliographic fields: original title, author, series, year, introduction and search aliases. A separate administrator reviews the evidence before changes become public. Source permissions, Chinese edition verification and full-text availability cannot be changed by this workflow. The recommendation page continues to describe its bounded catalogue workflow accurately; it does not claim model-generated summaries or novel-text access.

Private correction reads and submissions use the existing active-account request scope. An account transition invalidates outstanding responses before rendering another account's data. Admin credential changes cancel old requests and clear queue/detail data. Requests have a 15-second deadline covering response-body consumption; an uncertain correction retry keeps its idempotency key for the same payload and owner. Credentials and proposal drafts are never written to browser persistent storage.

## M4 recommendation execution

The recommendation form defaults to `rerank`. Readers can select `baseline`, `bm25`,
`hybrid`, `rerank` or `agent`; the public API's omitted-strategy default remains
`baseline`. Account requests still send private read exclusions through Java, and
the existing account scope prevents an old response appearing after logout or an
account switch. The frontend imposes an 18-second whole-body deadline, allowing the
Java bridge's 15-second deadline to return its structured error first.

`/agent/v1/capabilities` reports service configuration. A configured model is described
as configured; successful live use is never inferred from it. Results show the
actual returned strategy, planner, catalogue/model call counts, candidate count,
ranking method and stop reason. Rule policy is labeled `条件规则规划器`.
Server-recorded actions appear under the retrieval-process disclosure, with status,
timing, catalogue revision and run ID. Legacy responses without execution data
explicitly say that the planner/model counts were not reported.

Per-candidate BM25, RRF and feature scores are disclosed as ranking signals. The UI
states that they are not confidence or fact-truth probabilities. The implementation
uses local lexical/entity/category retrieval and deterministic feature reranking;
it does not advertise vector search, a learned reranker or novel-text access.

## M5 reading routes and account plans

Route order is labeled as a publisher's series order, a publisher's collection
order, or an editorial arrangement. The UI does not turn a collection order into
a canonical story timeline. All route content and preview decisions come from
the Java API; the frontend neither drops unavailable steps nor invents a next book.

The reader chooses a target and optionally requires verified Chinese editions for
unread steps. Preview preserves all preceding steps. Any remaining edition gap
blocks saving; the complete list and each missing edition remain visible. The
existing bookshelf supplies guest progress, while authenticated preview sends no
completed IDs and delegates progress to the server. A step can be added directly
to the bookshelf with a want/reading/read state. Changing progress or conditions
invalidates the displayed preview and requires a fresh preview before saving.

Saving sends only the displayed route ID, target, condition and expected revision.
An identical existing plan is explicitly acknowledged instead of appearing as a
second plan. Saved pages show current account progress and the historical source
snapshot. Stale snapshots carry a warning and preserve target/condition in their
re-preview link. Delete requires a separate confirmation and preserves bookshelf
entries.

Private plan reads and mutations share the existing auth scope. Both completion
checks and render-time keys hide prior-account or prior-selection data, even
before effect cleanup runs. Responses have a 15-second complete-body deadline.
Only guest bookshelf state uses browser storage; saved plans, account progress,
CSRF values and account identifiers are not persisted there. Route and saved-plan
sections fit a 390px viewport; desktop uses the existing restrained archive palette,
typography and original CSS/SVG cover labels.

`tests/e2e/reading-plans.spec.ts` adds four real-service acceptance cases: target
prefix/source disclosure, mobile Chinese-edition blockers and guest read state,
account save/replay/progress/delete, and a delayed private response during logout
followed by a different account. Trace, screenshot and video are disabled for this
file. A real response is delayed only in the cancellation case; no mocked service
success is substituted. Test accounts and their retained records remain in the
dedicated acceptance database.

## M6 durable recommendation runs

Signed-in readers can explicitly select **后台执行并保留运行记录** on
`/recommend`; the existing synchronous default and guest behaviour remain available.
The account request goes to Java, which freezes effective read exclusions.
An uncertain create retry reuses its in-memory key for the same owner and request.
Stopping the browser's wait is clearly distinguished from cancelling an already
accepted server task.

`/runs` reads up to 20 records per page from the active account (100 retained runs
maximum). `/runs/[id]` reads committed events, then resumes a same-origin fetch SSE
subscription from the last received cursor. Each connection has a 25-second
client deadline, at most three automatic reconnects, a 1-second reconnect pause,
32 KiB per frame and 256 KiB per connection. Total recorded events are bounded at
40, strictly ordered and checked against the run. Split UTF-8, CRLF, LF, CR and
multiline JSON data are handled. Closing a subscription does not send a cancel
mutation. Revoked sessions, malformed events or exhausted reconnects have explicit
states and a manual reconnect action.

Progress is a list of actual committed events, without a simulated percentage.
A terminal event prompts a separate detail read of the persisted result. Empty
successful responses, clarification and model-provider warnings preserve their
original meaning. The Java task ID and Python execution ID remain distinct.
Historical cards retain the original returned work metadata, reasons, evidence
IDs and telemetry. Their work/source links open current catalogue data, as the UI
explicitly explains; these runs do not contain historical source-page copies.

Run reads, stream readers, mutations, confirmations and visible data are bound to
both the selected run and the current auth revision. Logout or an account change
aborts subscriptions and hides the previous account's data before delayed work
can render. No private history, result or credential is written to localStorage
or sessionStorage. Cancellation uses the server's winning terminal state; deletion
requires confirmation. A worker still releasing its claim can return `RUN_ACTIVE`,
which retains the record and asks the reader to retry after cleanup.

`tests/e2e/recommendation-runs.spec.ts` defines five real-service checks: guest gating
and synchronous default, account create/read exclusions/result replay, mobile empty
results, cancellation/completion race and deletion, and logout with a delayed
private response plus cross-account event/stream denial. Private browser traces,
screenshots and video are disabled. The final milestone report records whether
these checks were actually run; listing the tests is not an acceptance result.

## Interface verification

Check desktop (1440px) and phone (390px) widths. Main interactions include catalogue filtering, bookshelf/account transitions, recommendations, source selection and correction submission, private proposal inspection, review approval/rejection, and public history. Also inspect API unavailable, request timeout, empty results, expired login, invalid administrator credential and stale catalogue preconditions. UI fixtures may be used for isolated layout checks; the repository's end-to-end suite exercises the real services separately.
