# M2 account design and operational boundaries

This describes the implemented account boundary, not an independent security audit.
The public contract is [account-contract.md](account-contract.md). Measured verification
results belong in [verification-m2.md](../reports/verification-m2.md).

## Passwords and authentication work

Passwords are never normalized. The service accepts 12–128 Unicode code points and
derives a 256-bit value using JDK `PBKDF2WithHmacSHA256`, 600,000 iterations and a fresh
16-byte random salt. The stored string includes algorithm, work factor, salt and
derived value. Verification uses `MessageDigest.isEqual`; a nonexistent username
still runs the derivation against a dummy hash. This does not make all endpoint
timing indistinguishable, and registration necessarily reports duplicate usernames.

PBKDF2 is used here because the JDK provides it without an additional native password
library. The iteration count follows the SHA-256 guidance in the
[OWASP Password Storage Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html).
This choice does not claim a FIPS-certified runtime. Hash format versioning permits a
future migration; the current verifier deliberately accepts only the implemented format.

At most four password derivations run concurrently per API instance. Shared database
counters enforce at most 10 attempts per normalized username per 15 minutes and 60
per transport address per minute. Counters commit independently of the later login
transaction, so an authentication exception cannot roll them back. A short database
lock makes counter updates atomic across API instances. This serializes a small part
of authentication and has not been load-tested as a high-throughput design.

The transport address is the directly connected peer. Forwarded client IP headers are
not trusted. With the current Next.js proxy, requests can share a peer address and
therefore a limit. A public deployment must deliberately configure its trusted proxy
boundary and traffic policy rather than trusting arbitrary `X-Forwarded-For` values.

## Session lifecycle

The bearer token contains 32 random bytes, encoded with base64url. Only its SHA-256
digest is stored. Database lookup checks an absolute expiry seven days after issue;
logout deletes the session row. A successful authentication rotates the current
browser session. Other browser sessions for the same account remain valid.

The `loreatlas_session` cookie is host-only, HttpOnly, SameSite=Lax and scoped to
`/api/v1`. `LOREATLAS_COOKIE_SECURE` controls Secure: false is for loopback HTTP;
an HTTPS deployment should set true. Response and fetch caching are disabled for
account data. The frontend stores neither passwords, bearer tokens nor account
bookshelves in localStorage/sessionStorage.

These decisions follow the token entropy and cookie guidance in the
[OWASP Session Management Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Session_Management_Cheat_Sheet.html).
HttpOnly prevents JavaScript from directly reading the cookie; it does not make
same-origin script injection harmless. The current UI relies on React's escaping
and does not render user-submitted HTML.

## Cross-site request boundary

Every account mutation checks one exact `Origin` against `LOREATLAS_ALLOWED_ORIGINS`.
Do not include paths or a trailing slash. The default contains the two loopback
origins used during development. Authentication payloads must be JSON.

Authenticated mutations also require `X-CSRF-Token`, compared with a random value
stored in the session row. The browser obtains it from `/api/v1/auth/session` and
holds it only in memory. A synchronizer token is separate from the bearer cookie;
knowing it alone does not grant a session. SameSite is additional protection, not
the only check. See the
[OWASP CSRF Prevention Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Cross-Site_Request_Forgery_Prevention_Cheat_Sheet.html).

## Ownership and concurrent edits

No private endpoint accepts an account ID from the browser. Java resolves ownership
from the session and scopes every bookshelf query and mutation to that account.
The primary key is `(account_id, work_id)`; work IDs must exist in the catalogue.

All writes lock the account row before checking capacity and version. Each successful
mutation advances an account-wide revision. A stale version returns `409` instead
of overwriting another page's change. The revision also prevents an old write from
matching a newly recreated item after deletion. Bulk import is one transaction,
keeps existing server statuses, and rejects invalid or over-capacity batches in full.

The UI invalidates the old request scope as soon as a login/logout transition starts,
then aborts or ignores late reads/writes. A failed server write cannot fall back to
local storage. Conflicts trigger a refresh and require a fresh user action. Other
same-origin tabs are notified that authentication changed without broadcasting tokens.
The notification also runs when a focus refresh supersedes the mutation response.
Authentication reads and writes have a 15-second client deadline, including response
body reading. A stalled request releases the busy state and offers an explicit retry.

## Recommendation boundary

Java reads the authenticated user's current `read` IDs before recommendation. It
merges them with explicit exclusions, enforcing the same 500-ID maximum as Python.
Only public query fields cross the internal request boundary. The configured service
origin is fixed; clients cannot supply upstream URLs, credentials or a different user.
The proxy limits time and response size and surfaces upstream failure.

This does not add an LLM, embeddings, adaptive tools or novel text permissions.
All existing source rights flags remain unchanged. The workflow's existing hard
constraints and evidence checks still apply after the account exclusions.

## Test evidence and limits

H2 tests are complemented by the same suite on a dedicated real PostgreSQL database.
Browser tests disable traces, screenshots and videos for account actions; random
test credentials stay in memory. A separate real-process restart probe verifies
that the session and reading status survive a Java restart. The verification runner
only accepts `loreatlas_e2e` and never deletes tables.

No independent penetration test, production load result, email verification, password
recovery or session-management screen is included. Docker execution, remote CI and
public HTTPS deployment are separate execution gates and must be reported separately.
