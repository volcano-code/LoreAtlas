import type { CategoryId, Source } from "./types";

export type GraphSelection = { entity: string; category: string; depth: 1 | 2; limit: number };
export type GraphNode = {
  id: string; recordId: string; kind: "character" | "faction" | "work";
  name: string; englishName: string; category: CategoryId | null; categories: CategoryId[];
  chineseTitleStatus: "official" | "working" | "none" | null; verifiedChinese: boolean | null;
};
export type GraphEdge = {
  id: string; source: string; target: string; role: "protagonist" | "major_support" | "setting";
  evidenceIds: string[]; reviewStatus: "source_checked";
};
export type BibliographicGraph = {
  schemaVersion: 1; kind: "bibliographic"; rootEntityId: string; category: CategoryId | null;
  depth: 1 | 2; limit: number; revision: string; truncated: boolean;
  counts: { works: number; entities: number; relations: number };
  limits: { maxWorks: number; maxEntities: number; maxEdges: number };
  nodes: GraphNode[]; edges: GraphEdge[]; sources: Source[];
};

const categories = new Set(["fantasy", "aos", "30k", "40k"]);
const roles = new Set(["protagonist", "major_support", "setting"]);
const slug = /^[a-z0-9][a-z0-9-]{0,119}$/;
const validText = (value: unknown, max = 2000): value is string => typeof value === "string" && value.trim().length > 0 && value.length <= max;
const object = (value: unknown): value is Record<string, unknown> => !!value && typeof value === "object" && !Array.isArray(value);
const uniqueStrings = (value: unknown, max: number): value is string[] => Array.isArray(value) && value.length <= max && value.every(item => typeof item === "string") && new Set(value).size === value.length;

export function readGraphSelection(params: URLSearchParams): GraphSelection {
  const entity = params.get("entity") ?? "";
  const category = params.get("category") ?? "";
  const depthText = params.get("depth") ?? "2";
  const limitText = params.get("limit") ?? "20";
  if ((entity && !slug.test(entity)) || (category && !categories.has(category)) ||
      !/^[12]$/.test(depthText) || !/^(?:[1-9]|[12][0-9]|3[0-9]|40)$/.test(limitText)) {
    throw new Error("图谱链接中的筛选条件无效，请重新选择人物、派系和世界背景。");
  }
  return { entity, category, depth: Number(depthText) as 1 | 2, limit: Number(limitText) };
}

export function graphHref(selection: GraphSelection, api = false): string {
  const params = new URLSearchParams();
  if (selection.entity) params.set("entity", selection.entity);
  if (selection.category) params.set("category", selection.category);
  params.set("depth", String(selection.depth));
  params.set("limit", String(selection.limit));
  return `${api ? "/api/v1/graph" : "/graph"}?${params}`;
}

/** Bind the graph to the visible selection and reject dangling/unproven connections. */
export function validateGraph(value: unknown, selection: GraphSelection): BibliographicGraph {
  const invalid = (): never => { throw new Error("图谱关系或来源暂时无法核对，请重新读取。"); };
  if (!object(value) || value.schemaVersion !== 1 || value.kind !== "bibliographic" ||
      value.rootEntityId !== selection.entity || value.category !== (selection.category || null) ||
      value.depth !== selection.depth || value.limit !== selection.limit ||
      typeof value.revision !== "string" || !/^[a-f0-9]{64}$/.test(value.revision) ||
      typeof value.truncated !== "boolean" || !object(value.counts) || !object(value.limits) ||
      value.limits.maxWorks !== selection.limit || value.limits.maxEntities !== 80 || value.limits.maxEdges !== 200 ||
      !Array.isArray(value.nodes) || value.nodes.length > 120 || !Array.isArray(value.edges) || value.edges.length > 200 ||
      !Array.isArray(value.sources) || value.sources.length > 2000) invalid();
  const graph = value as unknown as BibliographicGraph;
  const nodes = new Map<string, GraphNode>();
  for (const node of graph.nodes) {
    if (!object(node) || !validText(node.recordId, 120) || !slug.test(node.recordId) || !validText(node.name) || !validText(node.englishName) ||
        !["character", "faction", "work"].includes(node.kind) || nodes.has(node.id) ||
        node.id !== `${node.kind === "work" ? "work" : "entity"}:${node.recordId}` ||
        !uniqueStrings(node.categories, 4) || !node.categories.length || node.categories.some(item => !categories.has(item))) invalid();
    if (node.kind === "work") {
      if (!node.category || !categories.has(node.category) || node.categories.length !== 1 || node.categories[0] !== node.category ||
          (selection.category && node.category !== selection.category) ||
          !["official", "working", "none"].includes(node.chineseTitleStatus ?? "") || typeof node.verifiedChinese !== "boolean") invalid();
    } else if (node.category !== null || node.chineseTitleStatus !== null || node.verifiedChinese !== null ||
        (selection.category && !node.categories.includes(selection.category as CategoryId))) invalid();
    nodes.set(node.id, node);
  }
  const rootId = `entity:${selection.entity}`;
  const root = nodes.get(rootId);
  if (!root || root.kind === "work") invalid();
  const sources = new Set<string>();
  for (const source of graph.sources) {
    if (!object(source) || !validText(source.id, 120) || !slug.test(source.id) || sources.has(source.id) ||
        !validText(source.title) || !validText(source.url, 8192) || !object(source.permissions) || source.permissions.metadata !== true ||
        source.permissions.embedding !== false || source.permissions.llmContext !== false || source.permissions.fullText !== false ||
        !validText(source.checkedAt, 10) || !/^\d{4}-\d{2}-\d{2}$/.test(source.checkedAt) ||
        !["publisher", "official", "authorized_retailer"].includes(source.sourceType)) invalid();
    try {
      const url = new URL(source.url);
      // URL normalizes the default HTTPS port (443) to an empty string.
      if (url.protocol !== "https:" || url.port || url.username || url.password) invalid();
    } catch { invalid(); }
    sources.add(source.id);
  }
  const edgeIds = new Set<string>();
  const usedSources = new Set<string>();
  const reachedNodes = new Set<string>([rootId]);
  const rootWorks = new Set<string>();
  for (const edge of graph.edges) {
    if (!object(edge)) invalid();
    const from = nodes.get(edge.source), to = nodes.get(edge.target);
    if (!from || !to || from.kind === "work" || to.kind !== "work" || edgeIds.has(edge.id) ||
        edge.id !== `relation:${to.recordId}:${from.recordId}` || !roles.has(edge.role) || edge.reviewStatus !== "source_checked" ||
        !uniqueStrings(edge.evidenceIds, 2000) || !edge.evidenceIds.length || edge.evidenceIds.some(id => !sources.has(id)) ||
        !from.categories.includes(to.category!) || !root!.categories.includes(to.category!) ||
        (selection.depth === 1 && edge.source !== rootId)) invalid();
    edgeIds.add(edge.id);
    edge.evidenceIds.forEach(id => usedSources.add(id));
    reachedNodes.add(edge.source); reachedNodes.add(edge.target);
    if (edge.source === rootId) rootWorks.add(edge.target);
  }
  const works = graph.nodes.filter(node => node.kind === "work");
  const entities = graph.nodes.length - works.length;
  if (works.length > selection.limit || entities > 80 || graph.counts.works !== works.length ||
      graph.counts.entities !== entities || graph.counts.relations !== graph.edges.length ||
      works.some(work => !rootWorks.has(work.id)) || reachedNodes.size !== nodes.size ||
      usedSources.size !== sources.size || (selection.depth === 1 && entities !== 1)) invalid();
  return graph;
}

export const GRAPH_PAGE_SIZE = 6;

/** Paging bounds the drawn neighbourhood, without hiding the server's truncation flag. */
export function graphPage(graph: BibliographicGraph, requestedPage: number) {
  const allWorks = graph.nodes.filter(node => node.kind === "work");
  const totalPages = Math.max(1, Math.ceil(allWorks.length / GRAPH_PAGE_SIZE));
  const page = Math.max(0, Math.min(totalPages - 1, Math.trunc(requestedPage) || 0));
  const works = allWorks.slice(page * GRAPH_PAGE_SIZE, (page + 1) * GRAPH_PAGE_SIZE);
  const workIds = new Set(works.map(node => node.id));
  const edges = graph.edges.filter(edge => workIds.has(edge.target));
  const entityIds = new Set(edges.map(edge => edge.source));
  entityIds.add(`entity:${graph.rootEntityId}`);
  const entities = graph.nodes.filter(node => entityIds.has(node.id));
  return { page, totalPages, works, edges, entities, start: page * GRAPH_PAGE_SIZE + 1, end: page * GRAPH_PAGE_SIZE + works.length };
}

export function graphNodeHref(node: GraphNode, selection: GraphSelection): string {
  return node.kind === "work" ? `/works/${encodeURIComponent(node.recordId)}` : graphHref({ ...selection, entity: node.recordId });
}
