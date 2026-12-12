# M4 retrieval and bounded planning contract

Version 0.4.0. Extends the M1–M3 contracts; older recommendation requests remain valid.

## Data and rights boundary

The current sources allow factual metadata processing; embedding, llmContext and fullText remain false. M4 performs local lexical scoring of existing bibliographic fields and structured entity relations. It does not vectorize source text, fetch source pages, copy novel text or change source permissions. No dense/vector or neural reranker is claimed.

The optional model planner sees only the user's query, permitted action names and aggregate execution observations. It never receives retrieved titles, introductions, source records, evidence, account identifiers or cookies. It chooses bounded registered actions; it cannot edit hard constraints, provide URLs, write data or supply book recommendations. Final candidates and reasons are independently constructed and verified from the catalogue.

## Atomic catalogue snapshot (Java)

`GET /api/v1/catalog/snapshot` returns:

`{ revision: string, datasetVersion: string, complete: true, total: integer, works: Work[], entities: Entity[], sources: Source[] }`.

`revision` is a stable SHA-256 over the complete returned catalogue data, excluding the revision field itself. Work uses the hydrated read representation (including relation names). A work, entity or source-only change alters the revision; unchanged reads retain it. Reads use one REPEATABLE_READ transaction. The endpoint is metadata-only and public, with no-store and request ID.

This release bounds the snapshot to 500 works, 500 entities, 2000 sources and 4 MiB serialized data. Oversize returns `413 SNAPSHOT_CAPACITY_EXCEEDED`, never a silently truncated snapshot. Python bounds the actual HTTP bytes too. Every new retrieval run fetches a fresh snapshot; no stale persistent search index is introduced.

## Recommendation request

Existing `query, category, entityId, chineseOnly, excludeWorkIds, limit` retain their meaning. Add optional `strategy` with values:

- `baseline` (default): preserved M1–M3 fixed workflow.
- `bm25`: lexical metadata ranking only.
- `hybrid`: reciprocal-rank fusion of lexical and verified entity/category retrieval.
- `rerank`: hybrid candidates followed by deterministic feature reranking.
- `agent`: bounded conditional planning using those same tools, with a rule policy by default and an optional configured model planner.

Account requests support the same strategy and existing `excludeRead`. Java injects server read exclusions before forwarding, retains fixed-origin/size/time bounds and validates allowed response modes, returned strategy, planner telemetry and item constraints. All previous account security remains.

## Recommendation response

Existing response fields remain. `mode` is `catalogue_workflow` for baseline, `hybrid_retrieval` for bm25/hybrid/rerank, and `adaptive_catalogue` for agent. Add:

- `strategy`: the requested strategy.
- `execution`: `{ planner: "fixed"|"policy"|"llm", modelCalls: integer, retrievals: string[], stopReason: "completed"|"no_match"|"clarification"|"budget"|"provider_error", corpusRevision: string|null, candidateCount: integer, vectorUsed: false, reranker: "none"|"feature" }`.
- `trace`: array of `{ sequence: integer, action: string, status: "completed"|"skipped"|"blocked", detail: string, elapsedMs: integer }`. Trace details are concise server-owned explanations/counts, never hidden reasoning or raw provider output. No credentials.
- Each item may add `retrieval`: `{ channels: string[], bm25Score: number, rrfScore: number, featureScore: number }`. Scores are finite and nonnegative; they are ranking signals, not confidence probabilities.

The fixed baseline also supplies truthful default telemetry. At most 8 catalogue HTTP tool calls and 3 model calls per run; per-run overall deadline remains 12 seconds by default. Model retries count toward the budget. A missing planner configuration returns `planner=policy`; a configured planner failure returns an explicit provider error/warning and cannot silently claim a successful model run. No source-dependent generation is performed.

## Retrieval implementation interface (Python)

`retrieval.py` exports:

- `validate_snapshot(snapshot: dict) -> None`, fail with CatalogueUnavailable for malformed, duplicate, incomplete, oversized or dangling data; metadata permission must be true for referenced sources, and false metadata sources cannot contribute.
- `retrieve(snapshot: dict, query: str, constraints: dict, strategy: str) -> list[dict]` for bm25/hybrid/rerank; returns bounded item dictionaries `{work, reason, evidenceIds, retrieval}`, ranked and filtered, maximum 100 candidates before the caller's requested 1–5 cutoff.

Constraints have category, entityId, chineseOnly, excludeWorkIds, limit, spoilerPolicy as in the existing parser. Use existing entity/category ambiguity and negation checks before retrieval. Explicit entity and category conditions remain mandatory. A contentful unsupported query cannot become an unrestricted category recommendation; category-only browse requests can use the category channel. Recognized entity requests may rely on verified entity evidence even when lexical tokens differ.

Lexical input uses title, Chinese title, aliases, author, series, bibliographic intro and associated entity display names/aliases. Normalize Unicode; support Chinese and Latin tokenization without a model dependency. Never evaluate a query as code. BM25 uses documented fixed k1/b; RRF uses documented fixed rank constant and deterministic tie-breaking. Feature reranking prioritizes exact title/alias, supported entity role and lexical match. It is not a learned/neural reranker. Empty results and evidence filtering remain explicit.

After the recorded first held-out failure, a conservative query-support rule was added: when no entity has been resolved, every non-stopword content token must occur somewhere in the metadata vocabulary of the hard-filtered corpus. Otherwise retrieval returns empty; unknown tokens are never silently discarded. This is a limited metadata vocabulary policy, not semantic recognition. Parameters and frozen qrels remain unchanged; subsequent held-out executions are explicitly exposed regression reruns.

Snapshot validation and scoring run outside the event loop, at most two actual CPU tasks per workflow instance. Request cancellation does not free a still-running worker slot. CPU threads finish naturally; the request stops waiting at the overall deadline. Per-call projected counters retain exact query term frequencies and full document lengths while reusing shared entity tokenization. No cross-request index/cache is used.

## Planner protocol and capability API (Python)

`GET /v1/capabilities` returns `{ version: string, defaultStrategy: "baseline", strategies: string[], planner: "policy"|"llm", llmConfigured: boolean, denseRetrieval: false, reranker: "feature", metadataOnly: true, maxToolCalls: 8, maxModelCalls: 3 }`.

Optional configured model uses an OpenAI-compatible chat-completions tool-calling endpoint at a fixed administrator-configured origin. It may choose only `search_bm25`, `search_hybrid`, `rerank`, `finish`, `clarify`; arguments are an empty JSON object. No query rewriting or arbitrary tool arguments. Unknown tools, malformed output, duplicate/repeated actions and illegal order are rejected or terminate within the fixed budget. Trace exposes action/status/counts only. Configuration is disabled by default; secrets stay in server environment. Health indicates the configured planner state without claiming a successful live call.

Rule policy starts lexical retrieval, expands via hybrid retrieval when it cannot fill the requested list, applies feature reranking when useful, and finishes. Different observed results yield different paths. It is labeled a conditional rule policy, not a model-driven autonomous agent.

## Evaluation and UI

Keep a frozen, versioned query/qrel file with explicit annotation status `provisional_not_independent_human_gold`. Every relevance label points to existing source IDs and explains its bibliographic scope; no invented facts or claims of independent human review. Separate development and held-out cases, and report results per split. Refuse performance/promotion claims until independent review is recorded.

The runner executes baseline, bm25, hybrid, rerank and agent-policy over the same snapshot and constraints. Record nDCG@k, Recall@k, MRR, hard-constraint violations, empty/clarification behavior, tool/model counts and wall time with dataset/query/code hashes. Include paired per-query results. Time and scores from a 30-work provisional fixture do not establish real-world quality or scalability. A separate live HTTP smoke verifies that the runtime path works with PostgreSQL and current metadata.

Recommendation UI adds strategy choice, actual planner/execution trace, candidate evidence/scores, and capability limitations. Default UI strategy is rerank; API default stays baseline. Existing account/private request scope and total request deadline apply. No raw provider content, credentials or fake live-model labels appear.
