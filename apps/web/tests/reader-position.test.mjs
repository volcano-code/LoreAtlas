import test from "node:test";
import assert from "node:assert/strict";
import { migrateV1, parseV2, toggleAnchor, positionKey, legacyKey } from "../src/lib/reader-position.ts";
const at = (blockId, graphemeOffset = 0) => ({ spineIndex: 0, blockId, graphemeOffset });
const pages = [
  { chapter: 0, paragraphs: ["AB", "cd"], anchors: [at(0), at(1)], endOffsets: [2, 2] },
  { chapter: 0, paragraphs: ["ef"], anchors: [at(1, 2)], endOffsets: [4] }
];

test("migration uses old page starts including continuations, never a new layout's page number", () => {
  assert.equal(legacyKey("x"), "loreatlas.reader.v1.x");
  assert.equal(positionKey("x"), "loreatlas.reader.v2.x");
  assert.deepEqual(migrateV1('{"page":1,"bookmarks":[1,0,1]}', pages),
    { anchor: at(1, 2), bookmarks: [at(0), at(1, 2)] });
  for (const raw of [null, "{", "null", '{"page":1,"bookmarks":[2]}','{"page":2,"bookmarks":[]}']) {
    assert.equal(migrateV1(raw, pages), null);
  }
});

test("invalid revisions and broken anchors cannot jump or silently reset a saved record", () => {
  for (const anchor of [at(2), at(1,4), at(-1), at(0,1.7), null, {}, {...at(0),spineIndex:1}]) {
    assert.equal(parseV2(JSON.stringify({anchor, bookmarks: []}), pages), null);
    assert.equal(parseV2(JSON.stringify({anchor: at(0), bookmarks: [anchor]}), pages), null);
  }
  for (const raw of ["{", null, '{"page":1,"bookmarks":[]}', "[]", "null", " ".repeat(2_100_000)]) {
    assert.equal(parseV2(raw, pages), null);
  }
});

test("two marks can share a new page without losing their original offsets or persisting arbitrary fields", () => {
  const position = parseV2(JSON.stringify({ anchor: at(1,1), file: "discard",
    bookmarks: [at(1,1), {...at(0),text:"discard"}, at(0)] }), pages);
  assert.deepEqual(position, {anchor:at(1,1), bookmarks:[at(0), at(1,1)]});
  const next = toggleAnchor(position);
  assert.deepEqual(next, {anchor:at(1,1), bookmarks:[at(0)]});
  assert.deepEqual(toggleAnchor(next),position);
});

test("invalid legacy page indices and non-arrays cannot become valid book locations", () => {
  for (const raw of ['{"page":1.2,"bookmarks":[]}', '{"page":-1,"bookmarks":[]}', '{"page":0,"bookmarks":"0"}',
    '{"page":0,"bookmarks":[1.5]}', '{"page":0,"bookmarks":["1"]}', '{"page":0,"bookmarks":[null]}']) {
    assert.equal(migrateV1(raw, pages),null);
  }
});
