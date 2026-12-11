import test from "node:test";
import assert from "node:assert/strict";
import { buildCorrectionInput, editableDraft, submissionIdentity, displayValue, reviewDate } from "../src/lib/review-state.ts";

const context = {
  workId: "fixture-work", baseRevision: "a".repeat(64),
  values: { title: "Fixture title", author: "Fixture author", series: "Fixture series", year: 2000, intro: "Original bibliographic fixture.", aliases: ["fixture"] },
  sources: [{ id: "fixture-source" }],
};
const evidence = [{ sourceId: "fixture-source", locator: "Bibliography", note: "This is a synthetic test explanation." }];
const changed = { ...editableDraft(context.values), author: "Revised fixture author" };

test("correction sends only changed editable fields and never copies catalogue rights or account identity", () => {
  const payload = buildCorrectionInput({ ...context, siteReadable: true, accountId: "private" }, { ...changed, fullText: true, chineseTitleStatus: "official" }, "  Synthetic test reason.  ", evidence);
  assert.deepEqual(payload.changes, { author: "Revised fixture author" });
  assert.deepEqual(Object.keys(payload).sort(), ["workId", "baseRevision", "changes", "reason", "evidence"].sort());
  assert.equal(payload.reason, "Synthetic test reason.");
  assert.equal(JSON.stringify(payload).includes("private"), false);
  assert.equal(JSON.stringify(payload).includes("fullText"), false);
});

test("clearing optional fields produces JSON null and an empty alias list rather than strings or omitted edits", () => {
  const payload = buildCorrectionInput(context, { ...editableDraft(context.values), year: "", series: "  ", aliases: "" }, "Clear unverified fixture data.", evidence);
  assert.deepEqual(payload.changes, { series: null, year: null, aliases: [] });
  assert.deepEqual(JSON.parse(JSON.stringify(payload)).changes, payload.changes);
});

test("publication years reject decimal, exponential and out-of-range input without numeric coercion", () => {
  for (const year of ["2001.5", "2e3", "1899", "2101", "NaN", "0000", "+2000"]) {
    assert.throws(() => buildCorrectionInput(context, { ...changed, year }, "Fixture reason.", evidence), /出版年份/);
  }
  assert.equal(buildCorrectionInput(context, { ...changed, year: " 2001 " }, "Fixture reason.", evidence).changes.year, 2001);
});

test("no-op and blank required fields are rejected before generating an idempotency key", () => {
  assert.throws(() => buildCorrectionInput(context, editableDraft(context.values), "Fixture reason.", evidence), /至少修改/);
  for (const field of ["title", "author", "intro"]) assert.throws(() => buildCorrectionInput(context, { ...changed, [field]: "  " }, "Fixture reason.", evidence));
  assert.throws(() => buildCorrectionInput(context, changed, "  ", evidence), /纠错说明/);
});

test("alias limits and whitespace-normalized duplicates cannot silently change search data", () => {
  for (const aliases of ["alias\n alias ", "a".repeat(301), Array.from({ length: 51 }, (_, index) => `alias-${index}`).join("\n")]) {
    assert.throws(() => buildCorrectionInput(context, { ...changed, aliases }, "Fixture reason.", evidence), /检索别名/);
  }
  assert.deepEqual(buildCorrectionInput(context, { ...changed, aliases: "first\r\n second \n\n" }, "Fixture reason.", evidence).changes.aliases, ["first", "second"]);
});

test("evidence must cite current linked sources and include both locator and original explanation", () => {
  for (const invalid of [[], [evidence[0], evidence[0]], [{ ...evidence[0], sourceId: "unknown" }], [{ ...evidence[0], note: " " }], [{ ...evidence[0], locator: "" }]]) {
    assert.throws(() => buildCorrectionInput(context, changed, "Fixture reason.", invalid));
  }
  const payload = buildCorrectionInput(context, changed, "Fixture reason.", [{ ...evidence[0], locator: "  Bibliography  ", note: "  Original explanation.  ", unrelated: "ignore" }]);
  assert.deepEqual(payload.evidence, [{ sourceId: "fixture-source", locator: "Bibliography", note: "Original explanation." }]);
});

test("uncertain submission retries retain their key, while payload or owner changes allocate a fresh key", () => {
  let count = 0;
  const generate = () => `key-${++count}`;
  const original = submissionIdentity(null, "reader-a", "body-a", generate);
  assert.equal(submissionIdentity(original, "reader-a", "body-a", generate), original);
  assert.equal(count, 1);
  assert.notEqual(submissionIdentity(original, "reader-a", "body-b", generate).key, original.key);
  assert.notEqual(submissionIdentity(original, "reader-b", "body-a", generate).key, original.key);
  assert.equal(count, 3);
});

test("review display preserves explicit clearing and uses Beijing time across UTC date boundaries", () => {
  assert.equal(displayValue(null), "未收录");
  assert.equal(displayValue([]), "无");
  assert.equal(displayValue(["first", "second"]), "first、second");
  assert.match(reviewDate("2026-10-21T20:30:00Z"), /2026\/10\/22 04:30/);
});
