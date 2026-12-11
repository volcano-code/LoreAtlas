"use client";

import { useEffect, useRef, useState, type FormEvent } from "react";
import Link from "next/link";
import { useRouter, useSearchParams } from "next/navigation";
import { CATEGORIES } from "@/lib/catalogue";
import { ApiError, apiFetch } from "@/lib/api";
import { recommendationRequest } from "@/lib/account-state";
import { withRequestDeadline, RECOMMENDATION_REQUEST_TIMEOUT_MS } from "@/lib/request-deadline";
import { RECOMMENDATION_STRATEGIES, capabilityDescription, currentRecommendation, type RecommendationSnapshot } from "@/lib/recommendation-state";
import { submissionIdentity } from "@/lib/review-state";
import { validateRunDetail, type CreatedRun } from "@/lib/run-state";
import { useApi } from "@/lib/use-api";
import type { AgentCapabilities, Entity, Recommendation, RecommendationStrategy } from "@/lib/types";
import { Icon } from "./icon";
import { Sigil } from "./art";
import { RecommendationResult } from "./recommendation-result";
import { useShelf } from "./shelf-provider";
import { useAuth } from "./auth-provider";

const EXAMPLES = ["我想了解荷鲁斯的故事", "推荐有关审判庭的小说", "我想从中古战锤开始读起"];

export function Recommend() {
  const params = useSearchParams();
  const router = useRouter();
  const shelf = useShelf();
  const auth = useAuth();
  const [query, setQuery] = useState("");
  const [category, setCategory] = useState(params.get("category") ?? "");
  const [entityId, setEntityId] = useState(params.get("entity") ?? "");
  const [chineseOnly, setChineseOnly] = useState(false);
  const [excludeRead, setExcludeRead] = useState(true);
  const [limit, setLimit] = useState(3);
  const [background, setBackground] = useState(false);
  const submission = useRef<ReturnType<typeof submissionIdentity> | null>(null);
  const [strategy, setStrategy] = useState<RecommendationStrategy>("rerank");
  const [resultSnapshot, setResult] = useState<RecommendationSnapshot | null>(null);
  const result = auth.status === "authenticated" || auth.status === "guest"
    ? currentRecommendation(resultSnapshot, auth.user?.id ?? null, auth.scope) : null;
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const controller = useRef<AbortController | null>(null);
  const generation = useRef(0);
  const submitting = useRef(false);
  const entities = useApi<{ items: Entity[] }>(`/api/v1/entities${category ? `?category=${encodeURIComponent(category)}` : ""}`);
  const capabilities = useApi<AgentCapabilities>("/agent/v1/capabilities");
  const capabilityText = capabilityDescription(capabilities.data);
  const account = auth.status === "authenticated";
  const canRecommend = (account && Boolean(auth.csrfToken)) ||
    (auth.status === "guest" && (!excludeRead || (shelf.ready && !shelf.error)));

  useEffect(() => {
    controller.current?.abort();
    ++generation.current;
    submitting.current = false;
    setResult(null);
    setBackground(false);
    submission.current = null;
    setLoading(false);
    setError(null);
    return () => {
      controller.current?.abort();
      ++generation.current;
      submitting.current = false;
    };
  }, [auth.revision]);

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (submitting.current || !canRecommend || !auth.scope.isCurrent(auth.revision)) return;
    if (!query.trim()) {
      setError("请描述你感兴趣的人物、派系或故事方向。");
      return;
    }
    submitting.current = true;
    controller.current?.abort();
    const active = new AbortController();
    controller.current = active;
    const run = ++generation.current;
    const revision = auth.revision;
    const stillCurrent = () => generation.current === run && auth.scope.isCurrent(revision);
    setLoading(true);
    setError(null);
    setResult(null);
    try {
      const request = recommendationRequest({
        query, category, entityId, chineseOnly, limit, excludeRead, strategy,
        account, csrfToken: auth.csrfToken, guestEntries: shelf.entries,
      });
      if (account && background && auth.user) {
        const body = JSON.stringify(request.body);
        submission.current = submissionIdentity(submission.current, auth.user.id, body, () => crypto.randomUUID());
        const created = await withRequestDeadline(signal => apiFetch<CreatedRun>("/api/v1/me/recommendation-runs", {
          method: "POST", headers: { ...request.headers, "Idempotency-Key": submission.current!.key }, signal, body,
        }), active.signal, RECOMMENDATION_REQUEST_TIMEOUT_MS, "提交响应超时，可再次提交相同内容确认结果，或在运行记录中查看。");
        validateRunDetail(created.run);
        if (stillCurrent()) {
          submission.current = null;
          router.push(`/runs/${encodeURIComponent(created.run.id)}`);
        }
      } else {
        const data = await withRequestDeadline(signal => apiFetch<Recommendation>(request.url, {
          method: "POST", headers: request.headers, signal,
          body: JSON.stringify(request.body),
        }), active.signal, RECOMMENDATION_REQUEST_TIMEOUT_MS, "推荐服务响应超时，请稍后重试，或先浏览书库。");
        if (stillCurrent()) setResult({ result: data, owner: auth.user?.id ?? null, ticket: revision });
      }
    } catch (err) {
      if (!stillCurrent()) return;
      setError(active.signal.aborted ? account && background ? "已停止等待提交响应。任务可能已经创建，请在运行记录中确认。" : "本次查询已取消。" : err instanceof Error ? err.message : "查询未成功，请稍后重试。");
      if (account && err instanceof ApiError && (err.status === 401 || err.status === 403)) {
        void auth.refresh("登录状态发生变化，请确认当前账户后继续。");
      }
    } finally {
      if (stillCurrent()) {
        setLoading(false);
        submitting.current = false;
      }
    }
  };

  return <div className="container page-container recommend-page">
    <div className="page-heading"><span className="eyebrow">YOUR NEXT CHAPTER</span><h1>寻找你的下一本</h1><p>告诉我们你想了解什么，让已核实的书目与人物线索指引阅读。</p></div>
    <div className="reading-route-entry"><Icon name="compass" size={19} /><p>想沿着一个系列继续阅读？查看有顺序依据的路线，并保存自己的目标与进度。</p><Link className="text-link" href={`/routes${category ? `?category=${encodeURIComponent(category)}` : ""}`}>探索阅读路线<Icon name="arrow" size={15} /></Link></div>
    <div className="recommend-layout">
      <section className="recommend-form-panel">
        <div className="panel-title"><Icon name="compass" size={23} /><h2>从兴趣出发</h2></div>
        <form onSubmit={submit}>
          <label htmlFor="reading-intent">你想读怎样的故事？</label>
          <textarea id="reading-intent" value={query} onChange={event => setQuery(event.target.value)} maxLength={500} rows={4} placeholder="例如：我想了解荷鲁斯的故事，先推荐三本。" disabled={loading} />
          <div className="example-queries">{EXAMPLES.map(example => <button type="button" onClick={() => setQuery(example)} key={example} disabled={loading}>{example}<Icon name="arrow" size={12} /></button>)}</div>
          <div className="form-divider" />
          <label htmlFor="recommend-category">世界背景</label>
          <select id="recommend-category" value={category} onChange={event => { setCategory(event.target.value); setEntityId(""); }} disabled={loading}>
            <option value="">从描述中识别</option>{CATEGORIES.map(item => <option value={item.id} key={item.id}>{item.name}</option>)}
          </select>
          <label htmlFor="recommend-entity">人物或派系 <span className="optional">可选</span></label>
          <select id="recommend-entity" value={entityId} onChange={event => setEntityId(event.target.value)} disabled={loading || entities.loading || Boolean(entities.error)}>
            <option value="">从描述中识别</option>{entities.data?.items.map(entity => <option value={entity.id} key={entity.id}>{entity.name}</option>)}
          </select>
          {entities.error && <button type="button" className="inline-button" onClick={entities.retry}>人物筛选加载失败，重试</button>}
          <label htmlFor="recommend-strategy">推荐策略</label>
          <select id="recommend-strategy" value={strategy} onChange={event => setStrategy(event.target.value as RecommendationStrategy)} disabled={loading} aria-describedby="strategy-description">
            {RECOMMENDATION_STRATEGIES.map(item => <option value={item.value} key={item.value}>{item.label}</option>)}
          </select>
          <p id="strategy-description" className="strategy-description">{RECOMMENDATION_STRATEGIES.find(item => item.value === strategy)?.description}</p>
          <label htmlFor="recommend-limit">推荐数量</label>
          <select id="recommend-limit" value={limit} onChange={event => setLimit(Number(event.target.value))} disabled={loading}>{[1, 2, 3, 4, 5].map(number => <option key={number} value={number}>{number} 部作品</option>)}</select>
          <div className="recommend-checks">
            <label className="checkbox-label"><input type="checkbox" checked={chineseOnly} onChange={event => setChineseOnly(event.target.checked)} disabled={loading} /><span>只要已核实有中文译本的作品</span></label>
            <label className="checkbox-label"><input type="checkbox" checked={excludeRead} onChange={event => setExcludeRead(event.target.checked)} disabled={loading} /><span>排除{account ? "账户" : "本机"}书架中的已读作品</span></label>
          </div>
          {account && <div className="background-run-choice"><label className="checkbox-label"><input type="checkbox" checked={background} onChange={event => setBackground(event.target.checked)} disabled={loading} /><span>后台执行并保留运行记录</span></label><p>提交后查看实时进度，离开页面后仍可在账户中读取结果。</p><Link className="text-link" href="/runs">查看我的运行记录<Icon name="arrow" size={14} /></Link></div>}
          <button className="button button-primary full-width" type="submit" disabled={loading || !canRecommend}>
            {loading ? <span className="spinner" /> : <Icon name="compass" size={19} />}{loading ? (account && background ? "正在提交运行…" : "正在核对书目…") : account && background ? "开始后台推荐" : "生成候选书单"}
          </button>
          {loading && <button className="button button-quiet full-width" type="button" onClick={() => controller.current?.abort()}>{account && background ? "停止等待提交响应" : "取消本次查询"}</button>}
          {loading && account && background && <p className="field-hint">停止等待不会撤销已创建的任务，可在运行记录中确认并取消。</p>}
          {auth.status === "unavailable" && <p className="inline-error">暂时无法确认登录状态。<button type="button" className="inline-button" onClick={() => void auth.refresh()}>重试</button></p>}
          {auth.status === "guest" && excludeRead && shelf.error && <p className="inline-error">无法读取完整本机书架，请重试或取消已读排除。<button type="button" className="inline-button" onClick={shelf.retry}>重试</button></p>}
        </form>
        <div className="recommend-mode"><Icon name="info" size={16} /><p>依据书目元数据与已核对的人物关系推荐。简介为书目概述，译本状态以来源核验为准。</p></div>
        <div className="agent-capabilities" aria-label="推荐服务能力">
          <span className="eyebrow">SERVICE CAPABILITIES</span>
          {capabilities.loading ? <p>正在读取推荐服务能力…</p> : capabilityText ? <>
            <p>{capabilityText}</p><p className="capability-limits">本地词项检索 · 特征重排 · 无向量索引</p>
          </> : <p>暂时无法确认服务配置。实际检索方式以每次返回的执行信息为准。<button type="button" className="inline-button" onClick={capabilities.retry}>重新读取</button></p>}
        </div>
      </section>
      <section className="recommend-output" aria-label="推荐结果" aria-live="polite">
        {loading ? <div className="recommend-placeholder"><div className="loading-sigil"><Sigil /></div><h2>{account && background ? "正在保存本次请求" : "正在寻找故事的线索"}</h2><p>{account && background ? "创建后将打开运行详情，执行进度由服务端记录。" : "核对人物关联、世界背景与版本条件。"}</p><div className="loading-rule" /></div>
          : error ? <div className="state-panel error-panel" role="alert"><Icon name="info" size={32} /><h2>本次查询尚未完成</h2><p>{error}</p><Link href="/catalog" className="button button-secondary">先浏览书库<Icon name="arrow" size={16} /></Link></div>
          : result ? <>
            <RecommendationResult result={result} />
          </> : <div className="recommend-placeholder"><Sigil className="placeholder-sigil" /><span className="eyebrow">EVERY STORY HAS A BEGINNING</span><h2>下一段故事，从你的好奇开始。</h2><p>选择世界背景，描述感兴趣的人物或派系。<br />我们会保留你的条件，列出有来源依据的候选作品。</p><div className="placeholder-promises"><span><Icon name="check" size={14} />尊重筛选条件</span><span><Icon name="check" size={14} />可查阅书目来源</span><span><Icon name="check" size={14} />明确说明资料不足</span></div></div>}
      </section>
    </div>
  </div>;
}
