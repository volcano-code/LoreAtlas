"use client";

import Link from "next/link";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { ApiError, apiFetch } from "@/lib/api";
import { safeExternalUrl } from "@/lib/catalogue";
import { AUTH_REQUEST_TIMEOUT_MS, withRequestDeadline } from "@/lib/request-deadline";
import { buildCorrectionInput, editableDraft, submissionIdentity, type Correction, type EditableDraft, type EvidenceInput, type ReviewContext } from "@/lib/review-state";
import { useReviewQuery } from "@/lib/use-review-query";
import { useAuth } from "./auth-provider";
import { ErrorState } from "./common";
import { Icon } from "./icon";
import { ReviewAccountGate } from "./review-common";

export function CorrectionForm({ id }: { id: string }) {
  const query = useReviewQuery<ReviewContext>(`/api/v1/works/${encodeURIComponent(id)}/review-context`);
  return <div className="container page-container correction-page">
    <nav className="breadcrumb" aria-label="面包屑"><Link href={`/works/${encodeURIComponent(id)}`}>作品档案</Link><Icon name="chevron" size={12} /><span>提交纠错</span></nav>
    <div className="page-heading"><span className="eyebrow">A BETTER RECORD, TOGETHER</span><h1>提交纠错</h1><p>为书目信息补上一份有据可查的修订。审核通过后，修改与来源依据会进入公开变更记录。</p></div>
    {query.loading ? <div className="review-loading" role="status"><span className="spinner" />正在读取当前书目…</div> : query.error || !query.data ? <ErrorState message={query.error ?? "没有找到作品。"} retry={query.retry} /> : <CorrectionEditor key={`${id}:${query.data.baseRevision}`} context={query.data} reload={query.retry} />}
  </div>;
}

function CorrectionEditor({ context, reload }: { context: ReviewContext; reload: () => void }) {
  const auth = useAuth();
  const [owner, setOwner] = useState("");
  const [draft, setDraft] = useState<EditableDraft>(() => editableDraft(context.values));
  const [reason, setReason] = useState("");
  const [evidence, setEvidence] = useState<EvidenceInput[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [stale, setStale] = useState(false);
  const [result, setResult] = useState<{ correction: Correction; owner: string; ticket: number } | null>(null);
  const inFlight = useRef<AbortController | null>(null);
  const submission = useRef<ReturnType<typeof submissionIdentity> | null>(null);

  useEffect(() => {
    inFlight.current?.abort(); inFlight.current = null; setBusy(false);
    return () => { inFlight.current?.abort(); inFlight.current = null; };
  }, [auth.revision]);
  useEffect(() => {
    const changedOwner = auth.status === "guest" || (auth.status === "authenticated" && auth.user?.id !== owner);
    if (!changedOwner) return;
    setOwner(auth.user?.id ?? ""); setDraft(editableDraft(context.values)); setReason(""); setEvidence([]); setError(null); setStale(false); setResult(null); submission.current = null;
  }, [auth.status, auth.user?.id, owner, context]);

  const updateDraft = (field: keyof EditableDraft, value: string) => { setDraft(current => ({ ...current, [field]: value })); setError(null); };
  const updateEvidence = (sourceId: string, field: "locator" | "note", value: string) => setEvidence(current => current.map(item => item.sourceId === sourceId ? { ...item, [field]: value } : item));
  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (inFlight.current || !auth.user || !auth.csrfToken || auth.status !== "authenticated" || owner !== auth.user.id || stale) return;
    setError(null);
    let body: string;
    try {
      body = JSON.stringify(buildCorrectionInput(context, draft, reason, evidence));
      if (new TextEncoder().encode(body).length > 32 * 1024) throw new Error("本次纠错内容超过 32 KiB，请缩短说明或别名后再提交。");
    } catch (failure) { setError(failure instanceof Error ? failure.message : "请检查纠错内容。"); return; }
    const capturedOwner = auth.user.id, ticket = auth.scope.capture();
    submission.current = submissionIdentity(submission.current, capturedOwner, body, () => crypto.randomUUID());
    const controller = new AbortController(); inFlight.current = controller; setBusy(true);
    try {
      const correction = await withRequestDeadline(signal => apiFetch<Correction>("/api/v1/me/corrections", {
        method: "POST", signal, headers: { "Content-Type": "application/json", "X-CSRF-Token": auth.csrfToken!, "Idempotency-Key": submission.current!.key }, body,
      }), controller.signal, AUTH_REQUEST_TIMEOUT_MS, "提交响应超时，可再次提交相同内容确认结果，不会重复创建提案。");
      if (!controller.signal.aborted && auth.scope.isCurrent(ticket)) setResult({ correction, owner: capturedOwner, ticket });
    } catch (failure) {
      if (controller.signal.aborted || !auth.scope.isCurrent(ticket)) return;
      setError(failure instanceof Error ? failure.message : "提交未完成，请重试。");
      if (failure instanceof ApiError && failure.code === "CORRECTION_STALE") setStale(true);
      if (failure instanceof ApiError && (failure.status === 401 || failure.status === 403)) void auth.refresh("请确认登录状态后继续纠错。");
    } finally {
      if (inFlight.current === controller) { inFlight.current = null; setBusy(false); }
    }
  };

  if (auth.status !== "authenticated" || !auth.user) return <ReviewAccountGate />;
  if (owner !== auth.user.id) return <div className="review-loading" role="status">正在准备纠错表单…</div>;
  if (result && result.owner === owner && auth.scope.isCurrent(result.ticket)) return <section className="review-submitted" role="status"><Icon name="check" size={36} /><span className="eyebrow">PROPOSAL RECEIVED</span><h2>{result.correction.status === "pending" ? "纠错已提交，等待审核" : result.correction.status === "approved" ? "纠错已通过，书目已更新" : "纠错已处理，本次提案被驳回"}</h2><p>已确认对《{context.values.title}》的提案。{result.correction.status === "pending" ? "当前书目会在审核通过后更新。" : "可前往我的纠错查看最终处理结果与审核意见。"}</p><div className="review-actions"><Link href="/corrections" className="button button-primary">查看我的纠错<Icon name="arrow" size={16} /></Link><Link href={`/works/${encodeURIComponent(context.workId)}`} className="button button-secondary">返回作品档案</Link></div></section>;

  return <div className="correction-layout"><form className="correction-editor" onSubmit={submit} aria-busy={busy}>
    <section className="review-form-section"><div className="detail-section-title"><span>01</span><h2>修订书目信息</h2></div><p className="section-note">已填入当前档案，只修改需要纠正的字段。留空的系列、年份表示移除该项记录。</p>
      <div className="review-form-grid"><div><label htmlFor="correction-title">原文书名</label><input id="correction-title" value={draft.title} onChange={event => updateDraft("title", event.target.value)} required maxLength={300} disabled={busy} /></div><div><label htmlFor="correction-author">作者</label><input id="correction-author" value={draft.author} onChange={event => updateDraft("author", event.target.value)} required maxLength={300} disabled={busy} /></div><div><label htmlFor="correction-series">所属系列</label><input id="correction-series" value={draft.series} onChange={event => updateDraft("series", event.target.value)} maxLength={300} disabled={busy} /></div><div><label htmlFor="correction-year">出版年份</label><input id="correction-year" type="text" inputMode="numeric" value={draft.year} onChange={event => updateDraft("year", event.target.value)} maxLength={4} pattern="[0-9]{4}" disabled={busy} placeholder="1900–2100，或留空" /></div></div>
      <label htmlFor="correction-intro">书目简介</label><textarea id="correction-intro" rows={5} value={draft.intro} onChange={event => updateDraft("intro", event.target.value)} required maxLength={1200} disabled={busy} aria-describedby="correction-intro-hint" /><p id="correction-intro-hint" className="field-hint">以自己的语言概述书目事实，最多 1200 个字符。请勿粘贴小说正文或出版方简介。</p>
      <label htmlFor="correction-aliases">检索别名（每行一项）</label><textarea id="correction-aliases" rows={3} value={draft.aliases} onChange={event => updateDraft("aliases", event.target.value)} disabled={busy} aria-describedby="correction-aliases-hint" /><p id="correction-aliases-hint" className="field-hint">最多 50 项，每项最多 300 个字符；清空表示移除所有别名。</p>
    </section>
    <section className="review-form-section"><div className="detail-section-title"><span>02</span><h2>给出来源依据</h2></div><p className="section-note">选择 1–5 项档案已收录的来源，指出支持此次修订的位置与理由。依据说明会在审核通过后公开。</p>
      <div className="review-source-choices">{context.sources.map(source => {
        const selected = evidence.find(item => item.sourceId === source.id), url = safeExternalUrl(source.url);
        return <div className={`review-source-choice ${selected ? "selected" : ""}`} key={source.id}>
          <label className="checkbox-label"><input type="checkbox" aria-label={source.title} checked={!!selected} disabled={busy || (!selected && evidence.length >= 5)} onChange={event => setEvidence(current => event.target.checked ? [...current, { sourceId: source.id, locator: "", note: "" }] : current.filter(item => item.sourceId !== source.id))} /><span>{source.title}</span></label>
          <div className="review-source-meta"><span>核查日期 {source.checkedAt}</span>{url && <a className="text-link" href={url} target="_blank" rel="noreferrer noopener">打开来源<Icon name="external" size={13} /></a>}</div>
          {selected && <div className="review-evidence-fields"><label htmlFor={`locator-${source.id}`}>位置说明<span className="sr-only">（{source.title}）</span></label><input id={`locator-${source.id}`} value={selected.locator} onChange={event => updateEvidence(source.id, "locator", event.target.value)} maxLength={300} required disabled={busy} placeholder="如：页面的作者栏、版本详情区" /><label htmlFor={`note-${source.id}`}>依据说明<span className="sr-only">（{source.title}）</span></label><textarea id={`note-${source.id}`} rows={3} value={selected.note} onChange={event => updateEvidence(source.id, "note", event.target.value)} maxLength={1000} required disabled={busy} placeholder="用自己的话说明该来源如何支持修改" /></div>}
        </div>;
      })}</div>
    </section>
    <section className="review-form-section"><div className="detail-section-title"><span>03</span><h2>说明修订原因</h2></div><label htmlFor="correction-reason">纠错说明</label><textarea id="correction-reason" rows={4} value={reason} onChange={event => setReason(event.target.value)} maxLength={2000} required disabled={busy} placeholder="目前信息哪里有误？你如何核实了建议的改动？" /><p className="field-hint">此说明仅供你和审核者查看，最多 2000 个字符。</p></section>
    {error && <div className="review-error" role="alert"><p>{error}</p>{stale && <button type="button" className="inline-button" onClick={reload}>重新读取当前书目</button>}</div>}
    <div className="review-submit-bar"><p>提交身份：{auth.user.displayName}<span>每个账户最多保留 20 条待审核提案。</span></p><button className="button button-primary" type="submit" disabled={busy || stale}>{busy ? <span className="spinner" /> : <Icon name="upload" size={16} />}{busy ? "正在提交…" : "提交纠错"}</button></div>
  </form><aside className="review-guide"><span className="eyebrow">EVERY CHANGE HAS A SOURCE</span><h2>让档案更可靠</h2><ol><li><strong>先核对来源</strong><p>来源链接是核查入口。请说明具体位置，帮助审核者复核。</p></li><li><strong>再提交修订</strong><p>书目在审核前保持原状。若档案或来源已更新，需要按最新信息重新提交。</p></li><li><strong>最后留下记录</strong><p>审核通过的改动、提交时的来源及依据说明将公开。你的账户身份不会出现在公开记录中。</p></li></ol><Link className="text-link" href="/corrections">我的纠错<Icon name="arrow" size={16} /></Link></aside></div>;
}
