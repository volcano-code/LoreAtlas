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

[Glossary publication and matching](glossary.md) uses immutable releases and scoped personal choices. The [model capability probes](model-planner.md) run only from an explicit server command. Browser readiness never invokes a provider.

[Personal translation](translation.md) requires explicit local translation rights on a hosted document, an authenticated owner and confirmation of a current quote. The separate [loopback translator](private-translation.md) only accepts trusted worker calls. The public Agent and web proxy expose no translation service path. [Bilingual review](translation-review.md) uses versioned alignments, private revisions and scoped exports. A personal machine rendering never changes the catalogue or edition verification record.

## Catalogue HTTP API

- `GET /api/v1/health`: `{status:"ok", profile:string}`.
- `GET /api/v1/catalog/stats`: `{totalWorks:number, categoryCounts:Record<string,number>, verifiedChineseEditions:number, readableWorks:number, reviewedRelations:number, datasetVersion:string}`.
- `GET /api/v1/works?q=&category=&entity=&chineseOnly=false&limit=20&offset=0`: `{items:Work[],total:number,limit:number,offset:number}`. q max 200 chars; limit 1..100; invalid categories return 400. All filters combine with AND. Keyword/alias/related entity search, deterministic order. User input must be SQL parameterized and SQL LIKE wildcards escaped.
- `GET /api/v1/works/{id}`: Work plus `sources:Source[]`. Missing returns 404.
- `GET /api/v1/documents/{id}/chapters/{n}` serves one permitted chapter or PDF page. `GET /api/v1/documents/{id}/permit` rechecks access without text. `DELETE /api/v1/me/documents/{id}` blocks the owned revision and returns a replayable cleanup receipt.
- `GET /api/v1/works/{id}/access` returns visible document revision summaries. Anonymous callers see public grants only. Empty lists are valid for existing works. See [reader-contract.md](reader-contract.md).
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

## 本机阅读与兼容基线

[本机阅读器](local-reader.md)在浏览器内处理读者选择的文件。临时阅读不写进度。读者明确选择本机续读后，只在本机保存文件摘要、当前位置与书签。仅本机模式不上传文件、文件名、指纹或位置。登录后可另行选择云端位置同步，需明确启用。阅读操作不改变来源权限、正式译本认证、`siteReadable` 或账户书架。[阅读合同](reader-contract.md)规定 TXT 与 EPUB 修订、字素定位、PDF 原页定位、旧页码迁移和用途授权。另见[私有书库与授权原件](document-import.md)，上传需使用单独的入口和明确授权。

[交接基线](fixtures/plan-baseline.json)取自 `3f049dc4834844cca607fc61c1867043dfa223f7`。在 `scripts/plan_baseline.py` 中调用 `baseline(sha)` 可离线读取该提交的操作、迁移摘要、数据规模、稳定 ID 和默认能力。未知 SHA 会被拒绝。云同步、外部模型和站内全文默认关闭，清单记录交接时的默认值，不反映运行环境或授权现状。

| 范围 | 兼容检查 |
| --- | --- |
| Java 44 项、Agent 5 项 | 保留 HTTP 方法、路径、操作 ID、已有输入及响应状态。清单中 `inputs` 的布尔值表示是否必填。另核对 14 个 JSON 请求体的嵌套字段及必填约束，允许新增操作、可选参数和响应状态。检查不覆盖每种字段类型和取值范围。 |
| Flyway V1–V5 | 按文件名和 SHA-256 核对 SQL，统一 CRLF 与 LF。保留已发布的版本，从 V6 追加。 |
| v1 目录 | 保留 38 部作品、35 个来源、24 个实体、19 个版本和 7 条路线的原 ID。四宇宙数量、63 条关系与 4 个已核实中文版本为下限。可追加元数据。作品 `siteReadable=false`，来源只允许 `metadata`。 |

在仓库根目录执行 `python3 -m unittest discover -s scripts -p 'test_plan_baseline.py' -v`。CI 的 `operations` 自动发现这些用例，`workflow` 通过 `scripts/check-contracts.py` 检查导出文件、接口与元数据正反例。本机装好锁定的 Agent 依赖后可执行 `npm run test:contract`。更新 OpenAPI 快照不会重写交接基线。以上离线检查不连接数据库，也不能代替真实 HTTP 响应与升级测试。

部署默认使用 PostgreSQL。Java 集成测试只用 `test` 配置的内存 H2 或隔离的 PostgreSQL `loreatlas_test`，会清空测试表。空库迁移和升级验证在专用测试环境中运行 `(cd apps/api && mvn -B verify)`。全栈检查另用独立的 PostgreSQL `loreatlas_e2e`，拒绝附带查询参数的地址和继承的 Spring/JVM 覆盖项。请勿指向日常库或生产库。

## Ownership

- Backend agent: `apps/api/**` (including tests and Maven/toolchain setup notes).
- Frontend agent: `apps/web/**` (including package lock and frontend tests).
- Data agent: `data/**` and `docs/data-sources.md`.
- Root: `apps/agent/**`, root packaging, scripts, CI, integration and release notes.
