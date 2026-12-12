import test from "node:test";
import assert from "node:assert/strict";
import { readLocalText, repaginate } from "../src/lib/local-text.ts";
import { compareAnchors, locate, pageAnchor } from "../src/lib/reader-anchor.ts";

const read = data => readLocalText(new File([data], "synthetic.txt"), false);
const anchor = (spineIndex, blockId = 0, graphemeOffset = 0) => ({ spineIndex, blockId, graphemeOffset });

test("v1 page starts count graphemes from the original paragraph after punctuation and hard cuts", async () => {
  const first = "甲".repeat(897) + "。";
  const pair = "👩🏽‍💻e\u0301";
  const book = await read("前置\n" + first + pair.repeat(1250));
  assert.deepEqual(book.pages.map(page => page.paragraphs),
    [["前置", first], [pair.repeat(600)], [pair.repeat(600)], [pair.repeat(50)]]);
  assert.deepEqual(book.pages.map(page => page.anchors), [
    [anchor(0), anchor(0, 1)], [anchor(0, 1, 898)], [anchor(0, 1, 2098)], [anchor(0, 1, 3298)],
  ]);
});

test("reflow preserves the original pages and distinguishes identical blocks across chapters", async () => {
  const book = await read("第一章\n同一句。\n同一句。\n第二章\n同一句。\n同一句。");
  const before = structuredClone(book);
  const small = repaginate(book, 4, 6);
  assert.deepEqual(small.map(page => page.anchors), [
    [anchor(0)], [anchor(0, 1)], [anchor(1)], [anchor(1, 1)],
  ]);
  const wide = repaginate(book, 8, 10);
  assert.deepEqual(wide.map(page => page.anchors), [
    [anchor(0), anchor(0, 1)], [anchor(1), anchor(1, 1)],
  ]);
  assert.deepEqual(book, before);
});

test("reflow uses graphemes for layout but keeps the input whitespace limit independent of the viewport", async () => {
  const book = await read("👨‍👩‍👧‍👦e\u0301。👩🏻‍💻e\u0301ab\n甲    乙");
  const pages = repaginate(book, 3, 4);
  assert.deepEqual(pages.map(page => page.paragraphs), [["👨‍👩‍👧‍👦e\u0301。"], ["👩🏻‍💻e\u0301ab"], ["甲   "], [" 乙"]]);
  assert.deepEqual(pages.map(page => page.anchors), [[anchor(0)], [anchor(0, 0, 3)], [anchor(0, 1)], [anchor(0, 1, 4)]]);
  for (const [target, limit] of [[0, 1], [2, 1], [3.2, 4], [1, Infinity]]) {
    assert.throws(() => repaginate(book, target, limit), RangeError);
  }
});

test("100 locations inside a repeated long paragraph stay in the second copy of the second chapter", async () => {
  const line = "🚀e\u0301甲乙".repeat(1200);
  const book = await read(["第一章", line, line, "第二章", line, line].join("\n"));
  const mobile = repaginate(book, 300, 400);
  for (let n = 0; n < 100; n++) {
    const offset = n * 48;
    const point = anchor(1, 1, offset);
    assert.equal(locate(book.pages, point), 12 + Math.floor(offset / 1200));
    assert.equal(locate(mobile, point), 36 + Math.floor(offset / 400));
  }
  assert.equal(locate(mobile, anchor(1, 1, 399)), 36);
  assert.equal(locate(mobile, anchor(1, 1, 400)), 37);
  assert.equal(locate(mobile, anchor(1, 1, 4799)), 47);
});

test("a heading with no body has one stable position and no phantom paragraph", async () => {
  const book = await read("序章\n第一章\n开篇\n第二章\n尾声");
  for (const pages of [book.pages, repaginate(book, 1, 1)]) {
    for (const index of [0, 2, 3]) {
      const page = locate(pages, anchor(index));
      assert.ok(page !== null);
      assert.deepEqual(pages[page].paragraphs, []);
      assert.deepEqual(pageAnchor(pages, page), anchor(index));
      assert.equal(locate(pages, anchor(index, 0, 1)), null);
      assert.equal(locate(pages, anchor(index, 1)), null);
    }
    for (const i of [-1, 0.5, pages.length]) assert.throws(() => pageAnchor(pages, i), RangeError);
  }
});

test("locate rejects malformed or out-of-range anchors even on a valid page", async () => {
  const { pages } = await read("甲\n👩🏽‍💻e\u0301\n第二章\n乙");
  assert.equal(locate([], anchor(0)), null);
  assert.equal(locate(pages, anchor(0, 1, 1)), 0);
  for (const bad of [null, {}, [], 0, anchor(0, 0, 1), anchor(0, 1, 2), anchor(0, 2), anchor(2)]) {
    assert.equal(locate(pages, bad), null);
  }
  for (const n of ["0", -1, 0.1, NaN, Infinity, 1e20]) {
    for (const key of ["spineIndex", "blockId", "graphemeOffset"]) {
      assert.equal(locate(pages, { ...anchor(0), [key]: n }), null);
    }
  }
});

test("page starts sort in reading order, including offsets beyond a single digit", async () => {
  const pages = repaginate(await read("第一章\n" + "字".repeat(11) + "\n乙\n第二章\n丙"), 5, 5);
  const starts = pages.map((_, index) => pageAnchor(pages, index));
  assert.deepEqual(starts, [anchor(0), anchor(0, 0, 5), anchor(0, 0, 10), anchor(1)]);
  assert.deepEqual([...starts, anchor(0, 1)].reverse().sort(compareAnchors),
    [anchor(0), anchor(0, 0, 5), anchor(0, 0, 10), anchor(0, 1), anchor(1)]);
  assert.equal(compareAnchors(starts[1], anchor(0, 0, 5)), 0);
});

test("CJK combining tone marks share a grapheme with their base even on a hard page break", async () => {
  const book = await read("甲\u302a乙丙");
  const pages = repaginate(book,1,1);
  assert.deepEqual(pages.map(p=>p.paragraphs), [["甲\u302a"],["乙"],["丙"]]);
  assert.equal(locate(pages,anchor(0,0,1)),1);
});
