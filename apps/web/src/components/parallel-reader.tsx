"use client";

import { useEffect, useRef, useState } from "react";
import { mapAnchor, ranges } from "@/lib/alignment";
import { type Job, jobPath, type Page, type Segment } from "@/lib/translation-api";
import { Problem, useRecord } from "./translation-session";
import { TranslationReview } from "./translation-review";
import { RevisionPanel } from "./revision-panel";
import styles from "./translation.module.css";

const limit=20;
const modes=["对照","原文","中文"] as const;
const segments=(id:string,offset:number,size=limit)=>jobPath(id)+"/segments?offset="+offset+"&limit="+size;
type Jump=(n:number)=>void;

export function ParallelReader({job,token,pdf}:{job:Job;token:string;pdf:boolean}) {
  const [anchor,select]=useState(0);
  const [mode,view]=useState<typeof modes[number]>("对照");
  const [size,zoom]=useState(18);
  const [marks,bookmark]=useState<number[]>([]);
  const [editor,edit]=useState<number>();
  const [move,locate]=useState(0);
  const marked=marks.includes(anchor);
  const offset=Math.floor(anchor/limit)*limit;
  const {data,error,reload}=useRecord<Page<Segment>>(segments(job.jobId,offset),token,job.version);
  const current=useRef<HTMLElement>(null);
  const requested=useRef(false);
  const jump:Jump=n=>{
    if (n<0 || n>=job.total || !Number.isSafeInteger(n)) return;
    if (n<offset || n>=offset+limit) edit(undefined);
    requested.current=true;
    select(n);locate(x=>x+1);
  };
  useEffect(()=>{
    if (!requested.current || !current.current || !data) return;
    requested.current=false;
    current.current.focus({preventScroll:true});
    current.current.scrollIntoView({block:"center",behavior:"instant"});
  },[data,move]);
  useEffect(()=>{
    window.addEventListener("focus",reload);
    return ()=>window.removeEventListener("focus",reload);
  },[reload]);
  const pager=<div className={styles.row}>
    <button className={styles.chip} disabled={!offset} onClick={()=>jump(offset-limit)}>上一页</button>
    <span className={styles.quiet}>{offset/limit+1} / {Math.ceil(job.total/limit)}</span>
    <button className={styles.chip} disabled={offset+limit>=job.total} onClick={()=>jump(offset+limit)}>下一页</button>
  </div>;
  return <section aria-label="双语对照">
    {job.failedOrdinal!==null && <button className="text-link inline-button" onClick={()=>jump(job.failedOrdinal!)}>
      定位失败段 · 第 {job.failedOrdinal+1} 段 ↓</button>}
    {data && <TranslationReview {...{token,job,jump}} rows={data.items}/>}
    <div className={styles.tools}>
      <div className={styles.row}>
        {modes.map(m=><button key={m} className={styles.chip} aria-pressed={m===mode}
          onClick={()=>{view(m);jump(anchor)}}>{m}</button>)}
        <button className={styles.chip} aria-label="减小字号" disabled={size<=14}
          onClick={()=>{zoom(size-2);jump(anchor)}}>A−</button>
        <button className={styles.chip} aria-label="增大字号" disabled={size>=30}
          onClick={()=>{zoom(size+2);jump(anchor)}}>A+</button>
      </div>
      <div className={styles.row}>
        {job.scope==="book" && <Chapters id={job.jobId} {...{token,jump,pdf}}/>}
        <form className={styles.row} onSubmit={e=>{
          e.preventDefault(); jump(Number(new FormData(e.currentTarget).get("ordinal"))-1);
        }}>
          <input key={anchor} type="number" required min="1" max={job.total} name="ordinal" aria-label="任务段号" defaultValue={anchor+1}/>
          <button className={styles.chip}>跳段</button>
        </form>
        <button className={styles.chip} onClick={()=>bookmark(marked?marks.filter(n=>n!==anchor):[...marks,anchor])}>
          {marked?"移除书签":"添加书签"}</button>
        <select aria-label="对照书签" disabled={!marks.length} className={styles.compact} value=""
          onChange={e=>jump(Number(e.target.value))}>
          <option value="" disabled>本次书签 · {marks.length}</option>
          {marks.map(n=><option value={n} key={n}>第 {n+1} 段</option>)}
        </select>
      </div>
    </div>
    <div className={styles.between}>
      <p className={styles.quiet}>点选段落或用 ↑ ↓ 定位。书签仅本次保留。</p>
      {job.total>limit && pager}
    </div>
    {error?<Problem message={error} retry={reload}/>:!data?<p role="status">正在读取对照稿…</p>:
      <div className={styles.folio}>
        {data.items.map(row=>{
          const {ordinal:n,source,target}=row;
          const issues=row.findings?.filter(f=>!f.reason).length;
          const focused=anchor===n;
          const open=editor===n;
          const group=!!source && row.sourceIds?.length>1;
          const related=group && row.sourceIds.includes(anchor);
          const targets=source?mapAnchor(n,row.alignmentVersion,"source",[row]):null;
          const visible=!group||n===Math.max(offset,row.sourceIds[0]);
          return <article className={styles.segment} key={n} ref={focused?current:null}
            tabIndex={0} data-ordinal={n} data-linked={related} aria-current={focused?"location":undefined}
            onClick={()=>select(n)} onFocus={e=>{if (e.target===e.currentTarget) select(n)}}
            onKeyDown={e=>{
              if (e.target!==e.currentTarget) return;
              if (e.key==="ArrowDown"||e.key==="ArrowUp") {
                e.preventDefault();jump(n+(e.key==="ArrowDown"?1:-1));
              }
            }}>
            <div className={styles.between}>
              <span className={styles.number}>{String(n+1).padStart(3,"0")}　·　第 {row.chapter+1} {pdf?"页":`章　·　段 ${row.block+1}`}
                {marks.includes(n)?"　◆":""}</span>
              <div className={styles.row}>
                {!!issues && <span className={styles.warning}>提醒 {issues}</span>}
                {!!row.editVersion && <span>修订 {row.editVersion}</span>}
                {row.candidate && <span className={styles.success}>候选待选</span>}
                {row.note && <span>有批注</span>}
                {row.locked && <span>锁定</span>}
                {row.reviewed && <span className={styles.success}>已审</span>}
                {source && target && <button className="text-link inline-button" aria-expanded={open}
                  onClick={()=>edit(open?undefined:n)}>{open?"收起修订":"修订"}</button>}
              </div>
            </div>
            <div className={mode==="对照"?styles.pair:styles.single} style={{fontSize:size}}>
              {mode!=="中文" && <p lang="en">{source??"等待处理"}</p>}
              {mode!=="原文" && (!targets?<p className={styles.quiet}>{target?"待对齐 · 已保留本段译稿":"暂无译文"}</p>:
                !visible?<button className="text-link inline-button" onClick={e=>{
                  e.stopPropagation();jump(row.sourceIds[0]);
                }}>见合译段 {ranges(targets)} ↑</button>:
                <Target {...{job,token,targets,jump,row}} rows={data.items}/>)}
            </div>
            {open && source && target && <RevisionPanel {...{row,job,token,reload}}/>}
          </article>;
        })}
      </div>}
    <div className={styles.between}>
      <span className={styles.quiet}>第 {offset+1}–{Math.min(job.total,offset+limit)} 段 · 共 {job.total} 段</span>
      {offset+limit<job.total && <button className={styles.chip} onClick={()=>jump(offset+limit)}>继续阅读 →</button>}
    </div>
  </section>;
}

function Chapters({id,token,jump,pdf}:{id:string;token:string;jump:Jump;pdf:boolean}) {
  const {data}=useRecord<{items:{chapter:number;ordinal:number}[]}>(jobPath(id)+"/chapters",token);
  return data?<select aria-label="按章节或页码定位" className={styles.compact} value="" onChange={e=>jump(Number(e.target.value))}>
    <option disabled value="">目录</option>
    {data.items.map(({chapter,ordinal})=><option key={chapter} value={ordinal}>第 {chapter+1} {pdf?"页":"章"}</option>)}
  </select>:null;
}

type TargetProps={job:Job;token:string;targets:number[];row:Segment;rows:Segment[];jump:Jump};
function Target(props:TargetProps) {
  const {targets,row,rows,jump}=props;
  if (targets.some(n=>!rows.some(r=>r.ordinal===n))) return <CrossPage {...props}/>;
  return <div>
    {(row.sourceIds.length!==1||targets.length!==1||targets[0]!==row.ordinal) &&
      <span className={styles.quiet}>原文 {ranges(row.sourceIds)} → 译文 {ranges(targets)}</span>}
    {targets.map(n=>{
      const aligned=rows.find(r=>r.ordinal===n);
      return <div key={n}>
        {aligned?.alignmentVersion===row.alignmentVersion?<p>{aligned.target??"暂无译文"}</p>:
          <span className={styles.warning}>对齐版本已变化，请刷新。</span>}
        {n!==row.ordinal && <button className="text-link inline-button" onClick={e=>{
          e.stopPropagation();jump(n);
        }}>定位译段 {n+1} →</button>}
      </div>;
    })}
  </div>;
}

function CrossPage(props:TargetProps) {
  const {job,token,targets,row}=props;
  const {data,error,reload}=useRecord<Page<Segment>>(segments(job.jobId,targets[0],targets.length),token,row.alignmentVersion);
  if (error) return <Problem message={error} retry={reload}/>;
  if (!data) return <span className={styles.quiet}>正在读取跨页译文…</span>;
  if (!targets.every(n=>data.items.some(r=>r.ordinal===n))) return <span className={styles.warning}>跨页译文不完整</span>;
  return <Target {...props} rows={data.items}/>;
}
