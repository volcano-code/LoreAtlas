import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { readLocalText, fromChapters, repaginate } from "../src/lib/local-text.ts";

const read = (data, name = "synthetic.txt") => readLocalText(new File([data], name));
const body = book => book.pages.flatMap(page => page.paragraphs);

test("strict UTF-8 decoding accepts BOM and mixed newlines but hashes the original bytes", async () => {
  const raw = "\ufeff  引言  \r\n第一章 雨\r　　云层\t\n\n第二章：晴天\n<em>阳光</em>";
  const book = await read(raw, "test.TXT");
  assert.deepEqual(book.chapters, [
    { title: "前言", firstPage: 0 }, { title: "第一章 雨", firstPage: 1 }, { title: "第二章：晴天", firstPage: 2 },
  ]);
  assert.deepEqual(book.pages.map(({ chapter, paragraphs }) => ({ chapter, paragraphs })), [
    { chapter: 0, paragraphs: ["  引言  "] }, { chapter: 1, paragraphs: ["　　云层\t"] },
    { chapter: 2, paragraphs: ["<em>阳光</em>"] },
  ]);
  assert.equal(book.fingerprint, createHash("sha256").update(raw).digest("hex"));
  assert.equal((await readLocalText(new File([raw], "draft.txt"), false)).fingerprint, null);
  assert.equal((await read(raw, "renamed.txt")).fingerprint, book.fingerprint);
  assert.notEqual((await read(raw.slice(1))).fingerprint, book.fingerprint);
});

test("unheaded prose stays under one default chapter and is never parsed as markup", async () => {
  const prose = ["读到第一章。", "See Chapter 10", "<script>example()</script>", "第一章写了什么？"];
  const book = await read(prose.join("\n"));
  assert.deepEqual(book.chapters, [{ title: "正文", firstPage: 0 }]);
  assert.deepEqual(body(book), prose);
});

test("English and Chinese headings keep consecutive sections and zero-based page indexes", async () => {
  const titles = ["PROLOGUE", "Chapter One", "CHAPTER II: Dawn", "chapter 3", "第四回晚霞", "第５章", "尾声"];
  const book = await read([titles[0], ...titles.slice(1).flatMap(title => [title, "雨".repeat(1300)])].join("\n"));
  assert.deepEqual(book.chapters.map(chapter => chapter.title), titles);
  assert.deepEqual(book.chapters.map(chapter => chapter.firstPage), [0, 1, 3, 5, 7, 9, 11]);
  assert.deepEqual(book.pages[0], { chapter: 0, paragraphs: [], anchors: [], endOffsets: [] });
  for (const [index, chapter] of book.chapters.entries()) assert.equal(book.pages[chapter.firstPage].chapter, index);
});

test("long paragraphs break near punctuation and preserve graphemes and all text", async () => {
  const first = "字".repeat(999) + "。";
  const cluster = "👩🏻‍💻e\u0301";
  const line = first + cluster.repeat(1900);
  const book = await read(line);
  const paragraphs = body(book);
  assert.equal(paragraphs[0], first);
  assert.equal(paragraphs.join(""), line);
  for (const paragraph of paragraphs.slice(1)) {
    assert.equal(paragraph, cluster.repeat(paragraph.length / cluster.length));
  }
});

test("page size is bounded for both short lines and paragraphs split after a short line", async () => {
  const lines = [...Array(61).fill("短"), "长".repeat(3699), "末段"];
  const book = await read(lines.join("\n"));
  assert.equal(book.pages[0].paragraphs.length, 60);
  assert.equal(body(book).join(""), lines.join(""));
  for (const page of book.pages) {
    assert.ok(page.paragraphs.length <= 60);
    assert.ok(page.paragraphs.join("").length <= 1200);
  }
});

test("file extension and 5 MiB boundary are checked before reading", async () => {
  const maximum = 5 * 1024 * 1024;
  const tooLarge = { name: "private.txt", size: maximum + 1, arrayBuffer: () => assert.fail("unexpected read") };
  await assert.rejects(readLocalText(tooLarge), /超过 5 MiB/);
  await assert.rejects(read("private", "book.txt.exe"), /扩展名/);
  const book = await read("a".repeat(maximum));
  assert.equal(body(book).reduce((n, line) => n + line.length, 0), maximum);
});

test("empty, binary, invalid UTF-8 and failed reads have fixed private errors", async () => {
  for (const value of ["", "\ufeff \t\r\n　"]) await assert.rejects(read(value), /没有可阅读的文字/);
  for (const value of ["private\0", "\u007fprivate", "\u001b"]) {
    await assert.rejects(read(value, "private.txt"), { message: "文件含有非文本数据，请选择 UTF-8 纯文本文件。" });
  }
  for (const bytes of [[0xc3, 0x28], [0xe2, 0x82], [0xff, 0xfe, 0x41, 0x00]]) {
    await assert.rejects(read(Uint8Array.from(bytes)), { message: "无法识别文字编码，请将文件另存为 UTF-8 后再打开。" });
  }
  const broken = { name: "private.txt", size: 42, arrayBuffer: async () => { throw new Error("private"); } };
  await assert.rejects(readLocalText(broken), { message: "无法读取此文件，请重新选择。" });
});

test("excessive lines and headings fail visibly rather than returning a truncated book", async () => {
  assert.equal((await read("第一章\n".repeat(2000))).chapters.length, 2000);
  await assert.rejects(read("第一章\n".repeat(2001)), /请分卷/);
  await assert.rejects(read("a\n".repeat(200001)), /请分卷/);
});

test("oversized graphemes and whitespace-only page runs are rejected", async () => {
  await assert.rejects(read("e" + "\u0300".repeat(10000)), /组合字符/);
  await assert.rejects(read(" ".repeat(2400) + "字"), /连续空白/);
});

test("missing or restricted Web Crypto leaves reading available without a fingerprint", async () => {
  const original = Object.getOwnPropertyDescriptor(globalThis, "crypto");
  try {
    for (const crypto of [undefined, {}, { subtle: { digest: async () => { throw new Error("restricted"); } } }]) {
      Object.defineProperty(globalThis, "crypto", { configurable: true, value: crypto });
      const book = await read("临时阅读");
      assert.equal(book.fingerprint, null);
      assert.deepEqual(body(book), ["临时阅读"]);
    }
  } finally {
    Object.defineProperty(globalThis, "crypto", original);
  }
});

test("structured input keeps source chapter order and body headings, independent of later source mutations", () => {
  const input = [
    { title: " First ", paragraphs: ["Chapter One", "a\r\nb", "  "] },
    { title: "附录", paragraphs: [] },
    { title: "第三章", paragraphs: ["章末"] },
  ];
  const book = fromChapters(input);
  input[0].paragraphs[0] = "edited";
  assert.deepEqual(book.chapters, [
    { title: "First", firstPage: 0 }, { title: "附录", firstPage: 1 }, { title: "第三章", firstPage: 2 },
  ]);
  assert.deepEqual(body(book), ["Chapter One", "a b", "章末"]);
  assert.equal(repaginate(book, 20, 30)[0].paragraphs[0], "Chapter One");
  assert.ok(Object.isFrozen(book.blocks) && Object.isFrozen(book.blocks[0]));
});

test("structured input rejects excess, empty and malformed text before presentation", () => {
  const chapter = { title: "标题", paragraphs: ["a"] };
  assert.throws(() => fromChapters([]), /没有可阅读/);
  assert.throws(() => fromChapters(Array(2001).fill(chapter)), /请分卷/);
  assert.throws(() => fromChapters([{ ...chapter, paragraphs: Array(200001).fill("a") }]), /请分卷/);
  assert.throws(() => fromChapters([{ ...chapter, paragraphs: ["a".repeat(5 * 1024 * 1024 + 1)] }]), /请分卷/);
  assert.throws(() => fromChapters([{ ...chapter, paragraphs: ["abc\0"] }]), /非文本/);
  assert.throws(() => fromChapters([{ ...chapter, paragraphs: ["a" + "\u0300".repeat(200)] }]), /组合字符/);
});
