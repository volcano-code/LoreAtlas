# M2 account and server bookshelf contract

M2 adds persistent accounts, revocable cookie sessions, a private server bookshelf,
an explicit visitor-shelf import, and account-aware recommendations. Catalogue and
guest recommendation contracts remain unchanged. No email service, password recovery,
third-party login or generative model is implied.

## Authentication

- `User`: `{id:string, username:string, displayName:string}`. User identity comes only
  from the validated session, never from a client-supplied user ID.
- `Session`: `{user:User|null, csrfToken:string|null, expiresAt:string|null}`.
- `GET /api/v1/auth/session` → 200 Session, including the anonymous state.
- `POST /api/v1/auth/register` with `{username,password,displayName?}` → 201 Session.
- `POST /api/v1/auth/login` with `{username,password}` → 200 Session.
- `POST /api/v1/auth/logout` → 204; revoke the current session and clear its cookie.

Usernames normalize to lowercase and match `[a-z0-9_]{3,32}`. Passwords are 12–128
characters and are never normalized, logged or persisted in plaintext. Display names
are 1–40 characters. Registration duplicates return 409; failed login returns a
generic 401. Authentication attempts are bounded and rate limited (429).

The server creates random opaque session tokens, persists only their hashes, and
uses an HttpOnly, SameSite=Lax, host-only cookie `loreatlas_session`, Path `/api/v1`.
Sessions have an absolute 7-day expiry, rotate on login, and can be revoked. Set
`LOREATLAS_COOKIE_SECURE=true` for an HTTPS deployment (false for loopback development).
All account responses are `Cache-Control: no-store`.

All account mutations require an Origin exactly matching a configured trusted origin
(`LOREATLAS_ALLOWED_ORIGINS`, default `http://localhost:3000,http://127.0.0.1:3000`).
Authenticated mutations additionally require `X-CSRF-Token` matching the session token
returned in Session. Authentication accepts JSON only. No permissive credentialed CORS.
The synchronizer CSRF value may be stored in the session row; the bearer cookie token
must be hashed. A copied CSRF value alone never authenticates a request.

## Private bookshelf

`ShelfItem`: `{work:Work,status:"want"|"reading"|"read",version:number,addedAt:string,updatedAt:string}`.

- `GET /api/v1/me/shelf` → `{items:ShelfItem[],total:number}`. Maximum 500 entries.
- `PUT /api/v1/me/shelf/{workId}` with `{status,expectedVersion}` → ShelfItem.
  Use expectedVersion=0 for creation and the current positive version for an update.
  A stale version returns 409 `VERSION_CONFLICT`; no blind overwrite.
- `DELETE /api/v1/me/shelf/{workId}?expectedVersion=N` → 204. Requires a positive
  current version; repeated deletion of an already absent record may return 204.
- `POST /api/v1/me/shelf/import` with `{items:[{workId,status}]}` →
  `{created:number,preserved:number,total:number}`. Existing server entries win.
  The operation is atomic, bounded to 500 distinct valid catalogue IDs, and repeatable
  without duplicate entries. Invalid IDs or insufficient capacity fail the whole import.

All queries, updates, deletes and version checks scope ownership on the server. Unknown
work IDs return 404, malformed inputs 400, unauthenticated access 401, origin/CSRF
violations 403, conflicts 409 and capacity violations 422. Reuse the standard error envelope.

## Account recommendations

`POST /api/v1/me/recommendations` accepts the existing recommendation fields plus
`excludeRead:boolean` (default true). Authentication, Origin and CSRF are required.
The Java service loads the current user's read IDs, combines them with explicit
exclusions, and calls a fixed configured Python service endpoint. It never forwards
the session cookie, credentials or account ID to Python. The response follows the
existing Recommendation schema. No browser-supplied account ID is accepted.

Use `LOREATLAS_AGENT_URL` (default `http://127.0.0.1:18081`) for the internal service
origin. Bound outbound time and payload size; provider failure must remain visible.
Python supports at most 500 explicit exclusion IDs and a bounded actual request body.

## Frontend behaviour

- Add `/account` with labelled username, password and optional display-name inputs,
  separate registration/login actions, and a logout action when authenticated.
- Authenticated shelves use server records and versions; guests keep the existing
  local-only shelf. Account data and credentials must not enter browser persistence.
- Import visitor records only after an explicit `导入本机书架` action. Keep the local
  copy and preserve existing server statuses; explain the result to the user.
- Do not turn failed server writes into guest writes. Cancel/ignore stale responses
  after logout or account switches. On 409, refresh state and explain the conflict.
- Notify other tabs after every settled authentication mutation even if its response
  was superseded locally. Auth requests have a 15-second client deadline and return
  to a retryable state when a response never completes.
- Recommendation requests use the account endpoint when logged in; guests keep the
  existing Python proxy route. The UI names the active bookshelf source.
- Preserve the current visual design and phone readability. Do not display transport,
  database or CSRF implementation details in ordinary product flows.

## Verification gates

Exercise H2 and real PostgreSQL migrations, account isolation, CSRF and origin checks,
session expiry/revocation, login failures, atomic import, optimistic concurrency,
restart persistence, guest compatibility and cross-browser account reuse. Browser
account tests disable traces/screenshots to avoid credential capture. Report only
executed checks; real LLM, Docker deployment and remote CI are separate gates.
