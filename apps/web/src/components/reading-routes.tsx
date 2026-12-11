"use client";
import Link from "next/link";
import { useState } from "react";
import { useSearchParams } from "next/navigation";
import { CATEGORIES, categoryInfo } from "@/lib/catalogue";
import { useReviewQuery } from "@/lib/use-review-query";
import { ORDER_LABELS, type RouteSummary } from "@/lib/reading-plan-state";
import type { Entity } from "@/lib/types";
import { Icon } from "./icon";
import { EmptyState, ErrorState } from "./common";

export function ReadingRoutes() {
  const params = useSearchParams();
  const [category, setCategory] = useState(CATEGORIES.some(item => item.id === params.get("category")) ? params.get("category")! : "");
  const [entity, setEntity] = useState(params.get("entity") ?? "");
  const filters = new URLSearchParams();
  if (category) filters.set("category", category);
  if (entity) filters.set("entity", entity);
  const routes = useReviewQuery<{ items: RouteSummary[]; total: number }>(`/api/v1/reading-routes${filters.size ? `?${filters}` : ""}`);
  const entities = useReviewQuery<{ items: Entity[] }>(`/api/v1/entities${category ? `?category=${encodeURIComponent(category)}` : ""}`);

  return <div className="container page-container routes-page">
    <div className="page-heading route-page-heading"><div><span className="eyebrow">FOLLOW THE STORY</span><h1>循着故事，依次出发</h1><p>从人物、派系或系列找到阅读路线。每一步保留书目与顺序依据，让阅读有迹可循。</p></div><Link className="button button-secondary" href="/plans"><Icon name="bookmark" size={17} />我的阅读计划</Link></div>
    <div className="route-intro"><Icon name="compass" size={28} /><div><h2>先选一条路线，再决定读到哪里</h2><p>路线按已注明的系列编号、合集顺序或编辑建议整理。你可以选择目标作品、核对中文版本，并接续书架中的已读进度。</p></div><span className="route-intro-seal">有源可查<br />有序可循</span></div>
    <div className="route-filters" role="group" aria-label="阅读路线筛选"><div><label htmlFor="route-category">世界背景</label><select id="route-category" value={category} onChange={event => { setCategory(event.target.value); setEntity(""); }}><option value="">全部世界</option>{CATEGORIES.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></div><div><label htmlFor="route-entity">人物或派系</label><select id="route-entity" value={entity} disabled={entities.loading || Boolean(entities.error)} onChange={event => setEntity(event.target.value)}><option value="">全部主题</option>{entity && !entities.data?.items.some(item => item.id === entity) && <option value={entity}>指定主题</option>}{entities.data?.items.map(item => <option key={item.id} value={item.id}>{item.name}</option>)}</select></div><span>{routes.loading ? "正在读取路线…" : routes.data ? `${routes.data.total} 条阅读路线` : ""}</span></div>
    {entities.error && <p className="inline-error">人物筛选暂时无法读取。<button className="inline-button" type="button" onClick={entities.retry}>重试</button></p>}
    {routes.error ? <ErrorState message={routes.error} retry={routes.retry} /> : routes.loading ? <div className="route-loading" aria-busy="true"><span className="spinner" /><p>正在核对路线与书目来源…</p></div> : !routes.data?.items.length ? <EmptyState title="这个主题还没有整理好的路线" message="可以切换世界背景或人物，也可以通过推荐页先找到相关作品。" action={false} /> : <div className="route-grid">{routes.data.items.map(route => <article className="route-card" key={route.id} data-testid={`route-${route.id}`}>
      <div className={`route-card-heading route-world-${route.category}`}><span className="eyebrow">{categoryInfo(route.category)?.english}</span><Icon name="compass" size={29} /></div>
      <div className="route-card-body"><span className="route-basis">{ORDER_LABELS[route.orderBasis]}</span><h2><Link href={`/routes/${encodeURIComponent(route.id)}`}>{route.title}</Link></h2><p>{route.summary}</p><div className="route-topics">{route.entityIds.map(id => <span key={id}>{entities.data?.items.find(item => item.id === id)?.name ?? id}</span>)}</div><div className="route-card-bottom"><span>{route.stepCount} 个阅读步骤</span>{route.available ? <Link className="text-link" href={`/routes/${encodeURIComponent(route.id)}`}>查看路线<Icon name="arrow" size={16} /></Link> : <span className="status-tag">暂不可用</span>}</div>{!route.available && <p className="route-unavailable">{route.unavailableReason || "引用的书目或来源需要重新核对。"}</p>}</div>
    </article>)}</div>}
    <p className="route-footnote">这是一组持续整理的阅读建议，尚未覆盖所有战锤小说。顺序依据会单独标注，不代表统一的剧情年代顺序。</p>
  </div>;
}
