"use client";

import Link from "next/link";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { ApiError, apiFetch } from "@/lib/api";
import { AUTH_REQUEST_TIMEOUT_MS, withRequestDeadline } from "@/lib/request-deadline";
import { reviewDate, type Correction, type CorrectionPage, type ReviewDetail } from "@/lib/review-state";
import { ChangeComparison, CorrectionCard, CorrectionStatusTag, EvidenceList, ReviewPagination } from "./review-common";
import { Icon } from "./icon";

export function AdminReviews() {
  const [token, setToken] = useState("");
  const [verified, setVerified] = useState(false);
  const [status, setStatus] = useState("pending");
  const [offset, setOffset] = useState(0);
  const [page, setPage] = useState<CorrectionPage | null>(null);
  const [detail, setDetail] = useState<ReviewDetail | null>(null);
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const generation = useRef(0);
  const inFlight = useRef<AbortController | null>(null);
  const detailHeading = useRef<HTMLHeadingElement>(null);

  useEffect(() => () => { generation.current++; inFlight.current?.abort(); inFlight.current = null; }, []);
  const changeToken = (value: string) => {
    generation.current++; inFlight.current?.abort(); inFlight.current = null;
    setToken(value); setVerified(false); setPage(null); setDetail(null); setNote(""); setBusy(false); setError(null); setNotice(null);
  };
  const headers = () => ({ "Content-Type": "application/json", "X-Admin-Token": token });
  const pageUrl = (nextStatus: string, nextOffset: number) => `/api/v1/admin/corrections?limit=10&offset=${nextOffset}${nextStatus ? `&status=${nextStatus}` : ""}`;

  const run = async <T,>(operation: (signal: AbortSignal) => Promise<T>, accept: (result: T) => void) => {
    if (inFlight.current || token.length < 32) return;
    const ticket = generation.current, controller = new AbortController(); inFlight.current = controller; setBusy(true); setError(null); setNotice(null);
    try {
      const result = await withRequestDeadline(operation, controller.signal, AUTH_REQUEST_TIMEOUT_MS, "审核服务响应超时，请重新读取提案确认状态后重试。");
      if (!controller.signal.aborted && generation.current === ticket) accept(result);
    } catch (failure) {
      if (controller.signal.aborted || generation.current !== ticket) return;
      setPage(null); setDetail(null);
      if (failure instanceof ApiError && (failure.status === 401 || failure.status === 403 || failure.code === "ADMIN_DISABLED")) { setVerified(false); setNote(""); }
      setError(failure instanceof Error ? failure.message : "审核操作未完成，请重新读取队列。");
    } finally {
      if (inFlight.current === controller) { inFlight.current = null; setBusy(false); }
    }
  };
  const load = (nextStatus = status, nextOffset = offset) => {
    setDetail(null); setNote("");
    void run(signal => apiFetch<CorrectionPage>(pageUrl(nextStatus, nextOffset), { headers: headers(), signal }), result => {
      setVerified(true); setStatus(nextStatus); setOffset(nextOffset); setPage(result);
    });
  };
  const open = (id: string) => {
    setDetail(null); setNote("");
    void run(signal => apiFetch<ReviewDetail>(`/api/v1/admin/corrections/${encodeURIComponent(id)}`, { headers: headers(), signal }), result => { setDetail(result); setNote(result.correction.reviewNote ?? ""); requestAnimationFrame(() => detailHeading.current?.focus()); });
  };
  const review = (decision: "approve" | "reject") => {
    if (!detail || detail.correction.status !== "pending" || decision === "approve" && detail.stale || !note.trim() || note.trim().length > 2000) return;
    const id = detail.correction.id, capturedNote = note.trim();
    void run(async signal => {
      const correction = await apiFetch<Correction>(`/api/v1/admin/corrections/${encodeURIComponent(id)}/review`, { method: "POST", headers: headers(), signal, body: JSON.stringify({ decision, note: capturedNote }) });
      // Re-read after the mutation: a transport failure may have followed a committed decision.
      const [nextPage, nextDetail] = await Promise.all([
        apiFetch<CorrectionPage>(pageUrl(status, offset), { headers: headers(), signal }),
        apiFetch<ReviewDetail>(`/api/v1/admin/corrections/${encodeURIComponent(id)}`, { headers: headers(), signal }),
      ]);
      return { correction, nextPage, nextDetail };
    }, result => {
      setPage(result.nextPage); setDetail(result.nextDetail); setNote(result.correction.reviewNote ?? "");
      setNotice(result.correction.status === "approved" ? "审核通过，书目已更新，变更记录已公开。" : "提案已驳回，审核意见已保存。");
    });
  };
  const verify = (event: FormEvent) => { event.preventDefault(); load(status, 0); };

  return <div className="container page-container reviews-admin-page"><nav className="breadcrumb" aria-label="面包屑"><Link href="/admin">档案管理</Link><Icon name="chevron" size={12} /><span>纠错审核</span></nav><div className="page-heading"><span className="eyebrow">REVIEW THE EVIDENCE</span><h1>纠错审核</h1><p>逐项核对修改与来源依据，通过审核后同步更新书目，并留下公开变更记录。</p></div>
    <div className="reviews-admin-layout"><aside className="review-auth-panel"><div className="panel-title"><Icon name="shield" /><h2>管理员验证</h2></div><form onSubmit={verify}><label htmlFor="review-admin-token">管理员凭据</label><input id="review-admin-token" type="password" value={token} onChange={event => changeToken(event.target.value)} autoComplete="new-password" spellCheck={false} maxLength={512} placeholder="输入已配置的管理员凭据" /><p className="field-hint">凭据只保留在当前页面内存中，离开或刷新页面后需重新输入。</p><button type="submit" className="button button-secondary" disabled={busy || token.length < 32}>{busy ? <span className="spinner" /> : <Icon name="refresh" size={16} />}验证并读取审核队列</button></form><div className="admin-note"><h3>审核依据</h3><p>查看来源页面，复核每个改动是否得到支持。来源 ID 存在本身不能证明修订正确。</p><p>若书目或来源在提交后更新，过期提案需要重新提交；仍可驳回并告知原因。</p><Link className="text-link" href="/admin">导入书目与来源<Icon name="arrow" size={15} /></Link></div></aside>
    <div className="review-queue-area" aria-busy={busy}>
      <div className="review-toolbar"><div><label htmlFor="admin-correction-status">纠错状态</label><select id="admin-correction-status" value={status} disabled={busy} onChange={event => { const next = event.target.value; setStatus(next); setOffset(0); setPage(null); if (verified) load(next, 0); }}><option value="pending">待审核</option><option value="approved">已通过</option><option value="rejected">已驳回</option><option value="">全部状态</option></select></div>{verified && <button type="button" className="inline-button" disabled={busy} onClick={() => load()}>刷新队列</button>}</div>
      {error && <div className="review-error" role="alert"><p>{error}</p><button type="button" className="inline-button" disabled={busy || token.length < 32} onClick={() => load()}>重新读取队列</button></div>}
      {notice && <div className="review-notice" role="status"><Icon name="check" size={18} /><p>{notice}</p></div>}
      {!verified && !busy && !error && <div className="review-queue-empty"><Icon name="shield" size={32} /><h2>验证后查看待审提案</h2><p>账户登录与管理员验证分别控制，普通账户无法进行审核。</p></div>}
      {busy && <p className="review-loading" role="status"><span className="spinner" />正在处理审核档案…</p>}
      {page && <><div className="review-queue-meta"><h2>审核队列</h2><span>共 {page.total} 条</span></div>{page.items.length ? <div className={`correction-list ${busy ? "review-disabled" : ""}`}>{page.items.map(correction => <CorrectionCard key={correction.id} correction={correction} review={() => { if (!busy) open(correction.id); }} />)}</div> : <div className="review-queue-empty"><Icon name="check" size={30} /><h2>当前筛选下没有提案</h2><p>可切换状态查看已处理记录，或稍后刷新队列。</p></div>}<ReviewPagination {...page} change={value => load(status, value)} busy={busy} /></>}
    </div></div>
    {detail && <section className="review-detail-panel" aria-label="审核提案详情"><div className="review-detail-heading"><div><span className="eyebrow">PROPOSAL REVIEW</span><h2 ref={detailHeading} tabIndex={-1}>核对提案：{detail.correction.workTitle}</h2><p>提交于 {reviewDate(detail.correction.createdAt)} · 北京时间</p></div><CorrectionStatusTag status={detail.correction.status} /></div>
      {detail.stale && detail.correction.status === "pending" && <div className="review-stale" role="alert"><Icon name="info" size={20} /><p>此提案已过期：书目或来源在提交后发生变化。请比较最新信息，驳回提案并说明重新提交的要求。</p></div>}
      <ChangeComparison before={detail.correction.previousValues} changes={detail.correction.changes} current={detail.current.values} />
      <div className="review-detail-evidence"><section><h3>提交者的纠错说明</h3><p className="review-prose">{detail.correction.reason}</p><h3>提交时的来源依据</h3><p className="section-note">以下保留提交时的来源记录；外部链接展示的是来源页面当前内容。</p><EvidenceList items={detail.correction.evidence} /></section><aside><h3>当前来源</h3><EvidenceList items={detail.current.sources.map(source => ({ source, locator: "当前档案所关联的来源", note: source.notes || "未添加来源备注" }))} /></aside></div>
      {detail.correction.status === "pending" ? <div className="review-decision-form"><label htmlFor="review-decision-note">审核意见</label><textarea id="review-decision-note" value={note} onChange={event => setNote(event.target.value)} rows={4} maxLength={2000} disabled={busy} placeholder="说明核查的结果，或需要补充、修正的内容" /><p className="field-hint">审核意见仅供提交者与审核者查看，必须填写，最多 2000 个字符。</p><div className="review-actions"><button type="button" className="button button-primary" disabled={busy || !note.trim() || detail.stale} onClick={() => review("approve")}><Icon name="check" size={17} />通过并更新书目</button><button type="button" className="button button-secondary" disabled={busy || !note.trim()} onClick={() => review("reject")}>驳回提案</button><Link className="text-link" href={`/works/${encodeURIComponent(detail.correction.workId)}`} target="_blank">查看当前作品<Icon name="external" size={15} /></Link></div></div> : <div className="review-decision"><h3>审核意见</h3><p>{detail.correction.reviewNote}</p><span>{detail.correction.reviewedAt && `${reviewDate(detail.correction.reviewedAt)} · 北京时间`}</span><Link className="text-link" href={`/works/${encodeURIComponent(detail.correction.workId)}`}>查看作品与变更记录<Icon name="arrow" size={15} /></Link></div>}
    </section>}
  </div>;
}
