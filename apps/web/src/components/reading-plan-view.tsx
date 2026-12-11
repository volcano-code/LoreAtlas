"use client";
import Link from "next/link";
import { categoryInfo, KIND_LABELS, safeExternalUrl } from "@/lib/catalogue";
import { ORDER_LABELS, PLAN_LABELS, STEP_LABELS, type PlanPreview, type RouteStep, type PlanStepState } from "@/lib/reading-plan-state";
import type { Source } from "@/lib/types";
import type { ReadingStatus } from "@/lib/shelf-store";
import { BookCover } from "./art";
import { Icon } from "./icon";
import { useShelf } from "./shelf-provider";

export function RouteSources({ sources, historical = false }: { sources: Source[]; historical?: boolean }) {
  return <details className="route-sources"><summary>{historical ? "保存时的来源记录" : "核对来源记录"} · {sources.length} 项</summary>
    <p className="route-source-note">来源用于核对书目与顺序依据，中文版本及全文权限分别记录。</p>
    <ul>{sources.map(source => {
      const url = safeExternalUrl(source.url);
      return <li key={source.id}>{url ? <a href={url} target="_blank" rel="noopener noreferrer">{source.title}<Icon name="external" size={13} /></a> : <strong>{source.title}</strong>}<span>资料核查日期 {source.checkedAt}</span>{source.notes && <p>{source.notes}</p>}</li>;
    })}</ul>
  </details>;
}

export function RouteTimeline({ steps, disabled = false, historical = false, idPrefix = "route" }: {
  steps: (RouteStep & { state?: PlanStepState })[]; disabled?: boolean; historical?: boolean; idPrefix?: string;
}) {
  const shelf = useShelf();
  return <ol className="route-timeline">{steps.map(step => {
    const entry = shelf.entries.find(item => item.id === step.work.id);
    const inputId = `${idPrefix}-status-${step.work.id}-${step.position}`;
    return <li className={`route-step route-step-${step.state ?? "pending"}`} key={step.work.id} data-work-id={step.work.id}>
      <span className="route-position" aria-label={`第 ${step.position} 步`}>{String(step.position).padStart(2, "0")}</span>
      <Link href={`/works/${encodeURIComponent(step.work.id)}`} className="route-book-cover" aria-label={`查看 ${step.work.title}`}><BookCover category={step.work.category} title={step.work.title} /></Link>
      <div className="route-step-body">
        <div className="route-step-kicker"><span>{KIND_LABELS[step.work.kind] ?? "书目记录"} · {step.work.author}</span>{step.state && <span className={`status-tag plan-step-tag-${step.state}`}>{STEP_LABELS[step.state]}</span>}</div>
        <h3><Link href={`/works/${encodeURIComponent(step.work.id)}`}>{step.work.chineseTitle || step.work.title}</Link></h3>
        {step.work.chineseTitle && <p className="original-title">{step.work.title}</p>}
        <p className="route-step-reason">{step.reason}</p>
        <div className="route-step-meta"><span className={`status-tag ${step.work.verifiedChinese ? "verified" : ""}`}>{step.work.verifiedChinese ? "已核实中文译本" : "中文译本待核"}</span>{step.work.chineseTitleStatus === "working" && <span className="route-working-title">中文名为参考译名</span>}<span>{step.evidenceIds.length} 项关联依据</span></div>
        <div className="route-step-actions"><Link className="text-link" href={`/works/${encodeURIComponent(step.work.id)}`}>书目与版本<Icon name="arrow" size={14} /></Link>
          {!historical && <div className="route-shelf-state"><label htmlFor={inputId}>书架状态</label><select id={inputId} value={entry?.status ?? ""} disabled={disabled || !shelf.ready || shelf.busy} onChange={event => { if (event.target.value) void shelf.saveStatus(step.work, event.target.value as ReadingStatus); }}>
            <option value="" disabled>未加入书架</option><option value="want">想读</option><option value="reading">在读</option><option value="read">已读</option>
          </select></div>}
        </div>
      </div>
    </li>;
  })}</ol>;
}

export function PlanSummary({ plan }: { plan: PlanPreview }) {
  return <div className={`plan-progress plan-progress-${plan.status}`}>
    <div className="plan-progress-heading"><span className="eyebrow">READING PROGRESS</span><span className={`status-tag plan-status-${plan.status}`}>{PLAN_LABELS[plan.status]}</span></div>
    <div className="plan-progress-count"><strong>{plan.completedCount}<small> / {plan.totalSteps}</small></strong><span>部作品已读</span></div>
    <progress value={plan.completedCount} max={plan.totalSteps} aria-label={`阅读进度：${plan.completedCount} / ${plan.totalSteps} 部已读`} />
    {plan.status === "ready" && <p>下一步：{plan.steps.find(step => step.work.id === plan.nextWorkId)?.work.chineseTitle || plan.steps.find(step => step.work.id === plan.nextWorkId)?.work.title}</p>}
    {plan.status === "completed" && <p>这条目标路线中的作品已全部读完，可以开启下一段阅读。</p>}
    {plan.status === "blocked" && <p>尚有 {plan.blockers.length} 部未读作品的中文版本未核实。全部步骤均保留，请调整条件或等待资料补充。</p>}
  </div>;
}

export function ReadingPlanView({ plan, historical = false, disabled = false, showProgress = true, idPrefix = "preview" }: { plan: PlanPreview; historical?: boolean; disabled?: boolean; showProgress?: boolean; idPrefix?: string }) {
  return <div className="reading-plan-view" data-testid="reading-plan-view">
    <div className="route-order-note"><Icon name="info" size={18} /><div><strong>{ORDER_LABELS[plan.orderBasis]}</strong><p>{plan.orderExplanation}</p><p>{categoryInfo(plan.category)?.name} · {plan.chineseOnly ? "未读步骤要求已核实中文译本" : "保留未核实中文译本的作品"} · 站内不提供小说全文</p></div></div>
    {showProgress && <PlanSummary plan={plan} />}
    {plan.blockers.length > 0 && <section className="plan-blockers" aria-label="版本缺口"><h3>需要先处理的版本信息</h3><ul>{plan.blockers.map(blocker => <li key={blocker.workId}><strong>{plan.steps.find(step => step.work.id === blocker.workId)?.work.chineseTitle || plan.steps.find(step => step.work.id === blocker.workId)?.work.title || blocker.workId}</strong><span>{blocker.code === "CHINESE_EDITION_UNVERIFIED" ? "尚未核实中文译本" : blocker.message}</span></li>)}</ul></section>}
    {plan.warnings.length > 0 && <div className="result-warnings" role="status">{plan.warnings.map((warning, index) => <p key={index}><Icon name="info" size={15} />{warning}</p>)}</div>}
    <RouteTimeline steps={plan.steps} disabled={disabled} historical={historical} idPrefix={idPrefix} />
    <RouteSources sources={plan.sources} historical={historical} />
  </div>;
}
