"use client";

import Link from "next/link";
import { useState } from "react";
import { ranges } from "@/lib/alignment";
import { saveText } from "@/lib/glossary-csv";
import { desk, type Job, jobPath, type Segment } from "@/lib/translation-api";
import type { GlossarySnapshot } from "./glossary-editor";
import { QuoteConfirm } from "./translation-launcher";
import { Problem, useAction, useRecord, VersionSelector } from "./translation-session";
import styles from "./translation.module.css";

type Context={token:string; job:Job};
type Impact={ordinals:number[];lockedOrdinals:number[]};

export function TranslationReview({token,job,rows,jump}:Context & {rows:Segment[];jump:(n:number)=>void}) {
  const [open,set]=useState(false);
  const [folded,fold]=useState(false);
  const issues=rows.filter(row=>row.findings?.some(f=>!f.reason));
  const candidates=rows.filter(row=>row.candidate);
  return <section className={styles.review} aria-label="译审工具">
    <button className={styles.fold} aria-expanded={folded} onClick={()=>fold(!folded)}>
      <span>{job.canExport?"本页译审与导出":"本页译审"}</span>
      <span>{issues.length} 段提醒 · {candidates.length} 段候选　{folded?"−":"＋"}</span>
    </button>
    <div className={styles.expandable} data-expanded={folded}>
    <div className={styles.between}>
      <div className={styles.row}>
        <span className="eyebrow">本页译审</span>
        <select className={styles.compact} aria-label="定位待处理段落" value="" disabled={!issues.length&&!candidates.length}
          onChange={e=>jump(Number(e.target.value))}>
          <option value="" disabled>{issues.length} 段提醒 · {candidates.length} 段候选</option>
          {issues.map(r=><option key={"f"+r.ordinal} value={r.ordinal}>第 {r.ordinal+1} 段 · {r.findings.find(f=>!f.reason)?.message}</option>)}
          {candidates.map(r=><option key={"c"+r.ordinal} value={r.ordinal}>第 {r.ordinal+1} 段 · 待选译文</option>)}
        </select>
        {!job.parentJobId && <button className={styles.chip} aria-expanded={open} onClick={()=>set(!open)}>按术语重译</button>}
      </div>
      {job.canExport && <ExportFile {...{token,job}}/>}
    </div>
    {open && <ImpactPanel {...{token,job,jump}}/>}
    </div>
  </section>;
}

function ImpactPanel({job,token,jump}:Context & {jump:(n:number)=>void}) {
  const [version,choose]=useState(job.glossaryVersion);
  const [ids,setIds]=useState<string[]>([]);
  const [impact,set]=useState<Impact>();
  const [filter,search]=useState("");
  const {data,error,reload}=useRecord<GlossarySnapshot>("/api/v1/glossaries/"+encodeURIComponent(job.glossaryVersion),token);
  const {run,message,pending}=useAction();
  const needle=filter.trim().toLowerCase();
  function preview() {
    set(undefined);
    run(signal=>desk<Impact>(jobPath(job.jobId)+"/impact",token,signal,{termIds:ids,glossaryVersion:version}),set);
  }
  return <fieldset className={styles.columns} disabled={pending}>
    <div className={styles.stack}>
      <h2>核对此任务的术语</h2>
      <p className={styles.quiet}>不勾选时，自动比较当前版本与所选词表。也可从原词表指定最多 64 条，按引用范围重译。未关联书目的文件只匹配通用词条。</p>
      <input type="search" value={filter} placeholder="查找译稿中的术语" aria-label="筛选原词表" onChange={e=>search(e.target.value)}/>
      <Problem message={error} retry={reload}/>
      {data && <div className={styles.list}>
        {data.terms.filter(t=>[t.original,t.translation,...t.aliases].some(v=>v.toLowerCase().includes(needle))).map(t=>
          <label key={t.id} className={styles.check}>
            <input type="checkbox" checked={ids.includes(t.id)} disabled={ids.length>=64 && !ids.includes(t.id)}
              onChange={e=>{set(undefined);setIds(e.target.checked?[...ids,t.id]:ids.filter(v=>v!==t.id))}}/>
            {t.original} · {t.translation} {t.universe?.toUpperCase()}
          </label>)}
      </div>}
    </div>
    <div className={styles.stack}>
      <VersionSelector token={token} value={version} choose={v=>{choose(v);set(undefined)}}/>
      <div className={styles.row}>
        <button className="button button-secondary" onClick={preview}>预览影响范围</button>
        <Link className="text-link" href="/glossary" target="_blank" rel="noopener noreferrer">管理词表 ↗</Link>
      </div>
      <Problem message={message}/>
      {impact && <>
        <p role="status">可重译 {impact.ordinals.length} 段 · 排除锁定 {impact.lockedOrdinals.length} 段</p>
        {!!impact.lockedOrdinals.length && <p className={styles.quiet}>锁定段号　{ranges(impact.lockedOrdinals)}</p>}
        {!!impact.ordinals.length && <>
          <p>段号　{ranges(impact.ordinals)}</p>
          <div><button className="text-link inline-button" onClick={()=>jump(impact.ordinals[0])}>查看首个受影响段落 ↓</button></div>
          {impact.ordinals.length>1000?<p role="alert">每次最多重译 1,000 段，请缩小术语范围。</p>:
            <Retranslate {...{token,job}} version={version} ordinals={impact.ordinals}/>}
        </>}
      </>}
    </div>
  </fieldset>;
}

export function Retranslate({job,token,version,ordinals}:Context & {version:string;ordinals:number[]}) {
  return <div className={styles.stack}>
    <p className={styles.quiet}>重译另建任务。新译文将在原任务中列为候选，逐段接受后才会替换现有文本。</p>
    <QuoteConfirm token={token} key={version+":"+ordinals.join(",")} plan={{revisionId:job.revisionId,
      parentJobId:job.jobId,scope:"selection",glossaryVersion:version,ordinals}}/>
  </div>;
}

function ExportFile({token,job}:Context) {
  const [format,select]=useState("bilingual");
  const {pending,message,run}=useAction();
  return <fieldset className={styles.row} disabled={pending}>
    <select className={styles.compact} aria-label="导出格式" value={format} onChange={e=>select(e.target.value)}>
      <option value="bilingual">双语对照 · TXT</option>
      <option value="translation">中文译文 · TXT</option>
      <option value="glossary">任务词表 · CSV</option>
      <option value="notes">个人笔记 · TXT</option>
    </select>
    <button className={styles.chip} onClick={()=>run(
      signal=>desk<{content:string;filename:string}>(jobPath(job.jobId)+"/export?format="+format,token,signal),
      file=>saveText(file.filename,file.content,format==="glossary"))}>导出文件</button>
    <Problem message={message}/>
  </fieldset>;
}
