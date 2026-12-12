import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { line, samplePdf } from "./pdf-fixture.mjs";
import { openPdf, pdfPageCount, readPdfPage, searchPdf, selectPdfBlocks } from "../src/lib/pdf-reader.ts";

const file = options => new File([samplePdf(options)], "PrivatePdf-8237.PDF");

test("two columns retain column order or are explicitly flagged for checking", async () => {
  const pages = [[line(245, 530, "Right A"), line(40, 530, "Left A"), line(40, 500, "Left B"), line(245, 500, "Right B")].join("\n")];
  const page = await readPdfPage(file({ pages }), 1);
  assert.deepEqual(page.blocks, ["Left A", "Left B", "Right A", "Right B"]);
  assert.equal(page.confidence, "low");
  assert.equal(page.boxes.length, 4);
  assert.deepEqual(selectPdfBlocks(page.boxes, { x: .06, y: .05, width: .39, height: .3 }), [0, 1]);
});

test("a raster scan has no invented text and a different page can be extracted on demand", async () => {
  const scan = await readPdfPage(file(), 3);
  assert.equal(scan.needsOcr, true);
  assert.deepEqual(scan.blocks, []);
  assert.deepEqual(scan.boxes, []);
  const first = await readPdfPage(file(), 1);
  assert.equal(first.needsOcr, false);
  assert.equal(first.confidence, "high");
  assert.deepEqual(first.blocks, ["PrivatePdf-8237", "Opening line"]);
  assert.deepEqual(selectPdfBlocks(first.boxes, { x: .12, y: .09, width: 0, height: 0 }), [0]);
  assert.deepEqual(selectPdfBlocks(first.boxes, { x: .99, y: .91, width: 0, height: 0 }), []);
});

test("protected, malformed and out-of-range PDFs fail with local errors without private names", async () => {
  await assert.rejects(pdfPageCount(file({ protectedFile: true })), /加密|受保护/);
  await assert.rejects(pdfPageCount(new File(["PrivatePdf-8237"], "PrivatePdf-8237.pdf")),
    error => /PDF/.test(error.message) && !/Private/.test(error.message));
  await assert.rejects(readPdfPage(file(), 4), /页码/);
  await assert.rejects(readPdfPage(file(), 0), /页码/);
  await assert.rejects(pdfPageCount(new File([samplePdf()], "test.bin")), /扩展名/);
});

test("size, real page count and page dimensions are bounded before canvas allocation", async () => {
  const tooLarge = { name: "large.pdf", size: 100 * 1024 * 1024 + 1, arrayBuffer: () => assert.fail("unexpected read") };
  await assert.rejects(pdfPageCount(tooLarge), /100 MiB/);
  await assert.rejects(pdfPageCount(file({ pages: Array(1001).fill("") })), /1000/);
  assert.equal(await pdfPageCount(file()), 3);
  await assert.rejects(readPdfPage(file({ size: "200000 800000" }), 1), /页面尺寸/);
});

test("cancellation wins before and during load, page extraction and search", async () => {
  const aborted = { name: "AbortError" };
  await assert.rejects(readPdfPage(file(), 1, AbortSignal.abort()), aborted);
  const controller = new AbortController();
  const opening = openPdf(file({ size: "200000 800000" }), controller.signal);
  controller.abort();
  await assert.rejects(opening, aborted);
  const session = await openPdf(file());
  try {
    assert.equal(session.digest, null);
    await assert.rejects(session.read(1, AbortSignal.abort()), aborted);
    const search = new AbortController();
    await assert.rejects(searchPdf(session, "test", search.signal, () => search.abort()), aborted);
    assert.equal((await session.read(2)).blocks[0], "SearchPdf-8237");
  } finally { await session.destroy(); }
});

test("search finds one-based pages and blocks across a document, hashing original bytes only on opt-in", async () => {
  const session = await openPdf(file(), undefined, true);
  try {
    assert.equal(session.digest, createHash("sha256").update(samplePdf()).digest("hex"));
    const result = await searchPdf(session, "  PDF-8237  ");
    assert.deepEqual(result.hits.map(hit => [hit.page, hit.block]), [[1, 0], [2, 0]]);
    assert.equal(result.skipped, 1);
    assert.equal(result.truncated, false);
  } finally { await session.destroy(); }
});

test("separated running heads and folios stay outside both columns without losing text or coordinates", async () => {
  const pages = [[line(35, 570, "Heading"), line(265, 570, "Issue 4"),
    line(40, 495, "Left A"), line(245, 495, "Right A"),
    line(40, 470, "Left B"), line(245, 470, "Right B"),
    line(35, 25, "Series"), line(340, 25, "9")].join("\n")];
  const page = await readPdfPage(file({ pages }), 1);
  assert.deepEqual(page.blocks, ["Heading", "Issue 4", "Left A", "Left B", "Right A", "Right B", "Series", "9"]);
  assert.equal(page.confidence, "low");
  assert.deepEqual(selectPdfBlocks(page.boxes, { x: .60, y: .14, width: .39, height: .10 }), [4, 5]);
});
