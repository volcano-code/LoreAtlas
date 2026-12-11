"use client";
import Link from "next/link";
import { useState, type FormEvent } from "react";
import { useSearchParams } from "next/navigation";
import { useReviewQuery } from "@/lib/use-review-query";
import { usePlanOperation } from "@/lib/use-plan-operation";
import { categoryInfo } from "@/lib/catalogue";
import { completedShelfIds, planSelectionKey, previewRequest, savePlanRequest, validatePlanPreview, ORDER_LABELS, type PlanPreview, type RouteDetail, type SavePlanResult } from "@/lib/reading-plan-state";
import { useAuth } from "./auth-provider";
import { useShelf } from "./shelf-provider";
import { ErrorState } from "./common";
import { Icon } from "./icon";
import { ReadingPlanView, RouteSources, RouteTimeline } from "./reading-plan-view";

export function ReadingRouteDetail({ id }: { id: string }) {
  const route = useReviewQuery<RouteDetail>(`/api/v1/reading-routes/${encodeURIComponent(id)}`);
  return <div className="container page-container route-detail-page"><nav className="breadcrumb" aria-label="面包屑"><Link href="/routes">阅读路线</Link><Icon name="chevron" size={12} /><span>路线详情</span></nav>
    {route.error ? <ErrorState message={route.error} retry={route.retry} /> : !route.data ? <div className="route-loading" aria-busy="true"><span className="spinner" /><p>正在打开阅读路线…</p></div> : <RoutePlanner key={`${route.data.id}:${route.data.revision}`} route={route.data} reload={route.retry} />}
  </div>;
}

function RoutePlanner({ route, reload }: { route: RouteDetail; reload: () => void }) {
  const auth = useAuth();
  const shelf = useShelf();
  const params = useSearchParams();
  const target = params.get("target");
  const [targetWorkId, setTargetWorkId] = useState(target ? route.steps.some(step => step.work.id === target) ? target : "" : route.steps.at(-1)?.work.id ?? "");
  const [chineseOnly, setChineseOnly] = useState(params.get("chineseOnly") === "true");
  const account = auth.status === "authenticated";
  const selectionKey = `${route.revision}:${planSelectionKey({ routeId: route.id, targetWorkId, chineseOnly, completedIds: completedShelfIds(shelf.entries) })}`;
  const preview = usePlanOperation<PlanPreview>(selectionKey);
  const save = usePlanOperation<SavePlanResult>(`${selectionKey}:${preview.data?.revision ?? ""}`);
  const canPreview = Boolean(targetWorkId) && shelf.ready && !shelf.busy && !shelf.error && (account ? Boolean(auth.csrfToken) : auth.status === "guest");
  const busy = preview.busy || save.busy;

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!canPreview || busy) return;
    save.clear();
    await preview.perform(previewRequest({ routeId: route.id, targetWorkId, chineseOnly, account, csrfToken: auth.csrfToken, guestEntries: shelf.entries }), validatePlanPreview);
  }

  return <>
    <div className="page-heading route-page-heading"><div><span className="eyebrow">{categoryInfo(route.category)?.english}</span><h1>{route.title}</h1><p>{route.summary}</p></div><Link className="text-link" href="/plans">我的阅读计划<Icon name="arrow" size={16} /></Link></div>
    <div className="route-planner-layout">
      <aside className="route-planner-panel"><div className="panel-title"><Icon name="compass" size={23} /><h2>规划这一段阅读</h2></div>
        <form onSubmit={submit}><label htmlFor="route-target">希望读到哪一部？</label><select id="route-target" value={targetWorkId} onChange={event => setTargetWorkId(event.target.value)} disabled={busy}>{!targetWorkId && <option value="">请选择当前路线中的作品</option>}{route.steps.map(step => <option key={step.work.id} value={step.work.id}>{step.position}. {step.work.chineseTitle || step.work.title}</option>)}</select>
          {target && !route.steps.some(step => step.work.id === target) && <p className="inline-error">原计划的目标已不在当前路线中，请重新选择。</p>}
          <p className="route-form-help">预览会保留从起点到目标的全部步骤，目标之后的作品不加入本次计划。</p>
          <label className="checkbox-label route-chinese-check"><input type="checkbox" checked={chineseOnly} onChange={event => setChineseOnly(event.target.checked)} disabled={busy} /><span>未读步骤仅使用已核实中文译本</span></label>
          <div className="route-progress-source"><Icon name="bookmark" size={17} /><p>{account ? "已读进度从当前账户书架读取。" : auth.status === "guest" ? "已读进度来自本机书架，仅保存在这个浏览器。" : "正在确认账户与书架状态。"}修改书架状态后，请重新预览。</p></div>
          <button type="submit" className="button button-primary full-width" disabled={!canPreview || busy}>{preview.busy ? <span className="spinner" /> : <Icon name="compass" size={18} />}{preview.busy ? "正在核对路线…" : "预览阅读计划"}</button>
          {auth.status === "unavailable" && <p className="inline-error">暂时无法确认账户。<button type="button" className="inline-button" onClick={() => void auth.refresh()}>重新检查</button></p>}
          {shelf.error && <p className="inline-error">{shelf.error}<button className="inline-button" type="button" onClick={shelf.retry}>重新读取书架</button></p>}
        </form>
        <div className="route-panel-note"><h3>{ORDER_LABELS[route.orderBasis]}</h3><p>{route.orderExplanation}</p><button type="button" className="inline-button" disabled={busy} onClick={reload}>重新读取路线与来源</button></div>
      </aside>
      <section className="route-plan-content" aria-label="阅读计划预览" aria-live="polite">
        {preview.error && <div className="plan-action-error" role="alert"><Icon name="info" size={18} /><p>{preview.error}</p></div>}
        {preview.busy ? <div className="route-loading" aria-busy="true"><span className="spinner" /><p>正在核对目标、版本与已读进度…</p></div> : preview.data ? <>
          <div className="route-result-heading"><div><span className="eyebrow">YOUR READING PLAN</span><h2>这一次，读到这里</h2></div><span>{preview.data.totalSteps} 个步骤</span></div>
          <ReadingPlanView plan={preview.data} disabled={busy} />
          <div className="route-save-panel"><div><h3>{preview.data.status === "blocked" ? "先处理版本缺口" : "把这一段阅读留下"}</h3><p>{preview.data.status === "blocked" ? "可以调整中文条件后重新预览；系统会保留所有步骤。" : account ? "保存路线与来源快照，之后可在「我的阅读计划」查看进度。" : "登录后可保存到你的账户，跨设备继续阅读。"}</p></div>
            {account ? <button type="button" className="button button-primary" disabled={busy || preview.data.status === "blocked" || !auth.csrfToken} onClick={() => { if (preview.data) void save.perform(savePlanRequest(preview.data, auth.csrfToken)); }}>{save.busy ? <span className="spinner" /> : <Icon name="bookmark" size={17} />}{save.busy ? "正在保存…" : "保存阅读计划"}</button> : <Link href="/account" className="button button-secondary">登录后保存<Icon name="arrow" size={16} /></Link>}
          </div>
          {save.error && <div className="plan-action-error" role="alert"><Icon name="info" size={18} /><p>{save.error}</p></div>}
          {save.data && <div className="plan-save-success" role="status"><Icon name="check" size={20} /><div><strong>{save.data.created ? "阅读计划已保存" : "这条阅读计划已经保存"}</strong><p>{save.data.created ? "书架中的阅读状态会用于更新计划进度。" : "相同路线、目标、条件与版本不会重复创建。"}</p></div><Link className="text-link" href="/plans">查看我的计划<Icon name="arrow" size={16} /></Link></div>}
        </> : !preview.busy && <><div className="route-result-heading"><div><span className="eyebrow">ROUTE OVERVIEW</span><h2>路线中的作品</h2></div><span>{route.stepCount} 个步骤</span></div><p className="route-overview-note">设置左侧条件并预览，即可核对这段路线的版本缺口与下一步。</p><RouteTimeline steps={route.steps} disabled={busy} /><RouteSources sources={route.sources} /></>}
      </section>
    </div>
  </>;
}
