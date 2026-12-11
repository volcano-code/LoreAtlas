import test from "node:test";
import assert from "node:assert/strict";
import {
  RequestScope, validateSession, accountShelfEntries, guestImportItems,
  shelfConflictMessage, recommendationRequest,
} from "../src/lib/account-state.ts";
import { toShelfEntry } from "../src/lib/shelf-store.ts";

const work = {
  id: "horus-rising", title: "Horus Rising", chineseTitle: "荷鲁斯崛起",
  chineseTitleStatus: "official", category: "30k", author: "Dan Abnett",
};
const session = {
  user: { id: "reader-a", username: "reader_a", displayName: "读者 A" },
  csrfToken: "test-only-memory-value", expiresAt: "2030-01-01T00:00:00Z",
};
const serverItem = {
  work, status: "read", version: 9,
  addedAt: "2026-01-01T00:00:00Z", updatedAt: "2026-01-02T00:00:00Z",
};

test("in-flight account results are rejected immediately on logout and a later account switch", async () => {
  const scope = new RequestScope();
  const capturedA = scope.capture();
  let release;
  const response = new Promise(resolve => { release = resolve; });
  const accepted = [];
  const task = response.then(value => {
    if (scope.isCurrent(capturedA)) accepted.push(value);
  });
  // Invalidate before a React render or abort callback is able to run.
  scope.invalidate();
  const anonymous = scope.capture();
  scope.invalidate();
  const capturedB = scope.capture();
  release("private shelf from A");
  await task;
  assert.deepEqual(accepted, []);
  assert.equal(scope.isCurrent(capturedA), false);
  assert.equal(scope.isCurrent(anonymous), false);
  assert.equal(scope.isCurrent(capturedB), true);
});

test("malformed authenticated sessions cannot silently become visitor sessions", () => {
  assert.equal(validateSession(session), session);
  assert.deepEqual(validateSession({ user: null, csrfToken: null, expiresAt: null }), { user: null, csrfToken: null, expiresAt: null });
  for (const input of [null, {}, { ...session, csrfToken: null }, { ...session, expiresAt: "not-a-date" }, { ...session, user: null }]) {
    assert.throws(() => validateSession(input), /登录状态/);
  }
});

test("account snapshots retain server versions and dates without copying unrelated private fields", () => {
  const [entry] = accountShelfEntries([{ ...serverItem, csrfToken: "must-not-copy", work: { ...work, accountId: "must-not-copy" } }]);
  assert.equal(entry.status, "read");
  assert.equal(entry.version, 9);
  assert.equal(entry.addedAt, serverItem.addedAt);
  assert.equal(entry.updatedAt, serverItem.updatedAt);
  assert.equal("csrfToken" in entry, false);
  assert.equal("accountId" in entry, false);
  assert.throws(() => accountShelfEntries([{ ...serverItem, version: 0 }]), /无法读取/);
  assert.throws(() => accountShelfEntries([serverItem, serverItem]), /无法读取/);
});

test("explicit guest import sends only deduplicated IDs and states and leaves the local copy intact", () => {
  const first = { ...toShelfEntry(work, "reading"), unrelated: "not-for-server" };
  const second = { ...first, status: "read" };
  const entries = [first, second];
  const before = JSON.stringify(entries);
  assert.deepEqual(guestImportItems(entries), [{ workId: "horus-rising", status: "reading" }]);
  assert.equal(JSON.stringify(entries), before);
});

test("version conflicts distinguish refreshed state from a failed refresh", () => {
  assert.match(shelfConflictMessage(true), /已刷新当前书架/);
  assert.match(shelfConflictMessage(true), /确认最新状态后再操作/);
  assert.match(shelfConflictMessage(false), /刷新失败/);
  assert.doesNotMatch(shelfConflictMessage(false), /已刷新当前书架/);
});

test("account recommendation delegates read exclusions to the server and keeps credentials out of its body", () => {
  const base = {
    query: "  荷鲁斯  ", category: "30k", entityId: "horus", chineseOnly: false,
    limit: 3, excludeRead: true, account: true, csrfToken: session.csrfToken,
    guestEntries: [toShelfEntry(work, "read")],
  };
  const request = recommendationRequest(base);
  assert.equal(request.url, "/api/v1/me/recommendations");
  assert.equal(request.headers["X-CSRF-Token"], session.csrfToken);
  assert.equal(request.body.excludeRead, true);
  assert.deepEqual(request.body.excludeWorkIds, []);
  assert.equal(request.body.query, "荷鲁斯");
  assert.equal(JSON.stringify(request.body).includes(session.csrfToken), false);
  assert.equal("userId" in request.body, false);
  assert.equal("strategy" in request.body, false);
  assert.throws(() => recommendationRequest({ ...base, csrfToken: null }), /登录状态/);
  assert.equal(recommendationRequest({ ...base, excludeRead: false }).body.excludeRead, false);
  const guest = recommendationRequest({ ...base, account: false, csrfToken: null });
  assert.equal(guest.url, "/agent/v1/recommendations");
  assert.deepEqual(guest.body.excludeWorkIds, [work.id]);
  assert.equal("X-CSRF-Token" in guest.headers, false);
  assert.equal("excludeRead" in guest.body, false);
  assert.deepEqual(recommendationRequest({ ...base, account: false, excludeRead: false }).body.excludeWorkIds, []);
  for (const strategy of ["baseline", "bm25", "hybrid", "rerank", "agent"]) {
    for (const account of [true, false]) {
      const selected = recommendationRequest({ ...base, account, strategy });
      assert.equal(selected.body.strategy, strategy);
      assert.equal("csrfToken" in selected.body, false);
      assert.equal("guestEntries" in selected.body, false);
    }
  }
});
