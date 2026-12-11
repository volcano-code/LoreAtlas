"use client";
import Link from "next/link";
import { useState } from "react";
import { type ChangePage, reviewDate } from "@/lib/review-state";
import { useReviewQuery } from "@/lib/use-review-query";
import { ErrorState } from "./common";
import { ChangeComparison, EvidenceList, ReviewPagination } from "./review-common";
import { Icon } from "./icon";

export function WorkHistory({ id }: { id: string }) {
  const [offset, setOffset] = useState(0);
  const query = useReviewQuery<ChangePage>(`/api/v1/works/${encodeURIComponent(id)}/history?limit=5&offset=${offset}`);
  return <section className="work-history" aria-label="书目变更记录"><div className="section-heading"><div><span className="eyebrow">A TRACEABLE ARCHIVE</span><h2>书目变更记录</h2><p>这里保留审核通过时的修改与来源依据。后续导入可能继续更新当前档案。</p></div><Link href={`/works/${encodeURIComponent(id)}/correct`} className="text-link">提交纠错<Icon name="arrow" size={15} /></Link></div>
    {query.loading ? <div className="review-loading" role="status">正在读取变更记录…</div> : query.error ? <ErrorState message={query.error} retry={query.retry} /> : query.data && <>{query.data.items.length ? <div className="change-list">{query.data.items.map(change => <article className="change-card" key={change.id} data-testid={`change-${change.id}`}><div className="change-card-heading"><span className="status-tag verified">审核通过</span><time dateTime={change.reviewedAt}>{reviewDate(change.reviewedAt)} · 北京时间</time></div><ChangeComparison before={change.previousValues} changes={change.changes} /><details className="correction-expanded"><summary>查看此次变更的来源依据</summary><EvidenceList items={change.evidence} /></details></article>)}</div> : <div className="review-history-empty"><Icon name="clock" size={24} /><div><h3>尚无审核通过的纠错记录</h3><p>如果你发现书目信息有误，可以附上来源依据提交修订。</p></div></div>}<ReviewPagination {...query.data} change={setOffset} /></>}
  </section>;
}
