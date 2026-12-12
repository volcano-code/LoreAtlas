# M3 correction and review contract

Version: 0.3.0. This extends `contract.md` and `account-contract.md`.

## Scope and invariants

An authenticated reader proposes a correction. A separately configured administrator reviews the proposed changes and the cited source pages. Approval changes the catalogue and records an immutable change event in one database transaction. Rejection records a decision without changing the catalogue. Source IDs are evidence pointers, not automatic proof that a claim is true.

Editable fields are **title, author, series, year, intro, aliases** only. Full text, permissions, category, Chinese edition verification, relationships, and source records cannot be changed through this workflow. An introduction remains an original, bibliographic description. New sources and editions continue to use the existing validated administrative import.

`baseRevision` is a SHA-256 content fingerprint over the current hydrated work and all of its linked source records, computed in a stable order. Submission and approval compare it against current data under the same database lock used by imports. A source-only edit invalidates the fingerprint. Identical content restored later has the same fingerprint. This is a content precondition, not a monotonically increasing sequence.

## Types

- `EditableValues`: `{ title: string, author: string, series: string|null, year: integer|null, intro: string, aliases: string[] }`.
- `Changes`: a nonempty partial `EditableValues`. Only genuinely changed values are retained. No coercion or unknown keys. `title` and `author`: 1–300 characters; `series`: null or at most 300; `year`: null or 1900–2100; `intro`: 1–1200; `aliases`: at most 50 distinct nonblank strings of at most 300 characters.
- `EvidenceInput`: `{ sourceId: string, locator: string, note: string }`. One to five distinct sources already linked to this work. `locator` is a 1–300 character page/section locator, and `note` is a 1–1000 character original explanation. No URL fetching or copied novel text.
- `Evidence`: `{ source: Source, locator: string, note: string }`. The complete existing source record is snapshotted at submission and retained after later source edits.
- `ReviewContext`: `{ workId: string, baseRevision: string, values: EditableValues, sources: Source[] }`.
- `Correction`: `{ id: UUID, workId: string, workTitle: string, baseRevision: string, previousValues: Changes, changes: Changes, reason: string, evidence: Evidence[], status: "pending"|"approved"|"rejected", reviewNote: string|null, createdAt: datetime, reviewedAt: datetime|null }`. No account ID or username is exposed.
- `CorrectionPage`: `{ items: Correction[], total: integer, limit: integer, offset: integer }`.
- `PublicChange`: `{ id: UUID, workId: string, previousValues: Changes, changes: Changes, evidence: Evidence[], reviewedAt: datetime }`. Submission reasons, review notes and user identity are private; approved evidence notes and locators are public. History describes the state at approval, even if a later administrative import changes the work again.

All datetimes are RFC 3339 timestamps. All responses use `Cache-Control: no-store`. Error envelopes follow M1/M2.

## Public API

- `GET /api/v1/works/{id}/review-context` → `ReviewContext`; unknown work: 404.
- `GET /api/v1/works/{id}/history?limit=20&offset=0` → `{ items: PublicChange[], total, limit, offset }`; approved changes only; unknown work: 404.

## Reader API

- `POST /api/v1/me/corrections`, JSON `{ workId, baseRevision, changes, reason, evidence: EvidenceInput[] }` → 201 `Correction`. Requires the existing session cookie, exact allowed `Origin`, `X-CSRF-Token`, and `Idempotency-Key` (1–128 characters matching `[A-Za-z0-9._:-]+`). `reason`: 1–2000 characters. Replaying the same key and payload for the same owner returns the same proposal; changed payload returns 409 `IDEMPOTENCY_CONFLICT`. The first response and replay both use 201. Validation and creation are atomic. At most 20 pending proposals per account; excess is 409 `CORRECTION_LIMIT`.
- `GET /api/v1/me/corrections?status=...&limit=20&offset=0` → `CorrectionPage`, current owner's records only.
- `GET /api/v1/me/corrections/{id}` → `Correction`; missing or another owner's record: 404.

Private reads require a live session. Submit body limit: 32 KiB. Fingerprint mismatch at submit or approval: 409 `CORRECTION_STALE`. Invalid fields, references, no-op proposals or bounds: 422 `VALIDATION_ERROR`.

## Administrator API

Uses the existing `X-Admin-Token` credential and disabled-by-default behavior. Account login alone grants no review authority.

- `GET /api/v1/admin/corrections?status=...&limit=20&offset=0` → `CorrectionPage`.
- `GET /api/v1/admin/corrections/{id}` → `{ correction: Correction, current: ReviewContext, stale: boolean }`.
- `POST /api/v1/admin/corrections/{id}/review`, JSON `{ decision: "approve"|"reject", note: string }` → 200 `Correction`. `note`: 1–2000 characters; body limit 16 KiB. Only a pending proposal can transition. An identical retry of the same final decision and note returns the recorded result. A different decision/note after closure returns 409 `CORRECTION_REVIEWED`. A stale proposal can be rejected but cannot be approved.

Approval, catalogue update and public change record commit or roll back together. Concurrent reviews and imports share one database serialization boundary. No credentials are stored in proposal or audit rows.

Lists accept omitted status or one of pending/approved/rejected. Limits are 1–50; offset 0–10000. Stable order is createdAt DESC, id DESC (history reviewedAt DESC, id DESC). Unknown status and invalid pagination return 422.

## UI routes

- `/works/{id}` adds a correction link and paginated public history.
- `/works/{id}/correct` shows the current field values, evidence choices and submission form. Guests receive a login link; submitted requests can be retried without accidental duplicates.
- `/corrections` shows only the active user's proposals with status filtering and pagination.
- `/admin/reviews` keeps the admin credential in component memory, shows a paginated queue, current/proposed differences, source snapshots and decision controls. Existing `/admin` remains the import entry point.

Private requests must be bounded by the existing frontend request deadline and active account request scope. Switching accounts or logging out clears private proposal data; failed/time-out requests leave retryable controls rather than a permanent loading state.
