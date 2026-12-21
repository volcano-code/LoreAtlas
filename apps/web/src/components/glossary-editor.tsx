"use client";

import { useState } from "react";
import { desk, DeskError, personalPath, standard } from "@/lib/translation-api";
import { exportTerms, saveText } from "@/lib/glossary-csv";
import { Problem, TranslationSession, useAction, useRecord, VersionSelector } from "./translation-session";
import styles from "./translation.module.css";

type Term={id:string; original:string; translation:string; aliases:string[]; universe:string|null};
export type GlossarySnapshot={version:string; terms:Term[]; preferredIds:string[]};
type Diff={added:number;changed:number;unchanged:number;conflicts:string[];version:string|null};

export function GlossaryEditor() {
  const [open,set]=useState(false);
  return <section className={styles.glossary}>
    <button className="button button-secondary" aria-expanded={open} onClick={()=>set(!open)}>个人词表</button>
    {open && <TranslationSession>{token=><Workbook token={token}/>}</TranslationSession>}
  </section>;
}

function Workbook({token}:{token:string}) {
  const [version,choose]=useState(standard);
  const [notice,setNotice]=useState("");
  const {data,error,reload}=useRecord<GlossarySnapshot>("/api/v1/glossaries/"+encodeURIComponent(version),token);
  return <div className={styles.stack}>
    <div className={styles.row}>
      <VersionSelector key={notice} token={token} value={version} choose={v=>{choose(v); setNotice("")}}/>
      <button disabled={!data} className="text-link inline-button" onClick={()=>
        data && saveText("loreatlas-glossary.csv",exportTerms(data.terms),true)}>下载此版本 CSV</button>
    </div>
    <p className={styles.quiet}>选定一个版本作为底本。保存后可在翻译或重译时选用，已有任务继续沿用原版本。</p>
    {notice && <p role="status" className={styles.success}>{notice}</p>}
    <Problem message={error} retry={reload}/>
    {data && <Editor key={version} token={token} snapshot={data} saved={v=>{choose(v);setNotice("已保存词表 · "+v)}}/>}
  </div>;
}

function Editor({token,snapshot,saved}:{token:string;snapshot:GlossarySnapshot;saved:(v:string)=>void}) {
  const {terms,preferredIds,version:baseVersion}=snapshot;
  const [filter,search]=useState("");
  const needle=filter.toLowerCase().trim();
  const rows=terms.filter(t=>[t.original,t.translation,...t.aliases].some(v=>v.toLowerCase().includes(needle)));
  const [selected,select]=useState(preferredIds);
  const [csv,setCsv]=useState("original,translation,universe\n");
  const [result,preview]=useState<Diff>();
  const {run,pending,message}=useAction();
  function change(text:string) { preview(undefined); setCsv(text) }
  function read(file:File) {
    preview(undefined);
    run(async ()=>{
      if (file.size>262144) throw new DeskError("请选择不超过 65,536 字符的 CSV 文件。");
      const text=new TextDecoder("utf-8",{fatal:true}).decode(await file.arrayBuffer());
      if (text.length>65536) throw new DeskError("请选择不超过 65,536 字符的 CSV 文件。");
      return text;
    },change);
  }
  const disabled=!result || result.conflicts.length>0 || !result.added && !result.changed;
  function upload(dryRun:boolean) {
    if (!dryRun && disabled) return;
    run(signal=>desk<Diff>(personalPath+"/import",token,signal,{baseVersion,csv,dryRun}),diff=>{
      if (!dryRun && diff.version) saved(diff.version);
      else preview(diff);
    });
  }
  const addTerm=(term:Term)=>change(csv.trimEnd()+"\n"+exportTerms([term]).split("\r\n")[1]+"\n");
  return <>
    <fieldset disabled={pending} className={styles.columns}>
      <div className={styles.stack}>
        <label>筛选词条 · {rows.length} 条
          <input type="search" value={filter} placeholder="原名、译名或别名" onChange={e=>search(e.target.value)}/></label>
        <div className={styles.list}>{rows.map(t=><div className={styles.between} key={t.id}>
          <label className={styles.check}>
            <input type="checkbox" checked={selected.includes(t.id)} disabled={selected.length>=64 && !selected.includes(t.id)}
              onChange={e=>select(e.target.checked?[...selected,t.id]:selected.filter(id=>id!==t.id))}/>
            <span>{t.original} · {t.translation} <small>{t.universe?.toUpperCase()??"通用"}</small></span>
          </label>
          <button className="text-link inline-button" onClick={()=>addTerm(t)}>加入 CSV</button>
        </div>)}</div>
        <div className={styles.row}>
          <button className="button button-secondary" disabled={!selected.length}
            onClick={()=>run(signal=>desk<GlossarySnapshot>(personalPath,token,signal,
              {baseVersion,preferredIds:selected}),data=>saved(data.version))}>保存偏好</button>
          <span className={styles.quiet}>已选 {selected.length} / 64 · 有歧义时优先采用</span>
        </div>
      </div>
      <div className={styles.stack}>
        <div className={styles.stack}>
          <a className="text-link" href="/warhammer-terms.csv" download>下载战锤参考词表 ↓</a>
          <p className={styles.quiet}>通用词条适用于未关联书目的文件。译名仅供参考，未经官方审定。请先预览差异，再保存。</p>
        </div>
        <label>导入 UTF-8 词表<input type="file" accept=".csv,text/csv"
          onChange={e=>{const f=e.target.files?.[0]; if(f) read(f); e.target.value=""}}/></label>
        <p className={styles.quiet}>每行填写原名、译名、世界。世界可留空或填 30k、40k、aos、fantasy。留空即通用。合并后最多 256 条。</p>
        <label>CSV 内容<textarea rows={6} spellCheck={false} maxLength={65536} value={csv} onChange={e=>change(e.target.value)}/></label>
        {result && <p role="status">新增 {result.added} · 修改 {result.changed} · 不变 {result.unchanged}</p>}
        {!!result?.conflicts.length && <p role="alert" className={styles.warning}>存在冲突，请核对同名词、别名或译名。{result.conflicts.join("、")}</p>}
        <div className={styles.row}>
          <button className="button button-secondary" onClick={()=>upload(true)}>预览差异</button>
          <button className="button button-primary" disabled={disabled} onClick={()=>upload(false)}>保存新版本</button>
        </div>
      </div>
    </fieldset>
    <Problem message={message}/>
  </>;
}
