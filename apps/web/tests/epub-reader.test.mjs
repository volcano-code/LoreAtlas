import test from "node:test";
import assert from "node:assert/strict";
import { book, png } from "./epub-fixture.mjs";
import { fromChapters, repaginate } from "../src/lib/local-text.ts";
import { locate } from "../src/lib/reader-anchor.ts";
import { parseEpub } from "../src/lib/epub-reader.ts";

test("EPUB 3 reads the spine, preserves the separate nav order and resolves footnotes in both directions", async () => {
  const doc = await parseEpub(book({ body: '<p>上<em>半</em>。</p><p id="back">下&nbsp;半<a href="../two.xhtml#note">[1]</a></p>' }));
  assert.deepEqual(doc.chapters, [
    { title: "前篇", paragraphs: ["上半。", "下 半[1]"] },
    { title: "后篇", paragraphs: ["第二段", "注释 返回"] },
  ]);
  assert.deepEqual(doc.toc, [
    { title: "后篇", chapter: 1, paragraph: 0 },
    { title: "前篇", chapter: 0, paragraph: 0 },
    { title: "脚注", chapter: 1, paragraph: 1 },
  ]);
  assert.deepEqual(doc.links, [
    { chapter: 0, paragraph: 1, graphemeOffset: 3, label: "[1]", target: { chapter: 1, paragraph: 1 } },
    { chapter: 1, paragraph: 1, graphemeOffset: 3, label: "返回", target: { chapter: 0, paragraph: 1 } },
  ]);
});

test("EPUB 2 maps nested NCX entries to chapters", async () => {
  const doc = await parseEpub(book({ v2: true }));
  assert.deepEqual(doc.chapters.map(c => c.title), ["目录甲", "目录乙"]);
});

test("untrusted resources stay inert while text, alt and bounded local images survive", async t => {
  const spy = t.mock.method(globalThis, "fetch", () => assert.fail("external request"));
  const doc = await parseEpub(book({
    body: `<script>fetch('https://example.invalid')</script><style>@import "bad";</style>
      <iframe src="https://example.invalid">fake</iframe><svg><script>fake</script></svg>
      <p onclick="bad()"><a href="https://example.invalid">外链</a> &lt;b&gt;文字&lt;/b&gt;</p>
      <img src="//example.invalid/remote.jpg" alt="远图"/><img src="../dot.png" alt="圆点"/>`,
    extra: [["OPS/dot.png", png]],
  }));
  assert.deepEqual(doc.chapters[0].paragraphs, ["外链 <b>文字</b>", "远图", "圆点"]);
  assert.deepEqual(doc.links, []);
  assert.equal(doc.images.length, 1);
  const [{ blob, ...position }] = doc.images;
  assert.deepEqual(position, { chapter: 0, paragraph: 2, alt: "圆点" });
  assert.equal(blob.type, "image/png");
  assert.deepEqual(Buffer.from(await blob.arrayBuffer()), png);
  assert.equal(spy.mock.callCount(), 0);
});

test("untrusted image bytes and huge dimensions fall back to alt only", async () => {
  const huge = Buffer.from(png);
  huge.writeUInt32BE(90000, 16);
  for (const image of [huge, "<svg><script>fake</script></svg>"]) {
    const doc = await parseEpub(book({ body: '<img src="../dot.png" alt="图示"/>', extra: [["OPS/dot.png", image]] }));
    assert.equal(doc.images.length, 0);
    assert.deepEqual(doc.chapters[0].paragraphs, ["图示"]);
  }
});

test("encryption, path escapes and ambiguous names are rejected even in unused entries", async () => {
  await assert.rejects(parseEpub(book({ extra: [["META-INF/encryption.xml", ""]] })), /加密/);
  await assert.rejects(parseEpub(book({ entry: { flags: 1 } })), /加密/);
  for (const path of ["../bad", "a/../bad", "/bad", "bad\\file", "%2e%2e/out", "OPS/book.opf"]) {
    await assert.rejects(parseEpub(book({ extra: [[path, ""]] })), /路径/);
  }
  await assert.rejects(parseEpub(book({ href: "../../outside.xhtml" })), /路径/);
});

test("entry, declared and actual expansion limits apply before returning any chapter", async () => {
  await assert.rejects(parseEpub(book({ extra: [["large", "", { size: 120 * 1024 * 1024 }]] })), /120 MiB/);
  await assert.rejects(parseEpub(book({ body: "a".repeat(200000), entry: { size: 20 } })), /解压/);
  const extra = Array.from({ length: 4097 }, (_, n) => ["p" + n, ""]);
  await assert.rejects(parseEpub(book({ extra })), /条目/);
  const oversized = { name: "test.epub", size: 30 * 1024 * 1024 + 1, arrayBuffer: () => assert.fail("unexpected read") };
  await assert.rejects(parseEpub(oversized), /30 MiB/);
});

test("invalid, fixed-layout and malformed books fail without echoing private content", async () => {
  await assert.rejects(parseEpub(book({ metadata: '<meta property="rendition:layout">pre-paginated</meta>' })), /固定/);
  for (const file of [
    new File(["Private-8237"], "Private-8237.epub"), book({ entry: { crc: 0 } }),
    book({ body: "<Private-8237>" }), book({ body: "<div>".repeat(300) + "</div>".repeat(300) }),
  ]) {
    await assert.rejects(parseEpub(file), error => /EPUB/.test(error.message) && !/Private/.test(error.message));
  }
});

test("cancellation stops both before launch and during file read", async () => {
  await assert.rejects(parseEpub(book(), AbortSignal.abort()), { name: "AbortError" });
  const c = new AbortController();
  const reading = parseEpub(book(), c.signal);
  c.abort();
  await assert.rejects(reading, { name: "AbortError" });
});

test("overlapping ZIP records cannot reuse another resource's compressed data", async () => {
  const extra = [["first", "a", { packedSize: 20 }], ["second", "b"]];
  await assert.rejects(parseEpub(book({ extra })), /EPUB/);
});

test("one tag cannot allocate unbounded XML attributes", async () => {
  const attrs = Array.from({ length: 1024 }, (_, i) => `x${i}="1"`).join(" ");
  await assert.rejects(parseEpub(book({ body: `<p ${attrs}>过多属性</p>` })), /EPUB/);
});

test("links, return anchors and both TOC formats locate graphemes after whitespace cleanup and reflow", async () => {
  const body = `<p>  ${"甲".repeat(1200)}👩🏻‍💻e<em>\u0301</em>  \n <a id="back" href="#target">  [1]</a>${"乙".repeat(1200)}<span id="target">目</span>标</p>`;
  const source = { chapter: 0, paragraph: 0, graphemeOffset: 1203 };
  const target = { chapter: 0, paragraph: 0, graphemeOffset: 2406 };
  for (const v2 of [false, true]) {
    const parsed = await parseEpub(book({ body, v2, fragment: "#target" }));
    assert.deepEqual(parsed.links[0], { ...source, label: "[1]", target });
    assert.deepEqual(parsed.links[1].target, source);
    assert.deepEqual(parsed.toc[v2 ? 0 : 1], { ...target, title: v2 ? "目录甲" : "前篇" });
    const pages = repaginate(fromChapters(parsed.chapters), 600, 600);
    for (const [position, index] of [[parsed.links[0], 2], [parsed.links[0].target, 4]]) {
      assert.equal(locate(pages, { spineIndex: position.chapter, blockId: position.paragraph,
        graphemeOffset: position.graphemeOffset }), index);
    }
  }
});

test("inline fragments within a combining sequence and after the text map to readable graphemes", async () => {
  const parsed = await parseEpub(book({
    body: '<p><a href="#mid">甲</a>e<span id="mid">\u0301</span><a href="#end">乙</a>    <span id="end"/></p>',
  }));
  assert.deepEqual(parsed.links[0], { chapter: 0, paragraph: 0, label: "甲",
    target: { chapter: 0, paragraph: 0, graphemeOffset: 1 } });
  assert.deepEqual(parsed.links[1], { chapter: 0, paragraph: 0, graphemeOffset: 2, label: "乙",
    target: { chapter: 0, paragraph: 0, graphemeOffset: 2 } });
});

test("each rendered use of the same image consumes the decoded pixel budget", async () => {
  const large = Buffer.from(png);
  large.writeUInt32BE(3000, 16);
  large.writeUInt32BE(2000, 20);
  const doc = await parseEpub(book({
    body: '<img src="../dot.png" alt="大图"/>'.repeat(60), extra: [["OPS/dot.png", large]],
  }));
  assert.equal(doc.images.length, 5);
  assert.equal(doc.chapters[0].paragraphs.length, 60);
});
