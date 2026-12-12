import test from "node:test";
import assert from "node:assert/strict";
import { parsePosition, toggleBookmark } from "../src/lib/reader-position.ts";

test("invalid or out-of-date positions cannot index past a book", () => {
  for (const raw of [null, "null", "{", "x".repeat(150000), '{"page":1.2,"bookmarks":[]}',
    '{"page":3,"bookmarks":[]}', '{"page":-1,"bookmarks":[]}', '{"page":0,"bookmarks":"0"}']) {
    assert.deepEqual(parsePosition(raw, 3), { page: 0, bookmarks: [] });
  }
});

test("restored bookmarks are sorted, unique and limited to real pages", () => {
  const raw = JSON.stringify({ page: 1, bookmarks: [2, 0, 2, -1, 1.5, 3, "1", null], title: "discard" });
  const initial = parsePosition(raw, 3);
  assert.deepEqual(initial, { page: 1, bookmarks: [0, 2] });
  const marked = toggleBookmark(initial);
  assert.deepEqual(marked.bookmarks, [0, 1, 2]);
  assert.deepEqual(toggleBookmark(marked), initial);
});
