"use client";

import { useEffect, useState } from "react";
import Link from "next/link";
import { listDocuments, type DocumentItem } from "@/lib/document-import";
import { type Job, scopeLabels, stateLabels, jobsPath, active, stamp } from "@/lib/translation-api";
import { Problem, useRecord, TranslationSession } from "./translation-session";
import styles from "./translation.module.css";

export function useTitles(token:string) {
  const [titles,set]=useState<Map<string,DocumentItem>>(new Map());
  useEffect(()=>{
    const ctrl=new AbortController();
    listDocuments({csrfToken:token},ctrl.signal).then(rows=>{
      if (!ctrl.signal.aborted) set(new Map(rows.filter(row=>row.available && row.revisionId)
        .map(row=>[row.revisionId!,row])));
    }).catch(()=>{});
    return ()=>ctrl.abort();
  },[token]);
  return titles;
}

export function TranslationHistory() {
  return <section className={`container page-container ${styles.page}`}>
    <header className="page-heading">
      <span className="eyebrow">LoreAtlas　/　TRANSLATIONS</span>
      <h1>翻译记录</h1>
      <p>从私有书库打开获准翻译的版本，进入「逐章阅读」即可开始。这里只列出最近 100 条任务中的可访问记录。</p>
      <div className={styles.row}>
        <Link className="text-link" href="/library">返回私有书库</Link>
        <Link className="text-link" href="/glossary">战锤术语库</Link>
      </div>
    </header>
    <TranslationSession>{token=><Jobs token={token}/>}</TranslationSession>
  </section>;
}

function Jobs({token}:{token:string}) {
  const {data,error,reload}=useRecord<{items:Job[]}>(jobsPath,token);
  const titles=useTitles(token);
  const [needle,filter]=useState("");
  const rows=data?.items.filter(job=>
    [titles.get(job.revisionId)?.title,job.model,job.glossaryVersion,job.jobId,stateLabels[job.status]]
      .some(v=>v?.toLowerCase().includes(needle.trim().toLowerCase())));
  useEffect(()=>{
    const timer=setTimeout(reload,data?.items.some(active)?4000:30_000);
    window.addEventListener("focus",reload);
    return ()=>{clearTimeout(timer); window.removeEventListener("focus",reload)};
  },[data,reload]);
  if (!rows) return error?<Problem message={error} retry={reload}/>:<p role="status">正在核对任务…</p>;
  return <>
    <div className={styles.between}>
      <input className={styles.field} type="search" aria-label="筛选任务" placeholder="书名、状态、模型或词表版本"
        value={needle} onChange={e=>filter(e.target.value)}/>
      <button className="text-link inline-button" onClick={reload}>刷新记录</button>
    </div>
    {!rows.length && <p className={styles.empty}>{needle?"没有符合条件的任务。":"还没有翻译记录。"}</p>}
    {rows.map(job=><Link className={styles.entry} key={job.jobId} href={"/translations/"+job.jobId}>
      <span className={styles.quiet}>{stamp(job.createdAt)}</span>
      <span>
        <strong>{titles.get(job.revisionId)?.title??"任务 "+job.jobId.slice(0,8)}</strong>
        <span className={styles.quiet}>{job.parentJobId?"局部重译":scopeLabels[job.scope]}　·　{job.model}</span>
      </span>
      <span>{stateLabels[job.status]}　{job.completed} / {job.total} 段</span>
      <span className="text-link">对照阅读 →</span>
    </Link>)}
  </>;
}
