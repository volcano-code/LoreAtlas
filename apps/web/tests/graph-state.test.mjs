import test from "node:test";
import assert from "node:assert/strict";
import { graphHref, graphNodeHref, graphPage, readGraphSelection, validateGraph } from "../src/lib/graph-state.ts";

const selection = { entity: "test-character", category: "30k", depth: 2, limit: 20 };
const entity = (id = "test-character") => ({ id: `entity:${id}`, recordId: id, kind: "character", name: "测试人物", englishName: "Test Character", category: null, categories: ["30k"], chineseTitleStatus: null, verifiedChinese: null });
const work = id => ({ id: `work:${id}`, recordId: id, kind: "work", name: "测试书目", englishName: "Test Work", category: "30k", categories: ["30k"], chineseTitleStatus: "working", verifiedChinese: false });
const edge = (workId, entityId = selection.entity) => ({ id: `relation:${workId}:${entityId}`, source: `entity:${entityId}`, target: `work:${workId}`, role: "protagonist", evidenceIds: ["test-source"], reviewStatus: "source_checked" });
function fixture() {
  return {
    schemaVersion: 1, kind: "bibliographic", rootEntityId: selection.entity, category: "30k", depth: 2, limit: 20,
    revision: "a".repeat(64), truncated: false,
    counts: { works: 1, entities: 2, relations: 2 }, limits: { maxWorks: 20, maxEntities: 80, maxEdges: 200 },
    nodes: [entity(), entity("test-faction"), work("test-work")],
    edges: [edge("test-work"), edge("test-work", "test-faction")],
    sources: [{ id: "test-source", title: "Synthetic test source", url: "https://example.com/test-source", sourceType: "publisher", checkedAt: "2026-12-11", permissions: { metadata: true, embedding: false, llmContext: false, fullText: false }, notes: "Synthetic UI contract fixture, not a catalogue record." }],
  };
}

test("graph links retain every selection and malformed URL parameters never broaden a query", () => {
  assert.deepEqual(readGraphSelection(new URLSearchParams()), { entity: "", category: "", depth: 2, limit: 20 });
  const url = new URL(graphHref(selection, true), "http://localhost");
  assert.equal(url.pathname, "/api/v1/graph");
  assert.deepEqual(readGraphSelection(url.searchParams), selection);
  for (const text of ["entity=../admin", "category=unknown", "depth=3", "depth=1.0", "limit=0", "limit=41", "limit=1e1", "limit=01"]) {
    assert.throws(() => readGraphSelection(new URLSearchParams(text)), /筛选条件无效/);
  }
});

test("verified graph retains evidence and does not promote a working label to a published Chinese edition", () => {
  const graph = fixture();
  assert.equal(validateGraph(graph, selection), graph);
  assert.equal(graph.nodes[2].chineseTitleStatus, "working");
  assert.equal(graph.nodes[2].verifiedChinese, false);
  assert.equal(graphNodeHref(graph.nodes[2], selection), "/works/test-work");
  const next = new URL(graphNodeHref(graph.nodes[1], selection), "http://localhost");
  assert.equal(next.pathname, "/graph");
  assert.equal(next.searchParams.get("entity"), "test-faction");
  assert.equal(next.searchParams.get("category"), "30k");
});

test("a graph for an earlier entity, world, depth or limit is rejected at the response boundary", () => {
  for (const change of [{ entity: "another-character" }, { category: "40k" }, { depth: 1 }, { limit: 10 }]) {
    assert.throws(() => validateGraph(fixture(), { ...selection, ...change }), /无法核对/);
  }
});

test("graph evidence requires metadata-only permissions and the default HTTPS port", () => {
  const graph = fixture();
  graph.sources[0].url = "https://example.com:443/source";
  assert.equal(validateGraph(graph, selection), graph);
  graph.sources[0].url = "https://example.com:8443/source";
  assert.throws(() => validateGraph(graph, selection), /无法核对/);
  for (const flag of ["embedding", "llmContext", "fullText"]) {
    const changed = fixture();
    changed.sources[0].permissions[flag] = true;
    assert.throws(() => validateGraph(changed, selection), /无法核对/);
  }
});

test("unknown sources, unavailable metadata rights and unsafe links cannot become trusted evidence", () => {
  const mutations = [
    graph => { graph.edges[0].evidenceIds = ["missing-source"]; },
    graph => { graph.edges[0].evidenceIds = []; },
    graph => { graph.edges[0].reviewStatus = "unreviewed"; },
    graph => { graph.sources[0].permissions.metadata = false; },
    graph => { graph.sources[0].permissions.fullText = "unknown"; },
    graph => { graph.sources[0].url = "javascript:alert(1)"; },
    graph => { graph.sources[0].url = "https://user:password@example.com/book"; },
    graph => { graph.sources[0].url = "http://example.com/book"; },
    graph => { graph.sources.push({ ...graph.sources[0] }); },
    graph => { graph.sources.push({ ...graph.sources[0], id: "unused-source" }); },
  ];
  for (const mutate of mutations) { const graph = fixture(); mutate(graph); assert.throws(() => validateGraph(graph, selection), /无法核对/); }
});

test("duplicate, dangling, cross-world and invented entity-to-entity connections are rejected", () => {
  const mutations = [
    graph => { graph.edges[0].target = "work:missing"; },
    graph => { graph.edges[0].target = "entity:test-faction"; },
    graph => { graph.edges[0].role = "rival"; },
    graph => { graph.edges.push({ ...graph.edges[0] }); graph.counts.relations++; },
    graph => { graph.nodes[2].category = "40k"; graph.nodes[2].categories = ["40k"]; },
    graph => { graph.nodes[1].categories = ["40k"]; },
    graph => { graph.nodes.push(entity("unconnected")); graph.counts.entities++; },
    graph => { graph.edges.shift(); graph.counts.relations--; },
    graph => { graph.counts.works = 2; },
    graph => { graph.revision = "not-a-revision"; },
    graph => { graph.kind = "lore-events"; },
  ];
  for (const mutate of mutations) { const graph = fixture(); mutate(graph); assert.throws(() => validateGraph(graph, selection), /无法核对/); }
});

test("depth-one and empty graphs remain honest about intentionally unexpanded neighbours", () => {
  const graph = fixture();
  graph.depth = 1; graph.nodes.splice(1, 1); graph.edges.pop();
  graph.counts = { works: 1, entities: 1, relations: 1 };
  assert.equal(validateGraph(graph, { ...selection, depth: 1 }).truncated, false);
  graph.nodes.pop(); graph.edges = []; graph.sources = [];
  graph.counts = { works: 0, entities: 1, relations: 0 };
  assert.equal(validateGraph(graph, { ...selection, depth: 1 }).nodes.length, 1);
  assert.equal(graphPage(graph, 9).works.length, 0);
});

test("graph pages contain only visible works and their complete available edges, preserving truncation", () => {
  const graph = fixture();
  graph.nodes = [entity(), ...Array.from({ length: 11 }, (_, i) => work(`test-work-${i}`))];
  graph.edges = Array.from({ length: 11 }, (_, i) => edge(`test-work-${i}`));
  graph.counts = { works: 11, entities: 1, relations: 11 };
  graph.truncated = true;
  validateGraph(graph, selection);
  const first = graphPage(graph, -1), last = graphPage(graph, 99);
  assert.equal(first.works.length, 6);
  assert.equal(last.works.length, 5);
  assert.deepEqual([last.page, last.start, last.end, last.totalPages], [1, 7, 11, 2]);
  assert.ok(last.edges.every(edge => last.works.some(work => work.id === edge.target)));
  assert.equal(new Set([...first.works, ...last.works].map(work => work.id)).size, 11);
  assert.equal(graph.truncated, true);
});

test("unexpected response shapes and capacity claims fail closed", () => {
  for (const value of [null, [], {}, "graph"]) assert.throws(() => validateGraph(value, selection), /无法核对/);
  const graph = fixture(); graph.limits.maxEdges = 2000;
  assert.throws(() => validateGraph(graph, selection), /无法核对/);
  graph.limits.maxEdges = 200; graph.nodes.push(null);
  assert.throws(() => validateGraph(graph, selection), /无法核对/);
});
