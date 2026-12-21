"use client";

import { useEffect, useState } from "react";
import { mergeIds } from "@/lib/alignment";
import { desk, type Job, jobPath, type Page, type Revision, type Segment, stamp } from "@/lib/translation-api";
import { Problem, useAction, useRecord, VersionSelector } from "./translation-session";
import { Retranslate } from "./translation-review";
import styles from "./translation.module.css";

type Props={row:Segment;job:Job;token:string;reload:()=>void};
type Mutation={action:string;text?:string;code?:string;restoreVersion?:number};
type Change=(mutation:Mutation)=>void;
const labels:Record<string,string>={edit:"人工改译",lock:"锁定",unlock:"解锁",restore:"恢复版本",note:"批注",
  accept:"采纳候选",reject:"舍弃候选",review:"审核",dismiss:"排除误报",candidate:"收到候选"};

export function RevisionPanel({row,job,token,reload}:Props) {
  const [base,select]=useState(row);
  const [saved,confirm]=useState<{version:number;action:string}>();
  const [history,compare]=useState(false);
  const [redo,request]=useState(false);
  const [version,choose]=useState(job.glossaryVersion);
  const [draft,setText]=useState(row.target??"");
  const [note,setNote]=useState(row.note??"");
  const {run,message,pending}=useAction();
  const path=jobPath(job.jobId)+"/segments/"+row.ordinal;
  const stale=base.editVersion!==row.editVersion;
  const accept=(latest:Segment)=>{
    select(latest);setText(latest.target??"");setNote(latest.note??"");confirm(undefined);
  };
  // Never discard a local draft when a candidate arrives or another tab saves.
  useEffect(()=>{
    if (saved && row.editVersion>=saved.version) {
      select(row);confirm(undefined);
      if (saved.action!=="note") setText(row.target??"");
      if (saved.action!=="edit") setNote(row.note??"");
    }
  },[saved,row]);
  const revise:Change=mutation=>run(
    signal=>desk<{version:number}>(path+"/revise",token,signal,{...mutation,baseVersion:base.editVersion}),
    result=>{confirm({version:result.version,action:mutation.action});reload()});
  const blocked=base.findings.some(f=>f.severity==="error" && !f.reason);
  const textChanged=draft!==base.target,noteChanged=note!==(base.note??"");
  const dirty=textChanged || noteChanged;
  return <div className={styles.panel}>
    <div className={styles.between}>
      <h3>第 {base.ordinal+1} 段 · 修订 {base.editVersion}</h3>
      <button className="text-link inline-button" onClick={reload}>核对最新版本</button>
    </div>
    {stale && saved===undefined && <p role="alert" className={styles.warning}>本段有更新，请先复制待保留的改动。{"　"}
      <button className="text-link inline-button" onClick={()=>accept(row)}>放弃草稿并读取新版</button></p>}
    <Problem message={message}/>
    <fieldset className={styles.stack} disabled={pending||stale||saved!==undefined}>
      {base.targetIds.length!==1 || base.targetIds[0]!==base.ordinal ?
        <p className={styles.warning}>这里修订的是译段 {base.ordinal+1} 的独立稿件。对照栏按当前对齐关系展示。</p>:null}
      <div className={styles.columns}>
        <label>本段译稿<textarea value={draft} maxLength={12000} readOnly={base.locked} onChange={e=>setText(e.target.value)}/></label>
        <label>个人批注<textarea value={note} maxLength={2000} onChange={e=>setNote(e.target.value)}/></label>
      </div>
      <div className={styles.row}>
        <button className="button button-primary button-small" disabled={base.locked||!textChanged||!draft.trim()}
          onClick={()=>revise({action:"edit",text:draft})}>保存改译</button>
        <button className={styles.chip} disabled={!noteChanged} onClick={()=>revise({action:"note",text:note})}>保存批注</button>
        <button className="text-link inline-button" aria-expanded={history} onClick={()=>compare(!history)}>版本对比</button>
        {dirty && <button className="text-link inline-button" onClick={()=>accept(base)}>放弃草稿</button>}
      </div>
      <fieldset disabled={dirty} className={styles.stack}>
        <div className={styles.row}>
          <button className={styles.chip} onClick={()=>revise({action:base.locked?"unlock":"lock"})}>
            {base.locked?"解除锁定":"锁定译文"}</button>
          <button className={styles.chip} disabled={blocked||base.reviewed} onClick={()=>revise({action:"review"})}>
            {base.reviewed?"已审":"标为已审"}</button>
          {!base.locked && !job.parentJobId && <button className={styles.chip} aria-expanded={redo}
            onClick={()=>request(!redo)}>重译本段</button>}
        </div>
        {blocked && <p className={styles.warning}>请处理严重问题后再标为已审。</p>}
        {base.findings.map(f=><div className={styles.stack} key={f.code}>
          <p className={f.reason?styles.quiet:styles.warning}>{f.severity==="error"?"严重":"提醒"} · {f.message}</p>
          {f.reason?<p className={styles.quiet}>已排除 · {f.reason}</p>:
            <form className={styles.row} onSubmit={e=>{
              e.preventDefault();
              const text=String(new FormData(e.currentTarget).get("reason")??"").trim();
              if (text) revise({action:"dismiss",code:f.code,text});
            }}>
              <input className={styles.field} name="reason" aria-label={f.message+" · 误报理由"}
                required maxLength={500} placeholder="排除误报时请说明理由"/>
              <button className={styles.chip}>排除误报</button>
            </form>}
        </div>)}
        {base.candidate && <div className={styles.stack}>
          <h3>候选译文</h3>
          <blockquote className={styles.sample}>{base.candidate}</blockquote>
          <div className={styles.row}>
            <button className={styles.chip} disabled={base.locked} onClick={()=>revise({action:"accept"})}>接受候选</button>
            <button className={styles.chip} onClick={()=>revise({action:"reject"})}>舍弃候选</button>
          </div>
        </div>}
        {history && <History key={base.editVersion} {...{token,path,revise}} base={base}/>}
        {redo && !base.locked && <div className={styles.stack}>
          <VersionSelector token={token} value={version} choose={choose}/>
          <Retranslate {...{token,job,version}} ordinals={[base.ordinal]}/>
        </div>}
      </fieldset>
    </fieldset>
    <Alignment key={row.alignmentVersion} {...{row,job,token,reload}}/>
  </div>;
}

function History({base,path,token,revise}:{base:Segment;path:string;token:string;revise:Change}) {
  const [offset,page]=useState(0);
  const {data,error,reload}=useRecord<Page<Revision>>(path+"/history?offset="+offset+"&limit=10",token);
  return <div className={styles.stack}>
    <Problem message={error} retry={reload}/>
    {data?.items.map(r=><div key={r.version} className={styles.stack}>
      <div className={styles.between}>
        <span>版本 {r.version} · {r.version===0?"机器初译":labels[r.action]??"修订"}
          {r.createdAt && " · "+stamp(r.createdAt)} · {r.glossaryVersion}</span>
        {r.text!==base.target && <button className={styles.chip} disabled={base.locked}
          onClick={()=>revise({action:"restore",restoreVersion:r.version})}>恢复此译文</button>}
      </div>
      <blockquote className={styles.sample}>{r.text}</blockquote>
      {r.note && <p className={styles.quiet}>批注 · {r.note}</p>}
    </div>)}
    <div className={styles.row}>
      {offset>0 && <button className={styles.chip} onClick={()=>page(offset-10)}>较新版本</button>}
      {data && data.total>offset+10 && <button className={styles.chip} onClick={()=>page(offset+10)}>较早版本</button>}
    </div>
  </div>;
}

function Alignment({row,job,token,reload}:Props) {
  const {pending,run,message}=useAction();
  const [invalid,warn]=useState("");
  const [unresolved,toggle]=useState(!row.targetIds.length);
  const bounds=(ids:number[])=>[(ids[0]??row.ordinal)+1,(ids.at(-1)??row.ordinal)+1];
  const values=[...bounds(row.sourceIds),...bounds(row.targetIds)];
  return <details className={styles.details}>
    <summary>修正对齐 · 版本 {row.alignmentVersion}</summary>
    <p>使用任务段号，原文与译文各选同章连续 1 至 32 段。重置会把关联组恢复为逐段对照。</p>
    <form onSubmit={e=>{
      e.preventDefault();
      const form=new FormData(e.currentTarget);
      const num=(i:number)=>Number(form.get("n"+i))-1;
      const reset=(e.nativeEvent as SubmitEvent).submitter?.getAttribute("value")==="reset";
      try {
        const sourceIds=reset?[row.ordinal]:mergeIds(num(0),num(1));
        if (!sourceIds.includes(row.ordinal)) throw new RangeError("原文范围须包含当前段。");
        const targetIds=reset?[row.ordinal]:unresolved?[]:mergeIds(num(2),num(3));
        warn("");
        run(signal=>desk(jobPath(job.jobId)+"/alignment",token,signal,
          {expectedVersion:row.alignmentVersion,sourceIds,targetIds,reset}),reload);
      } catch(err) {warn(err instanceof RangeError?err.message:"请核对段号。")}
    }}>
      <fieldset className={styles.row} disabled={pending}>
        {["原文起始段","原文结束段","译文起始段","译文结束段"].map((label,i)=><label key={label}>{label}
          <input type="number" name={"n"+i} defaultValue={values[i]} min="1" max={job.total} required disabled={i>=2&&unresolved}/></label>)}
        <label className={styles.check}><input type="checkbox" checked={unresolved}
          onChange={e=>toggle(e.target.checked)}/>待对齐</label>
        <button className={styles.chip}>保存对齐</button>
        <button className={styles.chip} value="reset" formNoValidate>重置对齐</button>
      </fieldset>
      <Problem message={invalid||message}/>
    </form>
  </details>;
}
