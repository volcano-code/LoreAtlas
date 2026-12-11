# Catalogue, accounts, review, reading plans and durable recommendation API

Java 21, Spring Boot 3.5.16, JDBC, Flyway. The production database is PostgreSQL.
The `local` profile explicitly selects a persistent H2 development database. It is
separate from PostgreSQL validation and must not be enabled for deployed services.

## Local development

M7 adds `/api/v1/health/live` and `/api/v1/health/ready`. Build metadata supplies the
real application version; run `mvn verify` before `spring-boot:run`. API readiness
checks application startup, bounded database access and the core schema without
depending on the Agent. The worker separately waits for one successful same-version
Agent `/ready` handshake per Java process before claiming queued work. Maintenance
mode is `LOREATLAS_RUN_WORKER_ENABLED=false`. See
[local deployment](../../docs/local-deployment.md) and
[backup restoration](../../docs/backup-restore.md); restoring a backup revokes old
sessions and interrupts both queued and running work instead of replaying it.

Install a maintained JDK 21 and Maven 3.9+. From `apps/api`:

```bash
mvn verify
mvn spring-boot:run -Dspring-boot.run.profiles=local
```

The service listens at `http://127.0.0.1:18080`. The default seed is
`../../data/catalogue.v1.json`; override `LOREATLAS_SEED_PATH` if running from another
directory. The bundle is bootstrap input for a completely empty catalogue only.
Startup holds the import lock while checking emptiness and initializing data, so
concurrent instances cannot initialize twice. Existing catalogues skip reading and
importing the bundle, preserving administrator corrections across restarts and
seed-version changes. Updating an existing catalogue requires an explicit authorized
import. Set `LOREATLAS_SEED_ENABLED=false` to disable even empty-catalogue seeding.

For PostgreSQL, set `DATABASE_URL` to a JDBC URL, `DATABASE_USER`, and
`DATABASE_PASSWORD`. Do not enable `local` or `test` in production.

## Administration

Administrative endpoints are disabled unless `LOREATLAS_ADMIN_TOKEN` contains at
least 32 characters. Supply it in `X-Admin-Token`. There is no default token.
Use same-origin Next.js proxying; the API does not enable wildcard CORS.

`POST /api/v1/admin/imports` accepts the dataset described in `../../docs/contract.md`.
Imports are limited to 2 MiB / 500 works. All references and permissions are
validated before changes. Source-linked bibliographic metadata only is accepted;
full-text, model-context and embedding flags must be false for milestone 1.

## M5 reading routes and saved plans

The contract is in `../../docs/reading-plan-contract.md`. Maven packages
`../../data/reading-routes.v1.json` as an immutable classpath resource; changing a
route definition requires rebuilding/redeploying the API. Route resources are
structurally checked at startup. Their work, theme and source references are
checked against the current database on every request. Routes with missing or
revoked references remain visible as unavailable; partial routes are not returned.
Updating a pre-existing catalogue still requires an explicit administrative import.

Public `GET /api/v1/reading-routes` and `GET /api/v1/reading-routes/{id}` expose
route scope, order basis, linked books and sources. `POST /api/v1/reading-plans/preview`
accepts guest completed IDs and returns the exact prefix through the selected
target. An unread work without a verified Chinese edition blocks a Chinese-only
plan without removing that step. A completed step can remain visible without
becoming the next recommendation.

Account endpoints live under `/api/v1/me/reading-plans`: POST `/preview`, POST
to save, GET to list, and GET/DELETE `/{id}`. Account progress always comes from
the server bookshelf; unknown JSON fields cannot override it. Every account
mutation checks the existing exact Origin and CSRF token. Plan ownership is
derived from the session and applied to every database lookup.

Flyway V4 stores immutable bibliographic snapshots, limited to 256 KiB per plan
and 20 plans per account. Saves acquire the catalogue lock followed by the account
row lock; imports, corrections and bookshelf writes cannot change the relevant
view while the expected revision and snapshot are computed. The unique key
`(account, route, target, Chinese condition, revision)` makes equivalent saves
idempotent. Read-only views use `REPEATABLE_READ` and batch references and current
read IDs once per list, rather than once per saved plan.

Reading a plan preserves its saved book/source metadata and recomputes only
progress from the current shelf. The `stale` flag compares the current route's
revision with the saved revision. That SHA-256 includes the route definition and
its referenced works, full entities and sources; unrelated catalogue changes do
not invalidate it. Deleting a current book leaves the historical plan snapshot
intact. Deleting an account cascades its plans.

Route order is publisher series numbering, publisher collection order or an
explicit editorial choice. It is not claimed to be a universal narrative
chronology or an externally executed model plan.

An explicit `Idempotency-Key` is replayed only for identical canonical content.
Without one, a SHA-256 content key is used. Imports serialize using a database row
lock and commit all catalogue changes and their completed job in one transaction.
Failure leaves no partial writes. This is a synchronous bounded import; a durable
asynchronous catalogue import and index outbox are later milestones. The M6
recommendation worker described below is a separate read-only execution queue.

## M6 durable recommendation runs

The exact HTTP and event shapes are in `../../docs/run-contract.md`. Seven account
operations under `/api/v1/me/recommendation-runs` create, list, retrieve, cancel,
delete, fetch event suffixes and subscribe to progress. Creating a run requires an
explicit `Idempotency-Key`. The canonical caller intent determines that key's
binding; current database shelf exclusions are captured once when the run is first
created. A later retry returns that run even if the shelf has changed.

Flyway V5 adds run rows, ordered event rows and a shared dispatch-lock row. A short
transaction acquires the dispatch lock before the account/run lock for admission,
claiming and recovery. There are at most two active runs and 100 retained runs per
account, twenty queued runs and two occupied execution claims across API instances.
Each instance has only two worker threads, with no unbounded task queue. Claiming
sets a 30-second execution deadline. Network operations never run inside a database
transaction or hold a JDBC connection while waiting for the Agent.

The internal transport is Python's `/v1/recommendations/stream` NDJSON endpoint.
Java validates byte bounds, duplicate JSON keys, exact frame shape, trace sequence,
the terminal response and agreement between streamed traces and the final trace.
Progress frames have an 8 KiB limit, a result frame 2 MiB, and the entire stream
3 MiB. The existing complete-response timeout, fixed origin and redirect prohibition
also apply. Query identity, explicit category/entity/Chinese/exclusion constraints,
and nonempty evidence IDs belonging to each returned work's source IDs are checked
before success is persisted. No cookie, account ID or CSRF token reaches Python.

Run state and its accepted/started/trace/terminal events commit atomically. A row
lock determines the single winner of a cancellation/completion race. Cancellation
does not reverse remote work already performed. Its occupied claim remains until
the client closes or the deadline expires, preventing rapid cancel/recreate cycles
from bypassing the execution limit. A terminal run whose worker is still releasing
its claim temporarily returns `409 RUN_ACTIVE` on deletion; retry shortly.

The worker starts after application readiness by default. Set
`LOREATLAS_RUN_WORKER_ENABLED=false` to serve history without dispatching work; the
test profile does this explicitly and drives claims in controlled tests. Queued
runs can be claimed after a restart. A running claim is never automatically retried:
after its deadline, recovery records `interrupted`. Graceful shutdown records
interruption for this instance's active claims when persistence is available. A
different instance's unexpired claim is left intact.

SSE connections deliver only committed events, support `after` / `Last-Event-ID`,
and close after terminal delivery or a 20-second subscription window. At most 16
subscriber tasks run per API instance. Sessions are checked again before every
event and heartbeat. A disconnected subscriber does not cancel a durable run.
History stores the returned recommendation metadata and execution trace; it does
not store source-page text or hidden model reasoning, and replay does not make a
new model call. A successful workflow may still report an empty result,
clarification, or a returned provider error in its existing stop reason.

`RecommendationRunIntegrationTest` exercises actual synthetic HTTP peers,
concurrent SQL transitions, owner isolation, request authentication, resource
limits, SSE replay/revocation, malformed streams and deadline cancellation.
`RecommendationRunMigrationTest` runs only against the dedicated PostgreSQL
database, upgrades an isolated populated V4 schema, and compares all old rows,
sessions, shelves, correction history and saved plans before using M6.

## Verification

`mvn verify` uses the explicit H2 PostgreSQL-compatibility test profile. Tests cover
category/language/entity filtering, aliases, SQL wildcard escaping, invalid inputs,
source evidence, admin permissions, duplicate/replayed/concurrent imports, atomic
validation failure, updates, forbidden source usages, malformed and oversized JSON.
An actual JDBC execution counter also verifies that a page of 100 fully hydrated
candidate works requires at most 10 application SQL statements; the implementation
currently uses eight. Entity aliases, relations, evidence and editions are batch
loaded for the page within the same read transaction.
Regression checks also cover partial imports that would invalidate older entity
relationships, preserving administrator corrections during startup, and concurrent
empty-catalogue initialization.

To run the same suite against PostgreSQL, provide `SPRING_DATASOURCE_URL`,
`SPRING_DATASOURCE_DRIVER_CLASS_NAME=org.postgresql.Driver`,
`SPRING_DATASOURCE_USERNAME`, and `SPRING_DATASOURCE_PASSWORD` in the environment.
Use a dedicated database named **`loreatlas_test`**: tests erase its catalogue,
account and session tables between cases. The test context rejects any other PostgreSQL database name
before migrations or test cleanup can run. Application/development data belongs
in a separate database such as `loreatlas`.

`GET /api/v1/health` reports the active profile. Request IDs are returned in an HTTP
header and error envelopes. Unexpected errors do not expose stack traces or input
payloads.

## M2 accounts and sessions

The additional contract is in `../../docs/account-contract.md`. Flyway V2 creates
accounts, hashed sessions, private bookshelf items and persistent authentication
rate buckets. V1 and the public catalogue endpoints retain their existing behaviour.

| Setting | Default | Purpose |
| --- | --- | --- |
| `LOREATLAS_ALLOWED_ORIGINS` | `http://localhost:3000,http://127.0.0.1:3000` | Exact browser origins for every account mutation; no paths, wildcards or reflected origins. |
| `LOREATLAS_COOKIE_SECURE` | `false` | Set `true` when serving the application over HTTPS. Local HTTP development uses false. |
| `LOREATLAS_AGENT_URL` | `http://127.0.0.1:18081` | Fixed internal HTTP(S) origin for Python recommendations. No browser-provided URL is accepted. |
| `LOREATLAS_AGENT_TIMEOUT_MS` | `15000` | Complete upstream-response deadline; allowed range 100–30000 ms. |

Register and login accept JSON with usernames normalized to lowercase. Passwords
retain whitespace and Unicode exactly and must contain 12–128 Unicode code points.
Password hashes use JDK PBKDF2-HMAC-SHA256 with 600,000 iterations, independently
generated 16-byte salts and a 32-byte derived key. Verification uses constant-time
byte comparison; nonexistent users still perform a dummy password derivation.
At most four derivations run concurrently within each API process. Hash format and
iteration count are encoded in the database value for an explicit future upgrade.

`loreatlas_session` contains a random 32-byte opaque token encoded without padding.
Only its SHA-256 hash is persisted. The cookie is host-only, HttpOnly, SameSite=Lax,
Path `/api/v1`, with a 7-day absolute expiry. Login revokes a supplied current
session before issuing a new token; other browser sessions can remain signed in.
Logout deletes the current session and expires the cookie. Expired and duplicate
cookie values cannot authenticate. Session state is read from PostgreSQL for each
request rather than stored in an in-process map. The synchronizer CSRF value is a
separate random token; possessing it without the bearer cookie grants no access.

All account writes check one exact configured `Origin`. Writes carrying a valid
session must also supply one matching `X-CSRF-Token`, including an authenticated
login or logout. No credentialed cross-origin CORS policy is enabled. Anonymous
login/register require Origin but have no existing CSRF token. Anonymous logout is
idempotent and clears a stale cookie. Session, account, bookshelf and error responses
are all `Cache-Control: no-store`. Client-supplied account IDs are not part of any
request model. Unknown fields, scalar coercions and fractional versions are rejected.

Authentication attempts are limited to **10 per normalized username per 15 minutes**
and **60 per actual transport IP per minute**, including successful attempts. A short
database row lock makes each limit atomic across instances. Counters are committed
in a separate transaction before password authentication, so failed-login rollbacks
cannot reset them. Expired buckets are removed under that lock. Browser-supplied
forwarded headers are not trusted. When Next.js or another reverse proxy is the
transport peer, its clients share the API's IP limit; production ingress should
add its own client-address rate limit and capacity controls for the expected load.
Auth bodies are limited to 8 KiB before JSON parsing, shelf imports to 128 KiB, other
account bodies to 64 KiB, and catalogue imports remain bounded to 2 MiB.

This milestone does not provide password recovery, email verification, OAuth,
account deletion or administrator account management.

## Bookshelf consistency and privacy

Every bookshelf operation obtains the account identity from its validated session.
Reads, writes, version comparisons and deletes include that account ID in SQL.
Writes lock the account row with `SELECT ... FOR UPDATE` using READ COMMITTED
transactions. This serializes capacity checks, item creation, status changes,
deletes and imports for that account across all API instances.

The `version` returned with each item is an **account-wide monotonically increasing
revision**, not a number that resets to 1 for every newly created item. Creation
requires `expectedVersion=0`; updates/deletes require the returned positive value.
Deletes also advance the account revision. Consequently, deleting and recreating
an item never makes a stale browser's old version valid again (the ABA problem).
Version conflicts return 409 and never overwrite the current state.

Imports accept at most 500 distinct IDs. All items and catalogue references are
validated before inserts. Existing account statuses, versions and timestamps are
preserved, and capacity is checked under the account lock. The whole import fails
if any work is unknown or the resulting shelf would exceed 500 entries. Repeating
the same import adds no duplicates. Empty imports are valid. Duplicate IDs inside
one request are rejected as malformed input.

A shelf read uses one repeatable-read snapshot, one shelf query and seven bounded
bulk catalogue hydration queries, plus the session lookup. It never calls the
catalogue once per book. Hydrated works retain their edition, source and reviewed
entity relationship fields. Catalogue updates preserve bookshelf foreign keys.

## Account recommendation boundary

`POST /api/v1/me/recommendations` reads the current account's `read` IDs from the
database when `excludeRead` is omitted or true. It deduplicates their union with
explicit exclusions and rejects a union larger than 500 with 422. Setting
`excludeRead=false` keeps only explicit exclusions. The database read completes
before making the network request.

Java forwards only the public Python recommendation fields. Account ID, session
cookie, CSRF token, password and browser authorization headers are never forwarded.
The upstream URL is fixed at startup, redirects are disabled, serialized requests
are limited to 64 KiB, and a streaming body subscriber cancels replies above 2 MiB.
The configured deadline covers the entire response body, including a server that
sends headers then stops sending data. Provider JSON must match the expected
response shape and cannot reintroduce excluded or duplicate work IDs. It must
also preserve explicit category and verified-Chinese requirements.

Provider errors remain visible as sanitized 502/503/504 error envelopes. There is
no fabricated success fallback and no forwarding of upstream error bodies.

## M2 verification coverage

`AccountIntegrationTest` runs against the same real JDBC/Hikari/Flyway stack as the
original catalogue suite. Its HTTP tests cover password salting and preservation,
hashed persistent sessions, exact origins, CSRF, revocation/rotation/expiry,
malformed and oversized bodies, durable failed-login counters, duplicate
registration, user isolation, optimistic updates, delete/recreate version safety,
atomic import preservation, simultaneous imports at capacity, guest compatibility,
and a 100-item SQL query budget. It also starts a local HTTP provider fixture to
verify account-derived exclusions, credential isolation, redirect rejection,
oversized chunked responses and a body stalled past the deadline. MockMvc request
printing is disabled in this account suite.

The same tests run against a dedicated PostgreSQL `loreatlas_test` database when
the datasource environment overrides above are present. Fresh service-object tests
prove database-backed session/shelf state and are distinct from a full application
restart. The M2 release also executed the real-process restart probe, browser flows
and real Java → Python → catalogue chain using `../../scripts/verify-stack.py`.
Execution results and their limits are recorded in `../../reports/verification-m2.md`.

Implementation references:

- [OWASP Password Storage Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html)
- [OWASP Session Management Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Session_Management_Cheat_Sheet.html)
- [OWASP CSRF Prevention Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Cross-Site_Request_Forgery_Prevention_Cheat_Sheet.html)

## M3 corrections, evidence and audit history

The [review contract](../../docs/review-contract.md) specifies the reader submission,
private proposal list, administrator review queue, public review context and public
history APIs. The [OpenAPI guide](../../docs/api-contracts.md) describes the committed
static API contracts and their validation; the Java service does not claim a runtime
Swagger endpoint.

Flyway V3 adds `correction_proposals` and `catalogue_changes`. A reader may propose
changes to `title`, `author`, `series`, `year`, `intro` and `aliases`, with one to five
distinct sources already linked to that work. Complete source records are snapshotted
with an original explanation and page/section locator. A source reference enables
human verification; it does not automatically establish that the proposed claim is true.
Edition verification, rights, categories, source records and full text are outside this
workflow's editable fields.

Submission requires a live account session, exact allowed Origin, CSRF token and an
owner-scoped Idempotency-Key. There may be at most 20 pending proposals per account.
Administrators use the same separately configured header credential as catalogue
imports; account login alone grants no review authority. Approval, catalogue mutation
and public change publication commit atomically under the import lock. Rejection
leaves the work unchanged. Final decisions are immutable, with identical retries
returning their recorded result.

The `baseRevision` SHA-256 fingerprint covers the hydrated work and all linked source
records. Changed catalogue or source data invalidates stale submissions and approvals
with 409. It is a content precondition, not an incrementing revision counter. Historical
source snapshots remain unchanged after subsequent administrative imports. Public
history omits account identity, private submission reasons and administrator notes.

Review lists are paginated with limit 1–50 and offset 0–10000, and accept only pending,
approved or rejected status filters. Submissions are capped at 32 KiB and review
decisions at 16 KiB, including bodies without a trustworthy Content-Length. Strict
review validation returns 422; M1/M2 validation retains its existing status codes.
JSON numbers and booleans cannot silently become strings.

`ReviewIntegrationTest` adds **18 integration tests**, bringing the complete JDBC
suite to **59 tests**. H2 and PostgreSQL both cover atomic rollback on a failed public
audit insert, concurrent identical and competing approvals, stale work/source
preconditions, ownership, CSRF, evidence snapshots, idempotence, field/type restrictions,
body limits, pending capacity, and immutable history after imports. Test cleanup also
clears proposals and change rows, and remains restricted to in-memory H2 or the dedicated
`loreatlas_test` PostgreSQL database.

## M4 atomic catalogue snapshots and strategy forwarding

`GET /api/v1/catalog/snapshot` is a public, no-store read of the complete current
catalogue: hydrated works, entities, sources, dataset version, total, `complete=true`
and a SHA-256 `revision`. All reads share one read-only `REPEATABLE_READ` transaction.
The revision hashes recursively key-sorted JSON without the revision field; child
lists have explicit SQL ordering. Source-only and entity-only edits change it even
when work import counts do not change. Import job IDs, timestamps and account data
are not part of the snapshot.

The complete response is limited to **500 works, 500 entities, 2000 sources and
4 MiB serialized UTF-8**, including the revision field. Crossing any limit returns
413 `SNAPSHOT_CAPACITY_EXCEEDED` before writing a response; the endpoint never
returns an incomplete corpus marked as complete. Existing source permission values
are returned unchanged.

The account recommendation bridge accepts `strategy` values `baseline`, `bm25`,
`hybrid`, `rerank` and `agent`; omission or JSON null defaults to `baseline`.
It forwards the strategy with public query fields and the bounded exclusion union.
Non-baseline replies must report matching mode and strategy, complete execution
metadata and bounded server traces. Model calls, tool calls, candidate counts and
trace timings cannot overflow integer bounds; ranking scores must be finite and
nonnegative. The bridge rejects invented vector usage and nonzero model calls from
fixed or rule planners. Legacy baseline replies without M4 telemetry remain valid.
The existing 2 MiB streaming response bound, fixed origin, redirect rejection and
15-second default whole-response deadline remain in force.

`SnapshotIntegrationTest` adds seven tests for complete content hashing, source and
entity invalidation, all row boundaries, the UTF-8 byte limit and a concurrent
transaction committing during hydration. The cross-table MVCC test runs against
production PostgreSQL and asserts the actual isolation level and read-only scope.
H2's REPEATABLE_READ semantics differ; that one test is explicitly skipped there.
The PostgreSQL gate must pass before claiming atomic snapshots. Four additional
account integration tests cover strategy forwarding, unsupported values, mismatched
mode/planner telemetry, overflowing counters and non-finite ranking scores.
