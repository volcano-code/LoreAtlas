"use client";
import Link from "next/link";
import { useRouter, useSearchParams } from "next/navigation";
import { useEffect, useState, type FormEvent } from "react";
import { CATEGORIES, buildCatalogueUrl, categoryInfo } from "@/lib/catalogue";
import { useApi } from "@/lib/use-api";
import type { Entity, WorkPage } from "@/lib/types";
import { Icon } from "./icon";
import { ErrorState, LoadingCards, EmptyState } from "./common";
import { WorkCard } from "./work-card";
const PAGE_SIZE = 12;
export function Catalogue() {
  const params = useSearchParams(); const router = useRouter();
  const category = params.get("category") ?? ""; const q = params.get("q") ?? ""; const entity = params.get("entity") ?? "";
  const urlChineseOnly = params.get("chineseOnly") === "true";
  // A controlled checkbox must acknowledge its input synchronously. Router
  // navigation commits later; reading only searchParams would visibly revert
  // the native check until that commit. URL changes still restore back/reload.
  const [chineseOnly, setChineseOnly] = useState(urlChineseOnly);
  useEffect(() => setChineseOnly(urlChineseOnly), [urlChineseOnly]);
  const rawOffset = Number(params.get("offset") ?? "0"); const offset = Number.isFinite(rawOffset) && rawOffset > 0 ? Math.floor(rawOffset) : 0;
  const [query, setQuery] = useState(q); useEffect(() => setQuery(q), [q]);
  const apiParams = new URLSearchParams({ limit: String(PAGE_SIZE), offset: String(offset) });
  if (category) apiParams.set("category", category); if (q) apiParams.set("q", q); if (entity) apiParams.set("entity", entity); if (chineseOnly) apiParams.set("chineseOnly", "true");
  const works = useApi<WorkPage>(`/api/v1/works?${apiParams}`);
  const entities = useApi<{ items: Entity[] }>(`/api/v1/entities${category ? `?category=${encodeURIComponent(category)}` : ""}`);
  const update = (change: Partial<{ q: string; category: string; entity: string; chineseOnly: boolean; offset: number }>) => {
    if (change.chineseOnly !== undefined) setChineseOnly(change.chineseOnly);
    router.push(buildCatalogueUrl({ q, category, entity, chineseOnly, offset: 0, ...change }), { scroll: false });
  };
  const search = (e: FormEvent) => { e.preventDefault(); update({ q: query }); };
  const activeCount = Number(Boolean(category)) + Number(Boolean(q)) + Number(Boolean(entity)) + Number(chineseOnly);
  return <div className="container page-container"><div className="page-heading"><span className="eyebrow">THE READING ARCHIVE</span><h1>{categoryInfo(category)?.name ?? "探索书库"}</h1><p>从一个世界、一位人物或一支派系，寻找你的下一段阅读。</p></div>
    <div className="catalog-layout"><aside className="filter-panel"><div className="filter-heading"><h2>筛选档案</h2>{activeCount > 0 && <Link href="/catalog">重置</Link>}</div><fieldset><legend>世界背景</legend><button onClick={() => update({ category: "", entity: "" })} className={`filter-option ${!category ? "selected" : ""}`}>全部世界<span>ALL</span></button>{CATEGORIES.map(c => <button key={c.id} onClick={() => update({ category: c.id, entity: "" })} className={`filter-option ${category === c.id ? "selected" : ""}`}>{c.name}<span>{c.roman}</span></button>)}</fieldset><fieldset><legend>人物与派系</legend><label htmlFor="entity-filter" className="sr-only">人物或派系</label><select id="entity-filter" value={entity} disabled={entities.loading || Boolean(entities.error)} onChange={e => update({ entity: e.target.value })}><option value="">全部人物与派系</option>{entities.data?.items.map(item => <option value={item.id} key={item.id}>{item.name} · {item.type === "character" ? "人物" : "派系"}</option>)}</select>{entities.error && <button className="inline-button filter-error" onClick={entities.retry}>关联筛选加载失败，重试</button>}</fieldset><fieldset><legend>中文版本</legend><label className="checkbox-label"><input type="checkbox" checked={chineseOnly} onChange={e => update({ chineseOnly: e.target.checked })} /><span>仅显示已核实中文译本</span></label><p className="field-hint">中文参考译名不代表已有正式中文版本。</p></fieldset><div className="filter-note"><Icon name="info" size={17} /><p>书库持续整理中。书目、译本与站内全文分别记录。</p></div></aside>
    <section className="catalog-results" aria-label="作品搜索结果"><form className="catalog-search" onSubmit={search}><Icon name="search" /><label className="sr-only" htmlFor="catalog-search">搜索书名、作者、人物或派系</label><input id="catalog-search" value={query} maxLength={200} onChange={e => setQuery(e.target.value)} placeholder="搜索书名、作者、人物或派系…" /><button className="button button-primary" type="submit">搜索</button></form><div className="results-toolbar"><span aria-live="polite">{works.loading ? "正在检索档案…" : works.data ? <>找到 <strong>{works.data.total}</strong> 部作品</> : "书目结果"}</span><span>按书目顺序排列</span></div>
    {activeCount > 0 && <div className="active-filters">{q && <button onClick={() => update({ q: "" })}>“{q}”<Icon name="close" size={13} /></button>}{category && <button onClick={() => update({ category: "", entity: "" })}>{categoryInfo(category)?.name ?? category}<Icon name="close" size={13} /></button>}{entity && <button onClick={() => update({ entity: "" })}>{entities.data?.items.find(x => x.id === entity)?.name ?? entity}<Icon name="close" size={13} /></button>}{chineseOnly && <button onClick={() => update({ chineseOnly: false })}>中文译本已核实<Icon name="close" size={13} /></button>}</div>}
    {works.loading ? <LoadingCards count={6} /> : works.error ? <ErrorState message={works.error} retry={works.retry} /> : !works.data?.items.length ? <EmptyState /> : <><div className="book-grid catalog-book-grid">{works.data.items.map(work => <WorkCard key={work.id} work={work} />)}</div><div className="pagination"><button className="button button-secondary" disabled={offset === 0} onClick={() => update({ offset: Math.max(0, offset - PAGE_SIZE) })}>上一页</button><span>第 {Math.floor(offset / PAGE_SIZE) + 1} / {Math.ceil(works.data.total / PAGE_SIZE)} 页</span><button className="button button-secondary" disabled={offset + PAGE_SIZE >= works.data.total} onClick={() => update({ offset: offset + PAGE_SIZE })}>下一页</button></div></>}
    </section></div></div>;
}
