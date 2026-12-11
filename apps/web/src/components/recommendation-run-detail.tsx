"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { useState } from "react";
import { categoryInfo } from "@/lib/catalogue";
import { reviewDate } from "@/lib/review-state";
import { TRACE_ACTIONS, TRACE_STATUSES, RECOMMENDATION_STRATEGIES } from "@/lib/recommendation-state";
import { isRunTerminal, runErrorMessage, RUN_STATUS_LABELS, type RunEvent } from "@/lib/run-state";
import { useRecommendationRun, useRunMutation } from "@/lib/use-recommendation-run";
import { useAuth } from "./auth-provider";
import { ErrorState } from "./common";
import { Icon } from "./icon";
import { RunAccountGate, RunStatusBadge } from "./recommendation-runs";
import { RecommendationResult } from "./recommendation-result";

function eventView(event: RunEvent) {
  if (event.type === "accepted") return { title: "已接收推荐请求", text: "请求和本次已读排除条件已保存，等待可用执行位置。", label: "已记录" };
  if (event.type === "started") return { title: "开始执行推荐", text: "服务端已领取本次任务。", label: "已记录" };
  if (event.type === "terminal") return { title: RUN_STATUS_LABELS[event.data.status], text: event.data.error ? runErrorMessage(event.data.error) : (event.data.status === "succeeded" ? "工作流已返回结果。候选数量、提醒与实际模型调用见下方记录。" : event.data.status === "cancelled" ? "本次任务已停止；已经完成的读取或模型调用不会被撤销。" : "本次执行已结束。"), label: "终态" };
  return { title: TRACE_ACTIONS[event.data.action] ?? event.data.action, text: event.data.detail, label: `${TRACE_STATUSES[event.data.status] ?? event.data.status} · ${event.data.elapsedMs} ms` };
}

export function RecommendationRunDetail({ id }: { id: string }) {
  const auth = useAuth(), router = useRouter();
  const query = useRecommendationRun(id), action = useRunMutation(id);
  const [confirm, setConfirm] = useState<{ ticket: number; id: string } | null>(null);
  const confirming = confirm?.id === id && auth.scope.isCurrent(confirm.ticket);
  const account = auth.status === "authenticated", run = query.run;
  const terminal = !!run && isRunTerminal(run.status);
  const cancel = async () => { if (await action.perform("cancel")) query.retry(); };
  const remove = async () => {
    if (!confirming) return;
    const ticket = auth.revision;
    if (await action.perform("delete") && auth.scope.isCurrent(ticket)) router.replace("/runs");
  };
  const connectionText = query.connection === "complete" ? "已读取完整执行记录"
    : query.connection === "live" ? "正在接收真实执行进度"
      : query.connection === "reconnecting" ? "正在从上次记录的位置续接…"
        : query.connection === "paused" ? "进度连接已暂停" : "正在连接执行记录…";

  return <div className="container page-container run-detail-page">
    <nav className="breadcrumb" aria-label="面包屑"><Link href="/runs">我的运行记录</Link><Icon name="chevron" size={12} /><span>执行详情</span></nav>
    <div className="page-heading"><span className="eyebrow">A TRACEABLE READING SEARCH</span><h1>推荐运行详情</h1><p>查看已保存的检索动作与结果，接续上次的阅读探索。</p></div>
    {!account ? <RunAccountGate /> : !run ? query.error ? <ErrorState message={query.error} retry={query.retry} /> : <div className="route-loading" aria-busy="true"><span className="spinner" /><p>正在读取运行记录…</p></div> : <>
      <section className="run-overview" aria-label="运行状态" data-testid="run-overview">
        <div className="run-overview-heading"><div><span className="eyebrow">{reviewDate(run.createdAt)} 创建</span><h2>{run.query}</h2></div><RunStatusBadge status={run.status} /></div>
        <dl className="run-request-facts">
          <div><dt>推荐策略</dt><dd>{RECOMMENDATION_STRATEGIES.find(item => item.value === run.strategy)?.label.replace("（推荐）", "") ?? run.strategy}</dd></div>
          <div><dt>指定背景</dt><dd>{run.request.category ? categoryInfo(run.request.category)?.name ?? run.request.category : "从描述中识别"}</dd></div>
          <div><dt>表单版本条件</dt><dd>{run.request.chineseOnly ? "仅已核实中文译本" : "未显式限定，描述条件另行解析"}</dd></div>
          <div><dt>表单数量上限</dt><dd>最多 {run.request.limit} 部</dd></div>
          <div><dt>排除作品</dt><dd>{run.effectiveExcludeWorkIds.length} 部 · 提交时记录</dd></div>
          <div><dt>执行进度</dt><dd>{query.events.length} 条已记录事件</dd></div>
        </dl>
        <p className="run-connection" role="status"><Icon name={query.connection === "complete" ? "check" : "clock"} size={15} />{connectionText}</p>
        <div className="run-actions">
          {!terminal && <button type="button" className="button button-secondary" disabled={action.busy} onClick={() => void cancel()}><Icon name="close" size={16} />{action.busy ? "正在确认状态…" : "取消本次运行"}</button>}
          <button type="button" className="inline-button" disabled={action.busy || query.loading} onClick={query.retry}><Icon name="refresh" size={14} />{query.connection === "paused" ? "重新连接" : "重新读取记录"}</button>
          <Link className="text-link" href="/recommend">开始新的推荐<Icon name="arrow" size={15} /></Link>
        </div>
        {!terminal && <p className="run-footnote">关闭页面只会断开进度连接。要停止任务，请点击取消本次运行。</p>}
        {run.status === "interrupted" && <p className="run-state-message">本次执行在服务中断或超过运行期限后结束，系统没有自动重新执行。你可以发起一次新的推荐。</p>}
        {run.status === "cancelled" && <p className="run-state-message">本次任务已取消，已记录的进度仍可查看。</p>}
        {run.error && <div className="run-action-error" role="alert"><p>{runErrorMessage(run.error)}</p></div>}
        {query.error && <div className="run-action-error" role="alert"><p>{query.error}</p>{!terminal && <p>连接状态不会改变后台任务，可以重新连接确认。</p>}</div>}
        {action.error && <div className="run-action-error" role="alert"><p>{action.error}</p><button className="inline-button" type="button" onClick={query.retry}>确认最新状态</button></div>}
      </section>
      <section className="run-progress-panel" aria-label="已记录执行进度">
        <div className="run-section-heading"><span className="eyebrow">COMMITTED PROGRESS</span><h2>{terminal ? "本次执行记录" : "执行进度"}</h2><p>事件在服务端提交后显示；每个动作对应实际执行，不按时间模拟进度。</p></div>
        <ol className="run-event-list">{query.events.map(event => {
          const view = eventView(event);
          return <li key={event.sequence} className={`run-event run-event-${event.type}`} data-sequence={event.sequence} data-testid="run-event">
            <span className="run-event-number">{String(event.sequence).padStart(2, "0")}</span>
            <div><h3>{view.title}</h3><p>{view.text}</p><span>{view.label}</span></div>
          </li>;
        })}</ol>
      </section>
      {run.status === "succeeded" && (run.result ? <section className="run-saved-result" aria-label="保存的推荐结果"><RecommendationResult result={run.result} historical /></section> : <div className="route-loading" role="status"><span className="spinner" />正在读取保存的完整结果…</div>)}
      <div className="run-record-footer"><p>运行编号：<code>{run.id}</code><span>历史记录保留返回结果与动作摘要，不会重新执行工作流。</span></p>
        {terminal && (confirming ? <div className="plan-delete-confirm" role="group" aria-label="确认删除运行记录"><span>删除这次运行及其结果？</span><button className="button button-small button-secondary" type="button" disabled={action.busy} onClick={() => void remove()}>确认删除</button><button className="inline-button" type="button" disabled={action.busy} onClick={() => setConfirm(null)}>保留记录</button></div> : <button className="inline-button plan-delete-button" type="button" disabled={action.busy} onClick={() => setConfirm({ id, ticket: auth.revision })}><Icon name="trash" size={15} />删除运行记录</button>)}
      </div>
    </>}
  </div>;
}
