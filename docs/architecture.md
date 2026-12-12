# Architecture and decisions through M6 / v0.6.0

The business API owns catalogue mutations. The Python service consumes only fixed,
read-only catalogue endpoints. Browser requests use Next.js same-origin proxies.
All four catalogue filters are combined with AND. Chinese-edition verification is
derived from a verified edition and supporting source references, not a Chinese title.
The current seed contains 38 works, 35 sources, 24 entities, 63 relations and 19
edition records. Four works have verified Chinese editions; zero works provide
full text. Seven versioned reading routes contain 19 steps across the four settings.
The field-level source review and its limitations are documented in
[data-sources.md](data-sources.md).

## Storage

PostgreSQL is the deployment database. H2 is an explicitly selected development/test
profile; both run the same portable Flyway schema. Works, editions, aliases,
entities, relationships and source references have separate tables and constraints.
Candidate pages use batched relation hydration to keep database round trips bounded.
M2 adds accounts, hashed-token sessions, private bookshelf entries and shared
authentication rate counters through Flyway V2. The V1 catalogue schema is retained.
M3 adds reader correction proposals and a separate public change table through V3.
Sources referenced by proposals are stored as JSON metadata snapshots, including
permissions, checked date and URL, plus the reader's locator and explanation.
M5 adds `reading_plans` through V4 without replacing the existing account, session,
bookshelf or correction tables and their records. A plan belongs to an account and stores an
immutable JSON snapshot of its route explanation, selected prefix, works and
sources. Its work and route identifiers deliberately have no foreign keys into
the mutable catalogue: deleting or correcting a catalogue row must not erase the
saved bibliographic record. Account deletion still cascades to the owner's plans.

## Import semantics

M1 imports are bounded synchronous transactions, at most 500 works / 2 MiB.
All data is validated before mutation. A database row lock serializes imports across
instances. Identical idempotency keys replay only identical content. The successful
job and catalogue changes commit together. This is not an async job queue.
Partial imports preserve omitted works; included records are replaced as complete
records. Updates cannot break referenced entity/category or edition ownership rules.
Automatic seeding initializes an empty catalogue under the same database lock;
startup never updates an existing catalogue. Operators explicitly import later revisions.
An M4-to-M5 upgrade therefore applies Flyway V4 but does not automatically replace
the 30-work catalogue with the 38-work bundle. Before importing the new bundle at
`/admin`, operators compare it with approved local corrections and merge any
changes that should be retained: included records are complete replacements.
Missing dependencies make the newly packaged routes `available=false` until the
catalogue is explicitly reconciled.

## Recommendation semantics

The preserved baseline graph executes parse → entity resolution → catalogue query →
verification/ranking. M4 adds fixed BM25, hybrid and feature-reranked retrieval plus
an actual conditional LangGraph loop. The default adaptive planner is a declared
rule policy; an explicitly configured compatible model may select registered actions.
It receives only the user query and aggregate observations, never catalogue content.
The model cannot rewrite constraints, select work IDs, provide tool arguments or URLs.
All strategies have a total deadline and a per-run read-only tool budget.
Aliases are scoped by category. Recognized Chinese-edition and quantity constraints
are hard filters. Unsupported exclusion requests return clarification. Candidate
IDs, source references, edition status and entity relations are checked before output.
The server never accepts arbitrary URLs, SQL, tool names or a user identity from a model.
For authenticated requests, Java obtains the account exclusively from the session,
reads its `read` shelf entries and unions those IDs with explicit exclusions. Python
receives only the bounded recommendation request, never a cookie, password or account
identifier. The 500-entry shelf limit is reflected in the Python exclusion limit.

New strategies read one bounded complete snapshot in a PostgreSQL REPEATABLE_READ
transaction. Its canonical SHA-256 changes for work, entity or source-only changes.
Each request loads a fresh snapshot and uses that same revision for every local
retrieval action. There is no persistent stale index or partial pagination disguised
as a complete search corpus. The 500-work / 500-entity / 2000-source / 4 MiB cap fails
explicitly. H2 does not offer the tested PostgreSQL cross-table MVCC guarantee.

Retrieval combines metadata BM25 with verified entity/category channels through RRF.
Fixed features reorder candidates; no dense embeddings or learned reranker exist.
Without a resolved entity, every meaningful query token must occur in the filtered
metadata vocabulary; unknown tokens cause an empty result instead of being dropped.
This conservative boundary sacrifices unsupported paraphrases and is not semantic
understanding. Final output rechecks the complete snapshot identity, hard filters,
evidence and duplicate work IDs independently of scoring.

Snapshot validation and scoring execute off the HTTP event loop. Each workflow
instance permits at most two actual CPU tasks; cancellation abandons waiting but
retains the worker slot until work finishes. A canceled caller cannot accumulate
unbounded background jobs. Thread work is not force-killed. Query-projected counters
and once-per-call entity tokenization bound repeated metadata processing without
changing BM25 term frequencies, document lengths or scores. See retrieval-design.md.

## Account bookshelf consistency

Writes lock the account row. That transaction checks item ownership, expected version
and remaining capacity before committing the mutation. An account-wide monotonically
increasing revision provides item versions; deleting and recreating an item cannot
reuse an old version. Imports validate the complete batch and insert only missing
entries. Existing server statuses win and all additions commit together.

Reads hydrate catalogue metadata in batches. The browser keeps account data in
memory and submits versioned writes. An account scope is invalidated synchronously
at the start of authentication transitions, so a late response cannot repopulate
another account's UI. Guest records keep their original local-storage format and
are imported only by an explicit action.

## Reading route resolution

`data/reading-routes.v1.json` is a deployment-owned, read-only classpath resource.
Maven packages it into the API; a definition change requires rebuilding the API.
At startup, the loader rejects malformed definitions, duplicate JSON keys,
duplicate route IDs or repeated works within a route, oversized resources and invalid enum values. The
current limits are 20 routes, 2–12 steps per route and 256 KiB of route-file bytes.
There is no browser route editor or automatic dependency-graph generation.

Definitions distinguish `publisher_series`, `publisher_collection` and
`editorial` ordering. These mean explicit series numbering, a publisher's listed
collection order, and a disclosed editorial suggestion. None asserts a universal
fictional chronology. The Fantasy first-collection route explicitly omits
`Trollslayer`; two selected novels do not imply a complete collection.

Each request resolves the definition against the current database. Works must
exist in the route's category, each step's evidence must remain linked to its
work, route themes must be valid, and every referenced source must allow metadata.
The offline data validator also requires step evidence to be disclosed in the
route's source list. A broken reference leaves a route visible as unavailable in
the list; detail and preview fail with `409 ROUTE_UNAVAILABLE`. Resolution never
silently drops an invalid step.

Read-only operations use PostgreSQL `REPEATABLE_READ`. List operations collect
the required work, entity and source IDs, then hydrate them in batches. The
revision is SHA-256 over canonical route content and its full referenced works,
expanded entities and source metadata. Unrelated catalogue edits do not change
it. A source-only or related-entity edit does. Restoring identical content restores
the same revision; it is a content fingerprint, not a monotonically increasing
version number. Route dependencies and serialized plan responses have an explicit
256 KiB ceiling; exceeding it produces an unavailable route or a capacity error,
not truncated evidence.

## Plan preview and progress

Preview first validates the complete route, then selects the exact prefix ending
at the chosen target. An omitted target means the route's last work. A target
outside the route is invalid. The revision remains bound to the complete route,
including steps after the selected target, so a later dependency change still
requires a fresh preview. Sources describe the resolved route, while progress
counts only the selected prefix.

Guest preview accepts at most 500 completed work IDs. Duplicates are removed;
unrelated IDs do not affect progress. Account preview accepts no client-owned
completed list and obtains `read` entries from the authenticated account's shelf.
All selected steps remain visible, including completed and unavailable ones.

```mermaid
flowchart TD
    A["Validated target prefix"] --> B["Apply current read IDs"]
    B --> C{"Unread Chinese edition gap?"}
    C -->|Yes| D["Blocked; keep every step"]
    C -->|No| E{"All selected works read?"}
    E -->|Yes| F["Completed; no next work"]
    E -->|No| G["Ready; first unread is next"]
```

The gap branch applies only when `chineseOnly=true`. A completed work does not
become a blocker merely because its Chinese edition is unverified. A blocked
plan has `nextWorkId=null`; the application does not hide the gap and return a
misleading shorter route. Marking a previously completed, unverified work unread
can therefore block a previously saved Chinese-only plan when its progress is read.

## Saved-plan consistency

Saving requires the `expectedRevision` returned by a preview. The service uses a
`READ_COMMITTED` write transaction and locks the catalogue serialization row
before the account row. Imports/corrections share the first lock, and bookshelf
writes share the second. It recomputes route bindings and current progress while
both are stable, rejects stale previews and blocked Chinese-only plans, then
checks for an existing equivalent save before enforcing the 20-plan account limit.

The unique tuple `(account_id, route_id, target_work_id, chinese_only,
route_revision)` makes equivalent saves return the same plan with `created=false`.
The lock makes concurrent final-slot saves respect the capacity, and the database
constraint backs up deduplication. This intentionally serializes catalogue-bound
saves with catalogue edits; it favors a clear consistency boundary over maximum
write throughput. A save uses the current server shelf even if it changed since
preview, so replay cannot bypass a new Chinese-edition blocker.

Reading a saved plan uses its historical metadata, recomputes progress from the
current shelf, and compares its revision with the current resolved route. A
changed or unavailable route sets `stale=true` without rewriting stored content.
The user can re-preview current information and explicitly save a new plan.
Plan content has no update endpoint; deletion is owner-scoped and leaves the
bookshelf intact. All private reads and deletes bind the owner from the session;
another account's ID returns 404.

The UI exposes `/routes`, `/routes/[id]` and `/plans`. Requests carry an account
scope ticket and a key derived from the target, Chinese condition and read IDs.
Changing the selection or starting an account transition hides stale state and
cancels outstanding work; late responses cannot populate a different account.
Private plan state stays in memory. Guest preview reuses the existing local
bookshelf instead of creating a second persistent plan store. The HTTP fields,
errors and security requirements are defined in
[reading-plan-contract.md](reading-plan-contract.md).

## Durable execution and progress

M6 adds a database-backed recommendation queue, append-only per-run progress,
immutable terminal results and owner-scoped history. Java freezes the initial
server bookshelf exclusions and binds idempotency to normalized caller input.
Python streams real completed LangGraph nodes as NDJSON; Java verifies frames
and atomically persists state and events before sending SSE. Browser disconnect
stops the subscription, not the run. Terminal transitions are serialized.

Claims have a 30-second deadline and globally bounded admission. Queued work can
be claimed after a restart; expired running work becomes interrupted without
automatically replaying possible provider calls. Cancellation keeps an occupied
claim until HTTP cleanup or expiry. The implementation and limits, including
source-snapshot and privacy boundaries, are explained in [run-design.md](run-design.md)
and specified in [run-contract.md](run-contract.md).

## Access and operation

M2 supports username/password accounts and revocable, expiring database sessions.
State-changing account requests require an exact configured Origin; authenticated
ones also require the session's synchronizer token. Password derivation, request
size, concurrent hashing and authentication attempts have explicit bounds.
Administrative access remains separate and is disabled without a strong configured
token. M3 uses the same administrator authority for import and review; personal
reviewer roles and per-person administrator attribution remain future work.
Private data is not sent to trace providers. Credentials are not written to
localStorage/sessionStorage, reports or source archives. Authentication continues
to use the protected HttpOnly session cookie with its existing expiry policy.

## Review consistency and contracts

Submission and review share the import serialization lock. Submission compares a
canonical fingerprint of the hydrated work and its linked source records, validates
the six permitted fields, snapshots evidence and atomically applies the owner's
pending limit and idempotency constraint. Approval checks the fingerprint again and
commits the work update, final decision and public audit event together. A conflicting
or stale approval rolls back; rejection never changes the catalogue. This intentionally
small editorial write path trades maximum write throughput for a clear consistency
boundary. It does not block ordinary catalogue reads.

Public history has an explicit projection that excludes account identifiers, private
reasons and review notes. Its snapshots describe an approved change at that time;
later imports may update current catalogue data. There is no public API for editing
history, but this is not a cryptographic or database-administrator-proof audit log.

OpenAPI exports cover all 41 Java and 4 Python business operations. The Java contract
is explicit and reviewed against the controller route inventory; the Python contract
is exported from the installed FastAPI application. CI checks specification validity,
snapshot freshness, Java route coverage and real HTTP responses. These checks complement
database invariant tests and do not prove recommendation quality.

## Evaluation provenance

The live M5 catalogue and the M4 regression corpus are separate inputs. M4's
original 30-work bytes are preserved in `evaluation/fixtures/catalogue.m4.json`;
its 34 queries and provisional qrels remain in `evaluation/queries.v1.json`.
The evaluator checks the frozen hashes before running the real five-strategy
workflows against a fixed HTTP fixture. M6 output uses a new report path. The
first failed evaluation and subsequent held-out exposure record remain intact;
re-execution is disclosed regression evidence, not a new blind evaluation.

M5's offline review tooling prepares an immutable corpus and the complete
explicit-hard-filter candidate set for each query. Hash ordering avoids showing
strategy rank or score, and templates leave outcome, grades and rationale blank.
Both reviews must cover every candidate exactly once. Positive labels require
source references belonging to the work. A third reviewer must adjudicate
disagreements without changing already-agreed judgments. Frozen judgments bind
the corpus, round and reviews; scoring verifies those artifacts and logs an
attempt before a ranker observes any query, including failed attempts. Output
paths are new files rather than overwrites of earlier results.

`evaluation/intake.m5.json` currently contains eight developer-draft development
queries. There are no completed real independent reviews or new blind-test
results. Identity, independence and completed-review fields are self-attestations;
software cannot establish those facts. Even a mechanically complete freeze keeps
`promotionGate=blocked_pending_external_audit` and `blindHoldoutVerified=false`.
Synthetic workflow tests are evidence about the tool, not human relevance labels.

No provider key is configured for this milestone, and external model calls are
zero. The stack harness explicitly disables model planning and requires a
`not_configured` canary; it does not substitute that check for a live provider
canary. The actual completed checks, skips and failures belong in the M6
verification report, rather than being inferred from the existence of tests.

## Deliberate next steps

- Generated API clients and individual administrator roles.
- Rights-reviewed evidence, dense embeddings and a measured learned reranker.
- Durable indexing/outbox when an independently maintained search index is introduced.
- Production capacity and retention studies for the M6 durable execution queue.
- Broader source-backed reading dependencies and spoiler-aware evidence beyond
  the seven curated bibliographic routes.
- Independent human review and a new unseen benchmark. M4's provisional frozen set
  records its first failure and subsequent exposure; regression scores cannot be
  represented as independent generalization evidence.
