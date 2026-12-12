"use client";

import Link from "next/link";
import { categoryInfo } from "@/lib/catalogue";
import { recommendationPresentation, displayRankingScores, TRACE_ACTIONS, TRACE_STATUSES } from "@/lib/recommendation-state";
import type { Recommendation } from "@/lib/types";
import { Icon } from "./icon";
import { BookCover } from "./art";
import { useShelf } from "./shelf-provider";

export function RecommendationResult({ result, historical = false }: { result: Recommendation; historical?: boolean }) {
  const shelf = useShelf();
  const presentation = recommendationPresentation(result);
  return <>
    {historical && <div className="run-history-note"><Icon name="info" size={18} /><p>以下书目、推荐说明与执行记录保留于本次运行结束时。作品页和来源链接展示当前资料；收藏状态来自当前书架。</p></div>}
            <div className="recommend-result-heading"><span className="eyebrow">YOUR READING SELECTION</span><h2>{result.items.length ? `找到 ${result.items.length} 部候选作品` : "暂未找到符合条件的作品"}</h2><p>{historical ? "保存时的匹配结果" : "依据当前书库匹配"} · {Math.max(0.01, result.elapsedMs / 1000).toFixed(2)} 秒</p></div>
            <section className="execution-summary" aria-label="本次执行信息">
              <div className="execution-heading"><h3>本次实际执行</h3><span>{presentation?.strategy}</span></div>
              <dl>
                <div><dt>规划方式</dt><dd>{presentation?.planner}</dd></div>
                <div><dt>目录调用</dt><dd>{result.toolCalls === undefined ? "未报告" : `${result.toolCalls} 次`}</dd></div>
                <div><dt>模型调用</dt><dd>{result.execution ? `${result.execution.modelCalls} 次` : "未报告"}</dd></div>
                {result.execution && <><div><dt>候选数量</dt><dd>{result.execution.candidateCount} 部</dd></div><div><dt>排序方式</dt><dd>{result.execution.reranker === "feature" ? "确定性特征重排" : "检索原始排名"}</dd></div><div><dt>终止原因</dt><dd>{presentation?.stopReason}</dd></div></>}
              </dl>
              {!result.execution && <p className="execution-note">服务未返回详细执行信息，无法确认规划器与模型调用次数。</p>}
              {result.execution?.planner === "policy" && <p className="execution-note">依据检索结果触发条件规则，由服务端选择后续检索动作。</p>}
            </section>
            {result.warnings.length > 0 && <div className="result-warnings" role="status">{result.warnings.map((warning, index) => <p key={index}><Icon name="info" size={16} />{warning}</p>)}</div>}
            {!result.items.length && <div className="no-result-note"><p>可以放宽中文版本要求，选择其他人物或派系，或直接查看书库当前收录的内容。</p><Link href="/catalog" className="text-link">浏览全部作品<Icon name="arrow" size={16} /></Link></div>}
            <div className="recommend-list">{result.items.map((item, index) => {
              const saved = shelf.entries.some(entry => entry.id === item.work.id);
              const scores = displayRankingScores(item.retrieval);
              return <article className="recommend-card" key={item.work.id}>
                <span className="recommend-number">{String(index + 1).padStart(2, "0")}</span>
                <Link className="recommend-book-cover" href={`/works/${item.work.id}`} aria-label={`查看 ${item.work.title}`}><BookCover category={item.work.category} title={item.work.title} /></Link>
                <div className="recommend-card-content">
                  <span className="eyebrow">{categoryInfo(item.work.category)?.name}</span><h3><Link href={`/works/${item.work.id}`}>{item.work.chineseTitle || item.work.title}</Link></h3>
                  <p className="original-title">{item.work.chineseTitle ? item.work.title : item.work.author}</p>
                  {item.work.chineseTitleStatus === "working" && <span className="status-tag" style={{ marginTop: 7 }}>参考译名 · 译本待核</span>}
                  <p className="recommend-reason">{item.reason}</p>
                  <p className="recommend-evidence">来源依据：{item.evidenceIds.length} 项已关联记录，可在作品页核对。</p>
                  {scores && <details className="retrieval-scores"><summary>查看排序依据</summary><dl><div><dt>BM25</dt><dd>{scores.bm25}</dd></div><div><dt>RRF</dt><dd>{scores.rrf}</dd></div><div><dt>特征分</dt><dd>{scores.feature}</dd></div></dl><p>分数用于本次候选排序，并非推荐置信度或事实真实性概率。不同策略与查询的分数不宜直接比较。</p></details>}
                  <div className="recommend-card-actions" style={{flexWrap:"wrap"}}><Link href={"/read/"+item.work.id} className="text-link">选择阅读方式</Link><Link href={`/works/${item.work.id}`} className="text-link">查看作品与来源<Icon name="arrow" size={15} /></Link><button className="button button-small button-secondary" disabled={!shelf.ready || shelf.busy} onClick={() => void shelf.toggle(item.work)}><Icon name={saved ? "check" : "bookmark"} size={15} />{saved ? "已收藏" : "收藏"}</button></div>
                </div>
              </article>;
            })}</div>
            <details className="run-details"><summary>查看本次检索过程</summary>
              {result.trace?.length ? <ol className="run-trace">{result.trace.map(step => <li key={step.sequence}><span className="trace-sequence">{String(step.sequence).padStart(2, "0")}</span><div><strong>{TRACE_ACTIONS[step.action] ?? step.action}</strong><p>{step.detail}</p></div><span className="trace-status">{TRACE_STATUSES[step.status] ?? step.status}<small>{step.elapsedMs} ms</small></span></li>)}</ol>
                : <ol>{result.steps.map((step, index) => <li key={index}><Icon name="check" size={13} /><span>{step.name}</span><span>{step.status}</span></li>)}</ol>}
              <p>此处展示服务端记录的动作与结果摘要。</p>
              {result.execution?.corpusRevision && <p>目录版本：{result.execution.corpusRevision}</p>}
              <p>运行编号：{result.runId}</p>
            </details>
  </>;
}
