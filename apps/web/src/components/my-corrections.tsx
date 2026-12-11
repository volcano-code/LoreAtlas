"use client";
import Link from "next/link";
import { useState } from "react";
import { type CorrectionPage } from "@/lib/review-state";
import { useReviewQuery } from "@/lib/use-review-query";
import { useAuth } from "./auth-provider";
import { EmptyState, ErrorState } from "./common";
import { CorrectionCard, ReviewAccountGate, ReviewPagination } from "./review-common";

export function MyCorrections() {
  const auth = useAuth();
  const [status, setStatus] = useState("");
  const [offset, setOffset] = useState(0);
  const url = auth.status === "authenticated" ? `/api/v1/me/corrections?limit=10&offset=${offset}${status ? `&status=${status}` : ""}` : null;
  const query = useReviewQuery<CorrectionPage>(url, auth.scope, auth.revision);
  return <div className="container page-container corrections-page"><div className="page-heading"><span className="eyebrow">YOUR CONTRIBUTIONS</span><h1>我的纠错</h1><p>查看你提交的修订、来源依据和审核进展。每一条通过审核的修改都会留下公开记录。</p></div>
    {auth.status !== "authenticated" ? <ReviewAccountGate purpose="查看我的纠错" /> : <>
      <div className="review-toolbar"><div><label htmlFor="my-correction-status">纠错状态</label><select id="my-correction-status" value={status} onChange={event => { setStatus(event.target.value); setOffset(0); }}><option value="">全部状态</option><option value="pending">待审核</option><option value="approved">已通过</option><option value="rejected">已驳回</option></select></div><button type="button" className="button button-secondary" disabled={query.loading} onClick={query.retry}>刷新记录</button><Link href="/catalog" className="text-link">去书库核对档案</Link></div>
      {query.loading ? <div className="review-loading" role="status"><span className="spinner" />正在读取我的纠错…</div> : query.error ? <ErrorState message={query.error} retry={query.retry} /> : query.data && <>
        {query.data.items.length ? <div className="correction-list">{query.data.items.map(correction => <CorrectionCard key={correction.id} correction={correction} />)}</div> : <EmptyState title="暂无符合条件的纠错" message="发现书目信息需要修订时，可从作品档案进入「提交纠错」。" />}
        <ReviewPagination {...query.data} change={setOffset} />
      </>}
    </>}
  </div>;
}
