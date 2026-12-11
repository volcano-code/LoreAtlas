import test from "node:test";
import assert from "node:assert/strict";
import { buildCatalogueUrl, safeExternalUrl } from "../src/lib/catalogue.ts";
import { parseShelf, toShelfEntry } from "../src/lib/shelf-store.ts";

test("catalogue filters are encoded and preserve hard constraints together", () => {
  const href = buildCatalogueUrl({ q: "  荷鲁斯 & Loken  ", category: "30k", entity: "horus", chineseOnly: true, offset: 12 });
  const url = new URL(href, "http://localhost");
  assert.equal(url.pathname, "/catalog");
  assert.equal(url.searchParams.get("q"), "荷鲁斯 & Loken");
  assert.equal(url.searchParams.get("category"), "30k");
  assert.equal(url.searchParams.get("entity"), "horus");
  assert.equal(url.searchParams.get("chineseOnly"), "true");
  assert.equal(url.searchParams.get("offset"), "12");
  assert.equal(buildCatalogueUrl({ q: "  ", offset: -1 }), "/catalog");
});
test("source links reject executable, insecure and credential-bearing URLs", () => {
  for (const value of ["javascript:alert(1)", "data:text/html,test", "http://example.com", "https://user:password@example.com", "/relative", null]) assert.equal(safeExternalUrl(value), null);
  assert.equal(safeExternalUrl("https://example.com/book?a=1"), "https://example.com/book?a=1");
});
test("damaged or unexpected local storage does not crash the shelf", () => {
  for (const value of [null, "{", "{}", '"str"', "[null,7,{},[]]"]) assert.deepEqual(parseShelf(value), []);
});
test("local shelf accepts real snapshots but rejects duplicates and invalid status", () => {
  const entry = toShelfEntry({ id: "horus-rising", title: "Horus Rising", chineseTitle: "荷鲁斯崛起", chineseTitleStatus: "official", category: "30k", author: "Dan Abnett", privateToken: "must-not-persist" });
  assert.equal(entry.status, "want");
  assert.equal("privateToken" in entry, false);
  assert.equal(parseShelf(JSON.stringify([entry, entry, { ...entry, id: "another-work", status: "unknown" }])).length, 1);
  assert.deepEqual(parseShelf(JSON.stringify([{ ...entry, id: "../admin" }])), []);
});
