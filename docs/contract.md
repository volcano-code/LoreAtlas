# Milestone 1 API and dataset contract

This document retains the catalogue and guest-workflow baseline. M2 account,
server-bookshelf and account-recommendation behaviour is defined in
[account-contract.md](account-contract.md); its account behaviour supersedes the
M1 local-only bookshelf statement below.

M3 correction, review and public history behaviour is defined in
[review-contract.md](review-contract.md). Machine-readable specifications and their
verification workflow are described in [api-contracts.md](api-contracts.md).

M4 atomic snapshots, additional retrieval strategies, conditional planning,
capability reporting and execution telemetry are defined in
[retrieval-contract.md](retrieval-contract.md). The recommendation section below
is the preserved baseline; M4 adds an optional strategy while retaining that default.

M5 reading routes and account plans are defined in [reading-plan-contract.md](reading-plan-contract.md).
M6 durable recommendation runs, NDJSON progress and SSE replay are defined in
[run-contract.md](run-contract.md).
M7 service readiness, startup admission and maintenance deployment are defined in
[local-deployment.md](local-deployment.md); backup restoration has separate semantics
from a process restart, defined in [backup-restore.md](backup-restore.md).
The [bibliographic graph](graph-contract.md) projects source-checked work and
entity relations from a single M4 catalogue snapshot.

Local ports: business API 18080; recommendation service 18081; web 3000.
Category IDs: `fantasy`, `aos`, `30k`, `40k`. Source and work IDs are stable lowercase slugs.

## Catalogue HTTP API

- `GET /api/v1/health`: `{status:"ok", profile:string}`.
- `GET /api/v1/catalog/stats`: `{totalWorks:number, categoryCounts:Record<string,number>, verifiedChineseEditions:number, readableWorks:number, reviewedRelations:number, datasetVersion:string}`.
- `GET /api/v1/works?q=&category=&entity=&chineseOnly=false&limit=20&offset=0`: `{items:Work[],total:number,limit:number,offset:number}`. q max 200 chars; limit 1..100; invalid categories return 400. All filters combine with AND. Keyword/alias/related entity search, deterministic order. User input must be SQL parameterized and SQL LIKE wildcards escaped.
- `GET /api/v1/works/{id}`: Work plus `sources:Source[]`. Missing returns 404.
- `GET /api/v1/entities?q=&category=`: `{items:Entity[]}`.
- `GET /api/v1/graph?entity=horus-lupercal&category=30k&depth=2&limit=20` returns a read-only `BibliographicGraph` with the snapshot revision, nodes, edges, cited sources, counts, limits and a truncation flag. The entity ID is required. Omit the category to include all root categories. Depth 1 returns the root and its works, depth 2 (default) adds their other entities. The work limit is 1–40 (default 20). See [graph-contract.md](graph-contract.md) for namespaced IDs, evidence and error semantics.
- `GET /api/v1/sources`: `{items:Source[]}`.
- `POST /api/v1/admin/imports`: JSON Dataset; requires configured `X-Admin-Token`, optionally `Idempotency-Key`. No configured admin token means writes disabled. Respond `{jobId,status,created,updated,unchanged,datasetVersion}`; same key/body replays; same key/different body 409. All-or-nothing validation before DB writes. Unknown references, duplicate IDs, invalid enums or non-https source URLs fail. Only source-linked, metadata-only content is accepted in M1; siteReadable must be false, fullText/embedding/llmContext false.
- `GET /api/v1/admin/imports`: protected; `{items:ImportJob[]}`.
- Errors: `{error:{code:string,message:string},requestId:string}`; no secrets or stack traces.

## Dataset

`{schemaVersion:1,datasetVersion:string,sources:Source[],entities:Entity[],works:Work[]}`

Source: `{id,title,url,sourceType:"publisher"|"official"|"authorized_retailer",checkedAt:"YYYY-MM-DD",permissions:{metadata:true,embedding:false,llmContext:false,fullText:false},notes:string}`.

Entity: `{id,name,englishName,type:"character"|"faction",aliases:string[],categories:string[]}`.

Work: `{id,title,chineseTitle:string|null,chineseTitleStatus:"official"|"working"|"none",category,author,series:string|null,sequence:number|null,kind:"novel"|"novella"|"anthology"|"omnibus",year:number|null,intro:string,introStatus:"bibliographic",aliases:string[],verifiedChinese:boolean,siteReadable:false,sourceIds:string[],entities:Relation[],editions:Edition[]}`.

Relation: `{entityId,role:"protagonist"|"major_support"|"setting",evidenceIds:string[],reviewStatus:"source_checked"}`. API may also enrich with entity `name`, `englishName`, `type` for rendering.

Edition: `{id,language:"en"|"zh-CN",title,publisher:string|null,translator:string|null,isbn:string|null,verification:"verified"|"unverified",sourceIds:string[],access:"external"|"unavailable",url:string|null}`.

`verifiedChinese` is true iff at least one zh-CN verified edition with source references exists. Working Chinese labels do not count. All collection items must be kind omnibus/anthology, never silently count as an independent novel. Initial data focuses on standalone works to avoid collection overcount.

## Recommendation API (Python)

- `GET /health`: service status and provider mode.
- `POST /v1/recommendations`: `{query:string,category?:string,entityId?:string,chineseOnly?:boolean,excludeWorkIds?:string[],limit?:number}`. Returns `{runId,mode:"catalogue_workflow",query,constraints,items:[{work:Work,reason:string,evidenceIds:string[]}],steps:[{name,status}],warnings:string[],elapsedMs:number}`. At most 5 results, 8 outbound calls, deadlines, no fabricated books or external model usage. Exact hard filters are preserved. Empty/unknown cases produce honest result, not unrelated fallback.
- Optional later streaming is separate; M1 UI must not claim a generative model was called.

## Web proxy

Browser calls `/api/v1/*` via Next rewrite to `CATALOGUE_API_URL` (default http://127.0.0.1:18080). Browser calls `/agent/v1/*` via rewrite to `AGENT_API_URL` (default http://127.0.0.1:18081/v1/*).
`/api/v1` and `/agent` are same-origin. Admin token held in component memory only. Bookshelf in M1 is explicitly local-device storage, not a server account. No silent mocked catalogue if API is unavailable.

## Local text reader

The [TXT reader](local-reader.md) opens a user-selected file in the browser at
`/reader`. File data never enters the catalogue, account, recommendation service,
or an upload API. With explicit opt-in, the browser records only a content digest
and page indices. Local reading leaves all source permissions, edition status,
`siteReadable` and account shelf state unchanged.

## Ownership

- Backend agent: `apps/api/**` (including tests and Maven/toolchain setup notes).
- Frontend agent: `apps/web/**` (including package lock and frontend tests).
- Data agent: `data/**` and `docs/data-sources.md`.
- Root: `apps/agent/**`, root packaging, scripts, CI, integration and release notes.
