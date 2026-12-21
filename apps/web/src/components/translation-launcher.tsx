"use client";

import Link from "next/link";
import { useRouter } from "next/navigation";
import { useEffect, useRef, useState } from "react";
import { type Capabilities, desk, type Job, jobsPath, type Plan, type Quote, scopeLabels, standard } from "@/lib/translation-api";
import { Problem, useAction, useRecord, VersionSelector } from "./translation-session";
import styles from "./translation.module.css";

type Chapter={
  token:string; revisionId:string; title:string; index:number; block:number; paragraphs:string[];
  pdf:boolean; total:number;
};

export function TranslationLauncher(props:Chapter) {
  const [open,setOpen]=useState(false);
  const {data}=useRecord<Capabilities>(jobsPath+"/capabilities?revisionId="+encodeURIComponent(props.revisionId),props.token);
  if (!data?.canTranslate) return null;
  if (!data.enabled || data.provider!=="ollama")
    return <span className={styles.quiet}>本站未启用本机翻译</span>;
  return <div className={styles.launch}>
    <button onClick={()=>setOpen(true)}>英译中</button>
    {open && <LaunchDialog {...props} model={data.model} close={()=>setOpen(false)}/>}
  </div>;
}

function LaunchDialog({token,revisionId,title,index,block,total,paragraphs,pdf,model,close}:
  Chapter & {model:string;close:()=>void}) {
  const dialog=useRef<HTMLDialogElement>(null);
  useEffect(()=>{dialog.current?.showModal()},[]);
  const [scope,select]=useState<Plan["scope"]>("chapter");
  const [first,setFirst]=useState(String(block+1)),[last,setLast]=useState(String(block+1));
  const [glossaryVersion,choose]=useState(standard);
  const unit=pdf?"页":"章";
  const range=scope==="selection";
  const start=range?Number(first):1,end=range?Number(last):paragraphs.length;
  const valid=scope==="book" || (start>=1 && end>=start && end<=paragraphs.length
    && Number.isInteger(start) && Number.isInteger(end));
  const plan:Plan={
    revisionId,scope,glossaryVersion,
    ...(scope!=="book" && {chapter:index}),...(range && {fromBlock:start-1,toBlock:end-1}),
  };
  return <dialog className={styles.dialog} ref={dialog} aria-labelledby="translate-heading" onCancel={close}>
    <div className={styles.between}>
      <span className="eyebrow">EN　/　简体中文</span>
      <button className="text-link inline-button" onClick={close}>关闭</button>
    </div>
    <h2 id="translate-heading">{title}</h2>
    <div className={styles.row}>
      {(["selection","chapter","book"] as const).filter(s=>!pdf||s!=="selection").map(s=>
        <button key={s} className={styles.chip} aria-pressed={scope===s}
          onClick={()=>select(s)}>{s==="chapter"?"本"+unit:scopeLabels[s]}</button>)}
    </div>
    {range && <div className={styles.row}>
      <label>起始段<input type="number" min="1" max={paragraphs.length} value={first} onChange={e=>setFirst(e.target.value)}/></label>
      <label>结束段<input type="number" min="1" max={paragraphs.length} value={last} onChange={e=>setLast(e.target.value)}/></label>
    </div>}
    <p>{scope==="book"?`全部 ${total} ${unit}`:`第 ${index+1} ${unit}`}
      {!pdf && scope!=="book" && (range?` · 第 ${first}–${last} 段`:` · ${paragraphs.length} 段`)}
      {pdf && " · 每页合成一段，仅处理原生文字层，无法识别扫描图像。"}
    </p>
    {valid && paragraphs.length>0 && <blockquote className={styles.sample} lang="en">
      {scope==="book"?"当前"+unit+"节选 · ":""}{paragraphs[start-1].slice(0,200)}
      {paragraphs[start-1].length>200 || end>start?"…":""}
    </blockquote>}
    {!valid && <p role="alert">{paragraphs.length?"请检查段落范围。":"当前没有可翻译的文字。"}</p>}
    <div className={styles.row}>
      <VersionSelector {...{token,value:glossaryVersion,choose}}/>
      <Link href="/glossary" target="_blank" rel="noopener noreferrer" className="text-link">管理词表 ↗</Link>
    </div>
    <p className={styles.quiet}>本站模型 · {model}<br/>战锤专名易误译。未关联书目的文件只匹配通用词条，可先导入个人 CSV，将世界列留空。</p>
    {valid && <QuoteConfirm key={JSON.stringify(plan)} {...{token,plan}}/>}
  </dialog>;
}

export function QuoteConfirm({token,plan}:{token:string;plan:Plan}) {
  const router=useRouter();
  const [offer,setOffer]=useState<(Quote & {idempotencyKey:string})>();
  const [consent,agree]=useState(false),[expired,setExpired]=useState(false),[created,markCreated]=useState(false);
  const {run,pending,message}=useAction();
  useEffect(()=>{
    if (!offer) return;
    const id=setTimeout(()=>setExpired(true),Math.max(0,Date.parse(offer.expiresAt)-Date.now()));
    return ()=>clearTimeout(id);
  },[offer]);
  function preview() {
    run(signal=>desk<Quote>(jobsPath+"/quote",token,signal,plan),quote=>{
      agree(false); setExpired(false);
      setOffer({...quote,idempotencyKey:crypto.randomUUID()});
    });
  }
  function start() {
    if (!consent || !offer || created || !canStart) return;
    if (Date.parse(offer.expiresAt)<=Date.now()) return setExpired(true);
    run(signal=>desk<Job>(jobsPath,token,signal,{quoteId:offer.quoteId,consent,idempotencyKey:offer.idempotencyKey}),
      job=>{ markCreated(true); router.push("/translations/"+encodeURIComponent(job.jobId)) });
  }
  const canStart=offer && offer.provider==="ollama" && offer.currency==="CNY" &&
    /^0(\.0+)?$/.test(offer.maxCost) && Number.isFinite(Date.parse(offer.expiresAt));
  return <div className={styles.estimate}>
    <p>选定原文、必要上下文和术语仅交给书库主机的本机模型处理。机器译文供个人参考，未经官方审校。</p>
    {!offer || expired ? <>
      {expired && <p role="status">预估已过期，请重新预估。</p>}
      <button type="button" className="button button-secondary" onClick={preview} disabled={pending}>预估用量</button>
    </>:!canStart?<p role="alert">无法确认免费本机模型，已停止提交。</p>:<>
      <p role="status"><strong>{offer.segments} 段 · 费用上限 ¥{offer.maxCost}</strong>
        <br/>预估 {offer.estimatedTokens.toLocaleString()} tokens，实际用量以完成记录为准。</p>
      <p className={styles.quiet}>{offer.model} · {offer.tariffVersion} · 预估有效至 {new Date(offer.expiresAt).toLocaleTimeString("zh-CN")}</p>
      <label className={styles.check}><input type="checkbox" checked={consent} onChange={e=>agree(e.target.checked)}/>
        我确认使用本机模型处理上述内容，保存译文和用量。</label>
      <button type="button" className="button button-primary" disabled={!consent||pending||created} onClick={start}>
        {plan.parentJobId?"开始重译":"开始翻译"}
      </button>
    </>}
    <Problem message={message}/>
  </div>;
}
