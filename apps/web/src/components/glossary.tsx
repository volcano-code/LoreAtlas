"use client";

import { useState } from "react";
import Link from "next/link";
import { useSearchParams } from "next/navigation";
import { useApi } from "@/lib/use-api";
import { CATEGORIES, categoryInfo, safeExternalUrl } from "@/lib/catalogue";
import type { CategoryId, Source } from "@/lib/types";
import { WorldMark } from "./art";
import { GlossaryEditor } from "./glossary-editor";
import styles from "./glossary.module.css";

type Term = {id:string; original:string; translation:string; aliases:string[]; faction:string|null;
  universe:CategoryId; sourceIds:string[]};

export function Glossary() {
  const params=useSearchParams();
  const [world,setWorld]=useState<string>(categoryInfo(params.get("category")??"")?.id??"");
  const [query,setQuery]=useState("");
  const [selection,select]=useState("horus-lupercal-30k");
  const {data,error,retry,loading}=useApi<{version:string;terms:Term[]}>("/api/v1/glossaries/warhammer-1");
  const sources=useApi<{items:Source[]}>("/api/v1/sources");
  const needle=query.trim().toLowerCase();
  const rows=(data?.terms??[]).filter(t=>(!world||world===t.universe)
    && [t.original,t.translation,...t.aliases].some(x=>x.toLowerCase().includes(needle)))
    .sort((a,b)=>a.original.localeCompare(b.original,"en"));
  const current=rows.find(t=>t.id===selection)??rows[0];

  return <section className={`container page-container ${styles.index}`}>
    <header className="page-heading">
      <span className="eyebrow">LoreAtlas　 /　 Lexicon　·　Vol. 01</span>
      <h1>战锤术语库</h1>
      <p>查找人物与派系的原名、参考译名和别名。跨世界出现的词条分别列出，方便核对出处。</p>
    </header>
    <GlossaryEditor />
    <div className={styles.tools}>
      <input aria-label="查找术语" type="search" maxLength={120} value={query}
        onChange={e=>setQuery(e.target.value)} placeholder="搜索荷鲁斯、Horus、卢佩卡尔…"/>
      <div role="group" aria-label="所属世界">
        {[{id:"",name:"全部世界"},...CATEGORIES].map(c=><button key={c.id} aria-pressed={c.id===world}
            onClick={()=>setWorld(c.id)}>{c.name}</button>)}
      </div>
    </div>
    {error ? <p role="alert">暂时无法读取词表。<button className="inline-button" onClick={retry}>重试</button></p>
      : loading ? <p role="status">正在核对术语…</p> : !current ?
      <div className="state-panel"><p>当前范围内未找到术语。</p>
        <button className="button button-secondary" onClick={()=>{setQuery("");setWorld("")}}>清除筛选</button></div>
      : <div className={styles.columns}>
        <section>
          <div className={styles.count}><span aria-live="polite">{rows.length} 条记录</span><span>{data?.version}</span></div>
          <div className={styles.entries} aria-label="术语索引" role="group">
            {rows.map(t=><button key={t.id} aria-pressed={t.id===current.id} onClick={()=>select(t.id)}>
              <span>{t.translation}<small lang="en">{t.original}</small></span>
              <small style={{color:categoryInfo(t.universe)?.color}}>{categoryInfo(t.universe)?.name}</small>
            </button>)}
          </div>
        </section>
        <TermDetail key={current.id} term={current} sources={sources.data?.items} failed={!!sources.error} retry={sources.retry}/>
      </div>}
  </section>;
}

function TermDetail({term,sources,failed,retry}:{term:Term; sources?:Source[]; failed:boolean; retry:()=>void}) {
  const world=categoryInfo(term.universe);
  const entity=term.id.slice(0,-term.universe.length-1);
  return <article className={styles.detail}>
    <div style={{color:world?.color}}><WorldMark category={term.universe} className={styles.mark}/>
      <span>{world?.name}　 /　 {term.faction?"派系":"人物"}</span></div>
    <h2>{term.translation}</h2><p lang="en">{term.original}</p>
    <h3>别名与其他译法</h3>
    <p>{term.aliases.join("　·　")||"尚未收录"}</p>
    <h3>书目出处</h3>
    {failed ? <button className="inline-button" onClick={retry}>重新获取出处</button> : !sources ?
      <p role="status">正在查找来源…</p> : term.sourceIds.map(id=>{
        const source=sources.find(s=>s.id===id);
        const url=safeExternalUrl(source?.url);
        return source && url ? <a key={id} href={url} target="_blank" rel="noopener noreferrer">{source.title} ↗</a>
          : <p key={id}>来源暂不可用</p>;
      })}
    <small>以上书目供核对原名和作品关联。中文译名仅供参考。</small>
    <div className={styles.links}>
      <Link className="button button-primary" href={`/catalog?entity=${entity}&category=${term.universe}`}>查找相关作品</Link>
      <Link className="text-link" href={`/graph?entity=${entity}&category=${term.universe}`}>查看书目图谱</Link>
    </div>
  </article>;
}
