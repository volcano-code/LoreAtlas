"use client";

import Link from "next/link";
import { useEffect, useState } from "react";
import { desk, type Job, jobPath, scopeLabels, stateLabels, active, stamp, reason } from "@/lib/translation-api";
import { Problem, useAction, useRecord, TranslationSession } from "./translation-session";
import { useTitles } from "./translation-history";
import { ParallelReader } from "./parallel-reader";
import styles from "./translation.module.css";

// Keep amounts as decimal strings. The local tariff has no charge.
const yuan=(value:string)=>/^0(?:\.0+)?$/.test(value)?"0.00":value;

export function TranslationProgress({id}:{id:string}) {
  return <section className={`container page-container ${styles.page}`}>
    <nav className={styles.row} aria-label="返回书库">
      <Link className="text-link" href="/library">私有书库</Link><span>/</span>
      <Link className="text-link" href="/translations">翻译记录</Link>
    </nav>
    <TranslationSession>{token=><Progress key={id} {...{id,token}}/>}</TranslationSession>
  </section>;
}

function Progress({id,token}:{id:string;token:string}) {
  const titles=useTitles(token);
  const {data,error,reload}=useRecord<Job>(jobPath(id),token);
  const [updated,update]=useState<Job>();
  const [verifyCancel,ask]=useState(false);
  const {run,pending,message}=useAction();
  // A slow poll must never roll back a newer response from a control action.
  const job=data && updated && updated.version>data.version?updated:data;
  useEffect(()=>{
    const timer=setTimeout(reload,job&&active(job)?2000:15_000);
    window.addEventListener("focus",reload);
    window.addEventListener("pageshow",reload);
    return ()=>{
      clearTimeout(timer);
      window.removeEventListener("focus",reload);
      window.removeEventListener("pageshow",reload);
    };
  },[job,data,reload,error]);
  if (!job) return error?<Problem message={error} retry={reload}/>:<p role="status">正在读取任务…</p>;
  const {status,usage,parentJobId}=job;
  const file=titles.get(job.revisionId);
  const pdf=file?.format==="pdf";
  const control=(action:"pause"|"resume"|"cancel"|"retry")=>{
    ask(false);
    run(signal=>desk<Job>(jobPath(id)+"/control",token,signal,{action,expectedVersion:job.version}),
      result=>{update(result);reload()});
  };
  return <>
    <header className={styles.heading}>
      <div className={styles.between}>
        <h1>{file?.title??"对照阅读"}</h1>
        <span className="eyebrow">{parentJobId?"局部重译":pdf && job.scope==="chapter"?"本页":scopeLabels[job.scope]}　/　EN → 中文</span>
      </div>
      <p className={styles.quiet}>个人机器译稿 · 非官方出版物　/　{stamp(job.createdAt)}　/　{job.model}　/　<span title={job.glossaryVersion}>
        {job.glossaryVersion==="warhammer-1"?"战锤基础词表 · 01":
          job.glossaryVersion.startsWith("personal-")?"个人词表 · "+job.glossaryVersion.slice(9,17):job.glossaryVersion}</span></p>
      {parentJobId && <Link className="text-link" href={"/translations/"+parentJobId}>返回原任务审核候选译文 →</Link>}
    </header>
    <section className={styles.meter} aria-label="翻译进度">
      <div className={styles.between}>
        <div className={styles.row} role="status">
          <strong>{stateLabels[status]}</strong>
          <span>{job.completed} / {job.total} 段</span>
          <span>缓存命中 {job.cacheHits} 段</span>
          <span>已用 ¥{yuan(usage.cost)} · 上限 ¥{yuan(usage.maxCost)}</span>
        </div>
        <fieldset className={styles.row} disabled={pending}>
          {active(job) && <button className={styles.chip} onClick={()=>control("pause")}>暂停</button>}
          {(status==="paused"||status==="interrupted") && <button className={styles.chip} onClick={()=>control("resume")}>恢复</button>}
          {status==="failed" && <button className={styles.chip} onClick={()=>control("retry")}>重试失败段</button>}
          {(active(job)||["paused","interrupted","failed"].includes(status)) && (verifyCancel?
            <><button className={styles.chip} onClick={()=>control("cancel")}>确认取消任务</button>
              <button className="text-link inline-button" onClick={()=>ask(false)}>返回</button></>:
            <button className={styles.chip} onClick={()=>ask(true)}>取消任务</button>)}
          <button className="text-link inline-button" onClick={reload}>刷新记录</button>
        </fieldset>
      </div>
      <progress max={job.total||1} value={job.completed} aria-label="已完成段数"/>
      <p className={styles.quiet}>预估 {usage.estimatedTokens} tokens　/　实耗　输入 {usage.inputTokens} · 输出 {usage.outputTokens} · 缓存 {usage.cachedTokens}
        {yuan(usage.maxCost)==="0.00" && "　/　剩余费用上限 ¥0"}</p>
      {reason(job.reason) && <p className={styles.warning}>{reason(job.reason)}</p>}
      {status==="review_required" && <p className={styles.warning}>此批次的送达状态、结果或用量尚未确认。请联系维护者核对，系统不会自动重发。</p>}
      {job.pendingAttemptId && <p className={styles.quiet}>待核对批次　<code>{job.pendingAttemptId}</code></p>}
      {status==="failed" && <p className={styles.warning}>请检查本机服务与原文。重试将跳过已完成的段落。</p>}
      {status==="paused" && <p className={styles.quiet}>当前批次结束后可恢复。</p>}
      <Problem message={message}/>
    </section>
    <ParallelReader {...{job,token,pdf}}/>
  </>;
}
