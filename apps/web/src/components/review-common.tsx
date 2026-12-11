"use client";
import Link from "next/link";
import { safeExternalUrl } from "@/lib/catalogue";
import { displayValue, EDITABLE_FIELDS, FIELD_LABELS, STATUS_LABELS, reviewDate, type Changes, type Correction, type CorrectionStatus, type EditableValues, type Evidence } from "@/lib/review-state";
import { Icon } from "./icon";
import { useAuth } from "./auth-provider";

export function CorrectionStatusTag({ status }: { status: CorrectionStatus }) {
  return <span className={`status-tag review-status-${status}`}>{STATUS_LABELS[status]}</span>;
}

export function ChangeComparison({ before, changes, current }: { before: Changes; changes: Changes; current?: EditableValues }) {
  return <div className={`review-diff ${current ? "review-diff-current" : ""}`}>
    {EDITABLE_FIELDS.filter(field => Object.hasOwn(changes, field)).map(field => <section className="review-diff-row" key={field} aria-label={`${FIELD_LABELS[field]}变更`}>
      <h4>{FIELD_LABELS[field]}</h4><div className="review-diff-values">
        <div><span>提交时</span><p>{displayValue(before[field])}</p></div>
        {current && <div><span>当前书目</span><p>{displayValue(current[field])}</p></div>}
        <div className="review-proposed"><span>提议值</span><p>{displayValue(changes[field])}</p></div>
      </div>
    </section>)}
  </div>;
}

export function EvidenceList({ items }: { items: Evidence[] }) {
  return <ol className="review-evidence-list">{items.map(item => {
    const url = safeExternalUrl(item.source.url);
    return <li key={item.source.id}><div className="review-evidence-heading">{url ? <a href={url} target="_blank" rel="noreferrer noopener">{item.source.title}<Icon name="external" size={13} /></a> : <strong>{item.source.title}</strong>}<span>来源核查日期 {item.source.checkedAt}</span></div><dl><div><dt>位置说明</dt><dd>{item.locator}</dd></div><div><dt>依据说明</dt><dd>{item.note}</dd></div></dl></li>;
  })}</ol>;
}

export function CorrectionCard({ correction, review }: { correction: Correction; review?: () => void }) {
  return <article className="correction-card" data-testid={`correction-${correction.id}`}>
    <div className="correction-card-heading"><div><span className="eyebrow">{reviewDate(correction.createdAt)} · 北京时间</span><h2><Link href={`/works/${encodeURIComponent(correction.workId)}`}>{correction.workTitle}</Link></h2></div><CorrectionStatusTag status={correction.status} /></div>
    <p className="correction-fields">修改 {EDITABLE_FIELDS.filter(field => Object.hasOwn(correction.changes, field)).map(field => FIELD_LABELS[field]).join("、")} · {correction.evidence.length} 项来源依据</p>
    {review ? <button type="button" className="button button-secondary" onClick={review}>审核提案<Icon name="arrow" size={15} /></button> : <details className="correction-expanded"><summary>查看提案</summary><ChangeComparison before={correction.previousValues} changes={correction.changes} /><h3>纠错说明</h3><p className="review-prose">{correction.reason}</p><h3>提交时的来源依据</h3><EvidenceList items={correction.evidence} />{correction.reviewNote && <div className="review-decision"><h3>审核意见</h3><p>{correction.reviewNote}</p><span>{correction.reviewedAt && `${reviewDate(correction.reviewedAt)} · 北京时间`}</span></div>}</details>}
  </article>;
}

export function ReviewPagination({ total, limit, offset, change, busy = false }: { total: number; limit: number; offset: number; change: (offset: number) => void; busy?: boolean }) {
  if (!total) return null;
  return <nav className="pagination" aria-label="记录分页"><button type="button" className="button button-secondary" disabled={busy || offset === 0} onClick={() => change(Math.max(0, offset - limit))}>上一页</button><span>第 {Math.floor(offset / limit) + 1} / {Math.ceil(total / limit)} 页 · 共 {total} 条</span><button type="button" className="button button-secondary" disabled={busy || offset + limit >= total || offset + limit > 10000} onClick={() => change(offset + limit)}>下一页</button></nav>;
}

export function ReviewAccountGate({ purpose = "提交纠错" }: { purpose?: string }) {
  const auth = useAuth();
  return <section className="review-account-gate" aria-busy={auth.status === "loading"}>
    <Icon name="shield" size={30} /><h2>{auth.status === "loading" ? "正在确认登录状态…" : auth.status === "unavailable" ? "暂时无法确认账户" : `登录后${purpose}`}</h2>
    <p>{auth.status === "unavailable" ? "重新确认账户后，即可继续查看或提交自己的纠错。" : "纠错会保存在当前账户，审核进展可在「我的纠错」中查看。"}</p>
    {auth.status === "unavailable" ? <button type="button" className="button button-secondary" onClick={() => void auth.refresh()}>重新检查登录状态</button> : auth.status !== "loading" && <Link className="button button-primary" href="/account">前往登录</Link>}
  </section>;
}
