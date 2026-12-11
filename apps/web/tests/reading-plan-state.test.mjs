import test from "node:test";
import assert from "node:assert/strict";
import { RequestScope } from "../src/lib/account-state.ts";
import { completedShelfIds, planSelectionKey, isPlanStateCurrent, previewRequest, savePlanRequest, routePreviewHref, validatePlanPreview } from "../src/lib/reading-plan-state.ts";

const hash = "a".repeat(64);
const entries = [
  { id: "third", status: "want", privateField: "never-send" },
  { id: "second", status: "read" }, { id: "first", status: "read" }, { id: "first", status: "read" },
];
const source = { id: "publisher-one", title: "Publisher metadata", url: "https://example.org/books", checkedAt: "2026-10-22" };
const work = id => ({ id, title: id, category: "40k", verifiedChinese: false, sourceIds: [source.id] });
const plan = () => ({
  routeId: "series-one", routeTitle: "合成路线", category: "40k", orderBasis: "publisher_collection", orderExplanation: "合成书目顺序",
  revision: hash, targetWorkId: "third", chineseOnly: false, status: "ready",
  steps: ["first", "second", "third"].map((id, index) => ({ position: index + 1, work: work(id), reason: "合成说明", evidenceIds: [source.id], state: index === 0 ? "next" : "pending" })),
  sources: [source], nextWorkId: "first", completedCount: 0, totalSteps: 3, blockers: [], warnings: [],
});

test("guest preview sends only distinct completed catalogue IDs with no stored work or credential fields", () => {
  const before = JSON.stringify(entries);
  const request = previewRequest({ routeId: "route", targetWorkId: "second", chineseOnly: true, account: false, csrfToken: "must-not-send", guestEntries: entries });
  assert.equal(request.url, "/api/v1/reading-plans/preview");
  assert.deepEqual(request.body, { routeId: "route", targetWorkId: "second", chineseOnly: true, completedWorkIds: ["first", "second"] });
  assert.deepEqual(request.headers, { "Content-Type": "application/json" });
  assert.equal(JSON.stringify(entries), before);
});

test("account preview delegates read state to the server and requires the current CSRF token", () => {
  const input = { routeId: "route", targetWorkId: "second", chineseOnly: false, account: true, csrfToken: "in-memory-test-value", guestEntries: entries };
  const request = previewRequest(input);
  assert.equal(request.url, "/api/v1/me/reading-plans/preview");
  assert.deepEqual(request.body, { routeId: "route", targetWorkId: "second", chineseOnly: false });
  assert.equal(request.headers["X-CSRF-Token"], input.csrfToken);
  assert.equal("completedWorkIds" in request.body, false);
  assert.equal(JSON.stringify(request.body).includes(input.csrfToken), false);
  assert.throws(() => previewRequest({ ...input, csrfToken: null }), /登录状态/);
});

test("save uses the displayed target, condition and revision without private progress or replacement evidence", () => {
  const preview = plan();
  preview.steps[0].state = "read";
  preview.steps[1].state = "next";
  preview.completedCount = 1;
  preview.nextWorkId = "second";
  const request = savePlanRequest(preview, "test-only-token");
  assert.deepEqual(request.body, { routeId: "series-one", targetWorkId: "third", chineseOnly: false, expectedRevision: hash });
  assert.equal(JSON.stringify(request.body).includes("publisher-one"), false);
  assert.equal("steps" in request.body, false);
  assert.equal("completedWorkIds" in request.body, false);
  assert.throws(() => savePlanRequest({ ...preview, status: "blocked" }, "test-only-token"), /版本缺口/);
  assert.throws(() => savePlanRequest({ ...preview, revision: "stale-or-invalid" }, "test-only-token"), /重新预览/);
  assert.throws(() => savePlanRequest(preview, null), /登录后/);
});

test("changing target, language or completed shelf state invalidates the old preview key", () => {
  const selection = { routeId: "route", targetWorkId: "third", chineseOnly: false, completedIds: ["second", "first"] };
  const original = planSelectionKey(selection);
  assert.equal(original, planSelectionKey({ ...selection, completedIds: ["first", "second", "first"] }));
  assert.notEqual(original, planSelectionKey({ ...selection, targetWorkId: "second" }));
  assert.notEqual(original, planSelectionKey({ ...selection, chineseOnly: true }));
  assert.notEqual(original, planSelectionKey({ ...selection, completedIds: ["first"] }));
  assert.deepEqual(completedShelfIds(entries), ["first", "second"]);
});

test("a delayed private plan cannot become visible after logout, account switch or a new selection", async () => {
  const scope = new RequestScope();
  const old = { key: "reader-a-selection", ticket: scope.capture(), data: "private saved plan" };
  assert.equal(isPlanStateCurrent(old, old.key, scope), true);
  assert.equal(isPlanStateCurrent(old, "new-target", scope), false);
  let release;
  const delayed = new Promise(resolve => { release = resolve; });
  const received = delayed.then(value => isPlanStateCurrent(value, old.key, scope) ? value.data : null);
  scope.invalidate();
  scope.invalidate();
  assert.equal(isPlanStateCurrent(old, old.key, scope), false);
  release(old);
  assert.equal(await received, null);
  assert.equal(isPlanStateCurrent({ key: "reader-b-selection", ticket: scope.capture() }, "reader-b-selection", scope), true);
});

test("valid progress retains earlier read steps and accepts honest blocked and completed routes", () => {
  assert.equal(validatePlanPreview(plan()).totalSteps, 3);
  const blocked = plan();
  blocked.chineseOnly = true; blocked.status = "blocked"; blocked.nextWorkId = null;
  blocked.steps[0].state = "read"; blocked.completedCount = 1;
  for (const step of blocked.steps.slice(1)) step.state = "unavailable_zh";
  blocked.blockers = ["second", "third"].map(workId => ({ workId, code: "CHINESE_EDITION_UNVERIFIED", message: "Unverified" }));
  assert.equal(validatePlanPreview(blocked).steps.length, 3);
  const completed = plan();
  completed.steps.forEach(step => { step.state = "read"; });
  completed.status = "completed"; completed.completedCount = 3; completed.nextWorkId = null;
  assert.equal(validatePlanPreview(completed).completedCount, 3);
});

test("contradictory progress, missing evidence and silently ignored Chinese gaps cannot enable saving", () => {
  const mutations = [
    value => { value.completedCount = 2; },
    value => { value.nextWorkId = "third"; },
    value => { value.steps[1].state = "next"; },
    value => { value.targetWorkId = "second"; },
    value => { value.steps[0].evidenceIds = ["missing-source"]; },
    value => { value.steps[0].work.category = "aos"; },
    value => { value.steps[1].work.id = "first"; },
    value => { value.totalSteps = 2; },
    value => { value.status = "completed"; },
    value => { value.chineseOnly = true; },
  ];
  for (const mutate of mutations) { const value = plan(); mutate(value); assert.throws(() => validatePlanPreview(value), /无法核对/); }
});

test("re-preview links preserve the saved target and Chinese requirement with safe URL encoding", () => {
  const link = routePreviewHref({ routeId: "series / one", targetWorkId: "second & third", chineseOnly: true });
  const parsed = new URL(link, "https://example.org");
  assert.equal(parsed.pathname, "/routes/series%20%2F%20one");
  assert.equal(parsed.searchParams.get("target"), "second & third");
  assert.equal(parsed.searchParams.get("chineseOnly"), "true");
  assert.equal(new URL(routePreviewHref({ routeId: "route", targetWorkId: "third", chineseOnly: false }), "https://example.org").searchParams.has("chineseOnly"), false);
});
