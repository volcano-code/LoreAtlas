"use client";

import Link from "next/link";
import { useState } from "react";
import { useReviewQuery } from "@/lib/use-review-query";
import { reviewDate } from "@/lib/review-state";
import { RECOMMENDATION_STRATEGIES } from "@/lib/recommendation-state";
import { isRunTerminal, runErrorMessage, RUN_STATUS_LABELS, validateRunPage, type RunPage, type RunStatus } from "@/lib/run-state";
import { useAuth } from "./auth-provider";
import { ErrorState } from "./common";
import { Icon } from "./icon";

export function RunStatusBadge({ status }: { status: RunStatus }) {
  return <span className={`run-status run-status-${status}`}>{!isRunTerminal(status) && <span className="run-live-dot" />}{RUN_STATUS_LABELS[status]}</span>;
}

export function RunAccountGate() {
  const auth = useAuth();
  return <section className="plan-account-gate" aria-busy={auth.status === "loading"}>
    <Icon name="shield" size={32} /><h2>{auth.status === "loading" ? "正在确认登录状态…" : auth.status === "unavailable" ? "暂时无法确认账户" : "登录后查看运行记录"}</h2>
    <p>后台推荐及其历史记录归属于你的账户，登录后可继续查看进度与结果。</p>
    {auth.status === "unavailable" ? <button className="button button-secondary" type="button" onClick={() => void auth.refresh()}>重新检查登录状态</button>
      : auth.status === "guest" && <Link href="/account" className="button button-primary">前往登录</Link>}
  </section>;
}

export function RecommendationRuns() {
  const auth = useAuth();
  const account = auth.status === "authenticated";
  const [page, setPage] = useState({ ticket: auth.revision, offset: 0 });
  const offset = auth.scope.isCurrent(page.ticket) ? page.offset : 0;
  const runs = useReviewQuery<RunPage>(account ? `/api/v1/me/recommendation-runs?limit=20&offset=${offset}` : null, auth.scope, auth.revision);
  let data: RunPage | null = null, error = runs.error;
  if (runs.data) {
    try { data = validateRunPage(runs.data); }
    catch (failure) { error = failure instanceof Error ? failure.message : "无法读取运行记录。"; }
  }

  return <div className="container page-container runs-page">
    <div className="page-heading route-page-heading"><div><span className="eyebrow">YOUR SEARCH JOURNAL</span><h1>我的运行记录</h1><p>每一次检索的出发点、执行进度与返回结果，都有迹可循。</p></div><Link className="button button-secondary" href="/recommend"><Icon name="compass" size={17} />开始新的推荐</Link></div>
    {!account ? <RunAccountGate /> : <>
      <div className="plans-toolbar"><p><strong>{auth.user?.displayName || auth.user?.username}</strong> 的运行 · {data?.total ?? "—"} / 100 条</p><button type="button" className="inline-button" disabled={runs.loading} onClick={runs.retry}><Icon name="refresh" size={14} />刷新记录</button></div>
      {error ? <ErrorState message={error} retry={runs.retry} /> : runs.loading ? <div className="route-loading" aria-busy="true"><span className="spinner" /><p>正在读取当前账户的推荐记录…</p></div>
        : !data?.items.length ? <div className="plan-empty"><Icon name="compass" size={36} /><h2>{offset ? "这一页暂时没有记录" : "留下一次探索的足迹"}</h2><p>{offset ? "记录可能已经删除，可以返回上一页继续查看。" : "在推荐页勾选后台执行，即可保存实时进度与最终书单。"}</p>{offset ? <button type="button" className="button button-secondary" onClick={() => setPage({ ticket: auth.revision, offset: Math.max(0, offset - 20) })}>返回上一页</button> : <Link className="button button-primary" href="/recommend">寻找下一本<Icon name="arrow" size={16} /></Link>}</div>
          : <>
            <div className="run-history-list">{data.items.map(run => <article className="run-history-card" key={run.id} data-testid={`run-${run.id}`}>
              <div className="run-history-heading"><span className="eyebrow">{reviewDate(run.createdAt)}</span><RunStatusBadge status={run.status} /></div>
              <h2><Link href={`/runs/${encodeURIComponent(run.id)}`}>{run.query}</Link></h2>
              <p>{RECOMMENDATION_STRATEGIES.find(item => item.value === run.strategy)?.label.replace("（推荐）", "") ?? run.strategy}<span>·</span>{run.lastSequence} 条已记录事件</p>
              {run.error && <p className="run-history-error">{runErrorMessage(run.error)}</p>}
              <Link className="text-link" href={`/runs/${encodeURIComponent(run.id)}`}>{isRunTerminal(run.status) ? "查看记录与结果" : "查看执行进度"}<Icon name="arrow" size={15} /></Link>
            </article>)}</div>
            <div className="pagination"><button type="button" className="button button-secondary" disabled={!offset || runs.loading} onClick={() => setPage({ ticket: auth.revision, offset: Math.max(0, offset - 20) })}>上一页</button><span>第 {offset / 20 + 1} 页 · 共 {data.total} 条</span><button type="button" className="button button-secondary" disabled={offset + data.items.length >= data.total || runs.loading} onClick={() => setPage({ ticket: auth.revision, offset: offset + 20 })}>下一页</button></div>
          </>}
      <p className="route-footnote">打开历史记录只读取当时的执行结果，不会重新运行推荐。每个账户最多保留 100 条，可在详情页删除已结束的记录。</p>
    </>}
  </div>;
}
