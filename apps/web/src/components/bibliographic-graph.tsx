"use client";

import Link from "next/link";
import { useMemo, useState } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import { CATEGORIES, ROLE_LABELS, categoryInfo, safeExternalUrl } from "@/lib/catalogue";
import { graphHref, graphNodeHref, graphPage, readGraphSelection, validateGraph, type BibliographicGraph, type GraphNode, type GraphSelection } from "@/lib/graph-state";
import { useReviewQuery } from "@/lib/use-review-query";
import type { Entity } from "@/lib/types";
import { EmptyState, ErrorState } from "./common";
import { Icon } from "./icon";

const initialSelection: GraphSelection = { entity: "", category: "", depth: 2, limit: 20 };
const shorten = (value: string, length: number) => Array.from(value).length > length ? `${Array.from(value).slice(0, length - 1).join("")}…` : value;

function GraphDrawing({ graph, page, selection, selectEntity }: {
  graph: BibliographicGraph; page: number; selection: GraphSelection; selectEntity: (entity: string) => void;
}) {
  const slice = graphPage(graph, page);
  const rootId = `entity:${graph.rootEntityId}`;
  const root = slice.entities.find(node => node.id === rootId)!;
  const others = slice.entities.filter(node => node.id !== rootId);
  const height = Math.max(330, slice.works.length * 100 + 80, others.length * 84 + 80);
  const positions = new Map<string, { x: number; y: number }>();
  positions.set(root.id, { x: 24, y: Math.min(height / 2 - 36, 170) });
  slice.works.forEach((node, index) => positions.set(node.id, { x: 350, y: 58 + index * 100 }));
  others.forEach((node, index) => positions.set(node.id, { x: 676, y: 58 + index * 84 }));
  const drawNode = (node: GraphNode) => {
    const { x, y } = positions.get(node.id)!;
    const content = <>
      <rect x={x} y={y} width="238" height="70" rx="5" />
      <text x={x + 14} y={y + 18} className="graph-node-kind">{node.id === rootId ? "当前起点 · " : ""}{node.kind === "work" ? categoryInfo(node.category!)?.name : node.kind === "faction" ? "派系" : "人物"}</text>
      <text x={x + 14} y={y + 40} className="graph-node-name">{shorten(node.name, 14)}</text>
      <text x={x + 14} y={y + 57} className="graph-node-original">{shorten(node.englishName, 33)}</text>
    </>;
    if (node.id === rootId) return <g key={node.id} className="graph-node graph-node-root"><title>{node.name} · 当前起点</title>{content}</g>;
    return <a key={node.id} href={graphNodeHref(node, selection)} className={`graph-node graph-node-${node.kind}`} tabIndex={0}
      aria-label={node.kind === "work" ? `查看作品：${node.name}` : `以${node.name}为起点查看图谱`}
      onClick={node.kind === "work" ? undefined : event => { if (!event.ctrlKey && !event.metaKey && !event.shiftKey && event.button === 0) { event.preventDefault(); selectEntity(node.recordId); } }}>
      <title>{node.name} · {node.englishName}</title>{content}
    </a>;
  };
  return <div className="graph-canvas-scroll" tabIndex={0} role="region" aria-label="关系图画布，可横向和纵向滚动">
    <svg viewBox={`0 0 940 ${height}`} width="940" height={height} className="graph-canvas" role="group" aria-labelledby="bibliographic-graph-title bibliographic-graph-description">
      <title id="bibliographic-graph-title">{root.name}的作品关联图</title>
      <desc id="bibliographic-graph-description">左侧是当前人物或派系，中间是关联作品，右侧是同书收录的其他人物或派系。点击作品打开详情，点击其他人物或派系更换起点。全部关系与来源也列在下方。</desc>
      <text x="24" y="24" className="graph-column-label">人物／派系起点</text>
      <text x="350" y="24" className="graph-column-label">关联作品</text>
      {others.length > 0 && <text x="676" y="24" className="graph-column-label">同书人物／派系</text>}
      <g aria-hidden="true">{slice.edges.map(edge => {
        const from = positions.get(edge.source)!, to = positions.get(edge.target)!;
        const primary = edge.source === rootId;
        const startX = primary ? from.x + 238 : from.x;
        const endX = primary ? to.x : to.x + 238;
        const mid = (startX + endX) / 2;
        return <path key={edge.id} className={`graph-edge ${primary ? "graph-edge-root" : ""}`} d={`M${startX},${from.y + 35} C${mid},${from.y + 35} ${mid},${to.y + 35} ${endX},${to.y + 35}`}><title>{ROLE_LABELS[edge.role]}；{edge.evidenceIds.length} 项来源</title></path>;
      })}</g>
      {[root, ...slice.works, ...others].map(drawNode)}
    </svg>
  </div>;
}

function GraphResults({ graph, selection, selectEntity }: {
  graph: BibliographicGraph; selection: GraphSelection; selectEntity: (entity: string) => void;
}) {
  const [pageState, setPageState] = useState({ key: "", page: 0 });
  const key = `${graph.revision}:${graphHref(selection)}`;
  const slice = graphPage(graph, pageState.key === key ? pageState.page : 0);
  const nodes = new Map(graph.nodes.map(node => [node.id, node]));
  const sources = new Map(graph.sources.map(source => [source.id, source]));
  const root = nodes.get(`entity:${graph.rootEntityId}`)!;
  return <section className="graph-results" data-testid="bibliographic-graph" data-root-entity={graph.rootEntityId} aria-label={`${root.name}的书目关联`}>
    <div className="graph-results-heading"><div><span className="eyebrow">BIBLIOGRAPHIC CONNECTIONS</span><h2>从{root.name}出发</h2><p role="status">本次找到 {graph.counts.works} 部作品、{graph.counts.entities} 个人物与派系、{graph.counts.relations} 条有来源的关联。</p></div><Link href={`/catalog?entity=${encodeURIComponent(graph.rootEntityId)}${selection.category ? `&category=${selection.category}` : ""}`} className="text-link">在书库中查看<Icon name="arrow" size={16} /></Link></div>
    {graph.truncated && <div className="graph-truncation" role="status"><Icon name="info" size={18} /><p>当前结果达到显示上限，尚有作品或关联未显示。可以调高作品数量，或缩小世界背景范围。</p></div>}
    {!graph.counts.works ? <EmptyState title="这个起点还没有已收录的关联作品" message="目录会继续补充。可以更换人物、派系或世界背景查看现有关系。" action={false} /> : <>
      <div className="graph-visual-panel"><div className="graph-visual-toolbar"><span><i />起点关联 <i className="secondary" />同书关联</span><a className="text-link" href="#graph-evidence">跳至作品与来源<Icon name="arrow" size={14} /></a></div>
        <GraphDrawing graph={graph} page={slice.page} selection={selection} selectEntity={selectEntity} />
        <p className="graph-visual-note">点击作品查看详情，点击人物或派系继续探索。连线只表示书目关联；同书出现不表示盟友、敌对、相遇或同一事件。</p>
      </div>
      <div className="graph-pagination" aria-label="图谱作品分页"><span>当前展示第 {slice.start}–{slice.end} 部，共 {graph.counts.works} 部；图与下方依据同步分页。</span><div><button className="button button-secondary button-small" disabled={slice.page === 0} onClick={() => setPageState({ key, page: slice.page - 1 })}>上一组</button><span>{slice.page + 1} / {slice.totalPages}</span><button className="button button-secondary button-small" disabled={slice.page + 1 === slice.totalPages} onClick={() => setPageState({ key, page: slice.page + 1 })}>下一组</button></div></div>
      <div id="graph-evidence" className="graph-evidence"><div className="section-heading"><div><span className="eyebrow">FOLLOW THE EVIDENCE</span><h2>作品与关联依据</h2><p>每条关系保留原有角色标记与出处，来源日期以收录时的核对记录为准。</p></div></div>
        <div className="graph-work-list">{slice.works.map(work => <article className="graph-work-card" key={work.id} data-testid={`graph-work-${work.recordId}`}>
          <div className="graph-work-heading"><div><span className="eyebrow">{categoryInfo(work.category!)?.name}</span><h3><Link href={graphNodeHref(work, selection)}>{work.name}</Link></h3>{work.name !== work.englishName && <p>{work.englishName}</p>}</div><Link className="text-link" href={graphNodeHref(work, selection)}>作品详情<Icon name="arrow" size={15} /></Link></div>
          <div className="graph-work-status">{work.chineseTitleStatus === "working" && <span className="status-tag">中文名为参考译名</span>}<span className={`status-tag ${work.verifiedChinese ? "verified" : ""}`}>{work.verifiedChinese ? "中文译本已核实" : "中文译本待核实"}</span></div>
          <ul className="graph-relation-list">{slice.edges.filter(edge => edge.target === work.id).map(edge => {
            const entity = nodes.get(edge.source)!;
            return <li key={edge.id}><div className="graph-relation-name"><Icon name={entity.kind === "faction" ? "shield" : "compass"} size={17} />{entity.id === root.id ? <strong>{entity.name}<span>当前起点</span></strong> : <button className="inline-button" onClick={() => selectEntity(entity.recordId)} aria-label={`以${entity.name}为起点查看图谱`}>{entity.name}<Icon name="arrow" size={12} /></button>}<span className="entity-role">{ROLE_LABELS[edge.role]}</span></div><ul className="graph-relation-sources">{edge.evidenceIds.map(id => {
              const source = sources.get(id)!; const url = safeExternalUrl(source.url);
              return <li key={id}>{url ? <a href={url} target="_blank" rel="noopener noreferrer" aria-label={`查看依据：${source.title}`}>{source.title}<Icon name="external" size={12} /></a> : <span>{source.title}</span>}<small>{source.sourceType === "publisher" ? "出版方" : source.sourceType === "official" ? "官方来源" : "授权零售渠道"} · 核对于 {source.checkedAt}</small></li>;
            })}</ul></li>;
          })}</ul>
        </article>)}</div>
      </div>
    </>}
  </section>;
}

export function BibliographicGraphExplorer() {
  const params = useSearchParams(); const router = useRouter(); const query = params.toString();
  const parsed = useMemo(() => {
    try { return { selection: readGraphSelection(new URLSearchParams(query)), error: null }; }
    catch (error) { return { selection: initialSelection, error: error instanceof Error ? error.message : "图谱链接无效。" }; }
  }, [query]);
  // Local selection changes hide old graph data immediately, before navigation completes.
  const [pendingSelection, setPendingSelection] = useState<{ query: string; selection: GraphSelection } | null>(null);
  const pending = pendingSelection?.query === query ? pendingSelection : null;
  const selection = pending?.selection ?? parsed.selection;
  const inputError = pending ? null : parsed.error;
  const changeSelection = (next: GraphSelection) => { setPendingSelection({ query, selection: next }); router.replace(graphHref(next), { scroll: false }); };
  const entities = useReviewQuery<{ items: Entity[] }>(`/api/v1/entities${selection.category ? `?category=${selection.category}` : ""}`);
  const request = selection.entity && !inputError ? graphHref(selection, true) : null;
  const received = useReviewQuery<unknown>(request);
  const checked = useMemo(() => {
    if (!received.data) return { graph: null, error: null };
    try { return { graph: validateGraph(received.data, selection), error: null }; }
    catch (error) { return { graph: null, error: error instanceof Error ? error.message : "图谱关系无法核对。" }; }
  }, [received.data, selection]);
  const error = inputError ?? received.error ?? checked.error;
  const selectEntity = (entity: string) => changeSelection({ ...selection, entity });

  return <div className="container page-container graph-page">
    <div className="page-heading"><div><span className="eyebrow">EXPLORE THE CONNECTIONS</span><h1>沿着线索，找到故事</h1><p>从人物或派系出发，看见关联作品与同书线索，并追溯每条关系的来源。</p></div></div>
    <div className="graph-intro"><Icon name="compass" size={28} /><div><h2>书目图谱</h2><p>先选择一个起点。展开同书人物与派系，可以继续发现相关作品；每一步都保留出处。</p></div><Link className="text-link" href="/routes">寻找阅读顺序<Icon name="arrow" size={16} /></Link></div>
    <div className="graph-filters" role="group" aria-label="图谱筛选">
      <div><label htmlFor="graph-category">世界背景</label><select id="graph-category" value={selection.category} onChange={event => changeSelection({ ...selection, category: event.target.value, entity: "" })}><option value="">全部世界</option>{CATEGORIES.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></div>
      <div><label htmlFor="graph-entity">人物或派系起点</label><select id="graph-entity" value={selection.entity} disabled={entities.loading || Boolean(entities.error)} onChange={event => selectEntity(event.target.value)}><option value="">请选择一个起点</option>{selection.entity && !entities.data?.items.some(item => item.id === selection.entity) && <option value={selection.entity}>指定人物或派系</option>}{["character", "faction"].map(kind => <optgroup key={kind} label={kind === "character" ? "人物" : "派系"}>{entities.data?.items.filter(item => item.type === kind).map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</optgroup>)}</select></div>
      <div><label htmlFor="graph-depth">展开范围</label><select id="graph-depth" value={selection.depth} onChange={event => changeSelection({ ...selection, depth: Number(event.target.value) as 1 | 2 })}><option value="1">仅关联作品</option><option value="2">含同书人物与派系</option></select></div>
      <div><label htmlFor="graph-limit">最多显示作品</label><select id="graph-limit" value={selection.limit} onChange={event => changeSelection({ ...selection, limit: Number(event.target.value) })}>{![10, 20, 40].includes(selection.limit) && <option value={selection.limit}>{selection.limit} 部</option>}{[10, 20, 40].map(limit => <option key={limit} value={limit}>{limit} 部</option>)}</select></div>
    </div>
    {entities.error && <p className="inline-error">人物与派系列表暂时无法读取。<button className="inline-button" type="button" onClick={entities.retry}>重试</button></p>}
    {error ? <ErrorState message={error} retry={inputError ? () => changeSelection(initialSelection) : received.retry} /> : !selection.entity ? <EmptyState title="选择一个人物或派系作为起点" message="也可以从作品详情中的“查看书目图谱”进入，接着追踪已有的书目线索。" action={false} /> : received.loading ? <div className="graph-loading" aria-busy="true" role="status"><span className="spinner" /><p>正在读取关联作品与来源…</p></div> : checked.graph ? <GraphResults graph={checked.graph} selection={selection} selectEntity={selectEntity} /> : null}
    <p className="graph-footnote">当前图谱来自已收录的书目与来源记录，覆盖范围会继续补充。中文参考译名、核实中文版本与站内全文是分别记录的状态。</p>
  </div>;
}
