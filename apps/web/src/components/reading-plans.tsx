"use client";
import Link from "next/link";
import { useState } from "react";
import { useReviewQuery } from "@/lib/use-review-query";
import { usePlanOperation } from "@/lib/use-plan-operation";
import { categoryInfo } from "@/lib/catalogue";
import { completedShelfIds, routePreviewHref, type SavedPlan } from "@/lib/reading-plan-state";
import { reviewDate } from "@/lib/review-state";
import { useAuth } from "./auth-provider";
import { useShelf } from "./shelf-provider";
import { ErrorState } from "./common";
import { Icon } from "./icon";
import { PlanSummary, ReadingPlanView } from "./reading-plan-view";

export function ReadingPlans() {
  const auth = useAuth();
  const shelf = useShelf();
  const account = auth.status === "authenticated";
  const plans = useReviewQuery<{ items: SavedPlan[]; total: number }>(account ? "/api/v1/me/reading-plans" : null, auth.scope, auth.revision, JSON.stringify(completedShelfIds(shelf.entries)));
  const [deletion, setDeletion] = useState<{ id: string; ticket: number } | null>(null);
  const deleting = deletion && auth.scope.isCurrent(deletion.ticket) ? deletion.id : null;
  const remove = usePlanOperation<void>(`delete:${deleting ?? ""}`);
  const [notice, setNotice] = useState<{ message: string; ticket: number } | null>(null);

  async function confirmDelete(id: string) {
    if (!account || !auth.csrfToken || remove.busy || deleting !== id) return;
    const ticket = auth.revision;
    const result = await remove.perform({ url: `/api/v1/me/reading-plans/${encodeURIComponent(id)}`, method: "DELETE", headers: { "X-CSRF-Token": auth.csrfToken } });
    if (result !== null && auth.scope.isCurrent(ticket)) {
      setDeletion(null); setNotice({ message: "阅读计划已删除，书架中的阅读状态仍然保留。", ticket }); plans.retry();
    }
  }

  return <div className="container page-container plans-page"><div className="page-heading route-page-heading"><div><span className="eyebrow">YOUR READING JOURNEYS</span><h1>我的阅读计划</h1><p>保存出发时的书目依据，接续当下的阅读进度。</p></div><Link className="button button-secondary" href="/routes"><Icon name="compass" size={17} />探索阅读路线</Link></div>
    {!account ? <section className="plan-account-gate" aria-busy={auth.status === "loading"}><Icon name="shield" size={32} /><h2>{auth.status === "loading" ? "正在确认登录状态…" : auth.status === "unavailable" ? "暂时无法确认账户" : "登录后查看阅读计划"}</h2><p>保存的计划归属于你的账户。访客可以先浏览路线、选择目标并预览。</p>{auth.status === "unavailable" ? <button className="button button-secondary" type="button" onClick={() => void auth.refresh()}>重新检查登录状态</button> : auth.status === "guest" && <Link href="/account" className="button button-primary">前往登录</Link>}</section> : <>
      <div className="plans-toolbar"><p><strong>{auth.user?.displayName || auth.user?.username}</strong> 的计划 · {plans.data?.total ?? "—"} / 20 条</p><div><Link href="/shelf" className="text-link">管理书架进度<Icon name="arrow" size={15} /></Link><button type="button" className="inline-button" disabled={plans.loading || remove.busy} onClick={plans.retry}><Icon name="refresh" size={14} />刷新进度</button></div></div>
      {notice && auth.scope.isCurrent(notice.ticket) && <div className="plan-save-success" role="status"><Icon name="check" size={18} /><p>{notice.message}</p></div>}
      {remove.error && <div className="plan-action-error" role="alert"><p>{remove.error}</p></div>}
      {plans.error ? <ErrorState message={plans.error} retry={plans.retry} /> : plans.loading ? <div className="route-loading" aria-busy="true"><span className="spinner" /><p>正在读取当前账户的阅读计划…</p></div> : !plans.data?.items.length ? <div className="plan-empty"><Icon name="compass" size={36} /><h2>为下一段阅读留一个位置</h2><p>在路线页选择目标、核对条件并保存，计划就会出现在这里。</p><Link className="button button-primary" href="/routes">选择第一条路线<Icon name="arrow" size={16} /></Link></div> : <div className="saved-plan-list">{plans.data.items.map(saved => <article key={saved.id} className={`saved-plan-card ${saved.stale ? "saved-plan-stale" : ""}`} data-testid={`saved-plan-${saved.id}`}>
        <div className="saved-plan-heading"><div><span className="eyebrow">{categoryInfo(saved.plan.category)?.name} · {reviewDate(saved.createdAt)} 保存</span><h2>{saved.plan.routeTitle}</h2><p>目标：{saved.plan.steps.at(-1)?.work.chineseTitle || saved.plan.steps.at(-1)?.work.title}</p></div>{saved.stale && <span className="status-tag plan-stale-tag">资料已更新</span>}</div>
        {saved.stale && <div className="plan-stale-note"><Icon name="info" size={18} /><p>当前路线或来源已更新。下方保留保存时的书目与来源快照，进度来自当前账户书架；请重新预览以核对最新资料。</p></div>}
        <PlanSummary plan={saved.plan} />
        <details className="saved-plan-expanded"><summary>查看路线与进度<Icon name="chevron" size={14} /></summary><ReadingPlanView plan={saved.plan} historical={saved.stale} disabled={remove.busy} showProgress={false} idPrefix={saved.id} /></details>
        <div className="saved-plan-actions"><Link href={routePreviewHref(saved.plan)} className="text-link">{saved.stale ? "重新预览最新路线" : "打开路线并重新预览"}<Icon name="arrow" size={15} /></Link>
          {deleting === saved.id ? <div className="plan-delete-confirm" role="group" aria-label="确认删除计划"><span>删除这条计划？</span><button type="button" className="button button-small button-secondary" disabled={remove.busy} onClick={() => void confirmDelete(saved.id)}>{remove.busy ? "正在删除…" : "确认删除"}</button><button type="button" className="inline-button" disabled={remove.busy} onClick={() => { setDeletion(null); remove.clear(); }}>保留计划</button></div> : <button type="button" className="inline-button plan-delete-button" disabled={remove.busy} onClick={() => { remove.clear(); setDeletion({ id: saved.id, ticket: auth.revision }); }}><Icon name="trash" size={15} />删除计划</button>}
        </div>
      </article>)}</div>}
      <p className="route-footnote">计划保存书目与来源快照。阅读状态由账户书架更新；已有计划的内容不会随资料修订而被静默替换。</p>
    </>}
  </div>;
}
