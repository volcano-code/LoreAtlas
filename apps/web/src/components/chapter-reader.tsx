"use client";

import { useEffect, useRef, useState } from "react";
import { useRouter } from "next/navigation";
import { checkPermit, PermissionLost, readChapter, type Chapter } from "@/lib/library-api";
import { toggleAnchor, type Position } from "@/lib/reader-position";
import { compareAnchors, type Anchor } from "@/lib/reader-anchor";
import { TranslationLauncher } from "./translation-launcher";
import { ReadingSync } from "./reading-sync";
import { Icon } from "./icon";
import ui from "./local-reader.module.css";
import styles from "./library-reader.module.css";

type Props={revisionId:string; workId?:string; title:string; token:string|null; close:()=>void};
const at=(spineIndex:number,blockId=0):Anchor=>({spineIndex,blockId,graphemeOffset:0});

export function ChapterReader({revisionId,workId,title,token,close}:Props) {
  const router=useRouter();
  const [position,setPosition]=useState<Position>({anchor:at(0),bookmarks:[]});
  const [page,setPage]=useState<Chapter>();
  const [reload,setReload]=useState(0);
  const [error,setError]=useState("");
  const [paper,setPaper]=useState(false);
  const [size,setSize]=useState(19);
  const [query,setQuery]=useState("");
  const [textMode,setTextMode]=useState(false);
  const [batch,setBatch]=useState(0);
  const [loaded,setLoaded]=useState(false);
  const [lost,setLost]=useState(false);
  const focus=useRef<HTMLParagraphElement>(null);
  const {anchor,bookmarks}=position;
  const index=anchor.spineIndex;
  const selected=page?.index===index ? page : undefined;
  const pdf=page?.format==="pdf";
  const marked=bookmarks.some(m=>!compareAnchors(m,anchor));
  const unit=pdf ? "页" : "章";

  useEffect(()=>{
    const ctrl=new AbortController();
    const {signal}=ctrl;
    let timer:ReturnType<typeof setTimeout>;
    let expiry:ReturnType<typeof setTimeout>;
    function deny() {
      if (signal.aborted) return;
      ctrl.abort();
      setLost(true);
      setPage(undefined);
      setPosition({anchor:at(0),bookmarks:[]});
      router.replace(workId ? "/works/"+workId+"?access=expired" : "/library?access=expired");
    }
    function schedule(expiresAt:string) {
      const remaining=Date.parse(expiresAt)-Date.now();
      if (!(remaining>0)) return deny();
      clearTimeout(timer);
      clearTimeout(expiry);
      // Keep a separate deadline even if a network check stalls.
      if (remaining<2147483647) expiry=setTimeout(deny,remaining);
      timer=setTimeout(verify,15000);
    }
    let checking=false;
    async function verify() {
      if (checking || signal.aborted) return;
      checking=true;
      try {
        const permit=await checkPermit(revisionId,token,signal);
        if (!signal.aborted) schedule(permit.expiresAt);
      } catch { deny(); }
      finally { checking=false; }
    }
    if (lost) return;
    setError("");
    setLoaded(false);
    readChapter(revisionId,index,token,signal).then(data=>{
      if (signal.aborted) return;
      setPage(data);
      setLoaded(true);
      schedule(data.expiresAt);
      window.addEventListener("focus",verify);
      window.addEventListener("pageshow",verify);
    }).catch(e=>{
      if (signal.aborted) return;
      if (e instanceof PermissionLost) deny();
      else {setPage(undefined);setError("这一"+unit+"暂时无法载入，请重试。");}
    });
    return ()=>{
      ctrl.abort();
      clearTimeout(timer);
      clearTimeout(expiry);
      window.removeEventListener("focus",verify);
      window.removeEventListener("pageshow",verify);
    };
  },[index,revisionId,workId,token,reload,router,lost]);

  useEffect(()=>{
    if (loaded && selected && anchor.blockId>0) focus.current?.scrollIntoView({block:"center",behavior:"instant"});
  },[selected,anchor,loaded]);

  function apply(p:Position) {
    const changed=p.anchor.spineIndex!==index;
    if (changed) {
      setLoaded(false);
      setQuery("");
      setTextMode(false);
      window.scrollTo({top:0,behavior:"instant"});
    }
    setBatch(Math.floor(p.anchor.blockId/60));
    setPosition(p);
  }
  const jump=(n:number,block=0)=>apply({...position,anchor:at(n,block)});
  if (lost) return <p role="alert" className="container">阅读权限已失效，正在返回…</p>;
  const valid=(a:Anchor)=>!!page && Number.isInteger(a.spineIndex) && a.spineIndex>=0 && a.spineIndex<page.total
    && a.blockId>=0 && a.graphemeOffset>=0 && (!pdf || (!a.blockId && !a.graphemeOffset));
  const needle=query.trim().toLocaleLowerCase();
  const paragraphs=selected?.paragraphs ?? [];
  const hits:number[]=[];
  if (needle) for(let i=0;i<paragraphs.length && hits.length<100;i++){
    if(paragraphs[i].toLocaleLowerCase().includes(needle)) hits.push(i);
  }
  return <div className={`container ${ui.reader}`}>
    <header className={ui.mast}>
      <h1><Icon name="book" size={22}/><bdi>{title}</bdi></h1>
      <button className="button button-secondary button-small" onClick={close}>关闭阅读</button>
    </header>
    <div className={ui.layout}>
      <aside className={ui.tools} aria-label="阅读工具">
        {page && <>
          <label>{pdf ? "页码":"章节目录"}
            <select aria-label="阅读目录" value={index} onChange={e=>jump(Number(e.target.value))}>
              {Array.from({length:page.total},(_,i)=><option value={i} key={i}>第 {i+1} {unit}</option>)}
            </select>
          </label>
          <label>查找本{unit}
            <input type="search" placeholder="输入原文关键词" maxLength={120} value={query} onChange={e=>setQuery(e.target.value)}/>
          </label>
          {needle && <select aria-label="查找结果" value="" onChange={e=>{
            const n=Number(e.target.value);
            setTextMode(true);
            if (pdf) setBatch(Math.floor(n/60)); else jump(index,n);
          }}>
            <option value="" disabled>{hits.length ? hits.length+" 处匹配（最多 100 处）":"未找到匹配文字"}</option>
            {hits.map(i=><option key={i} value={i}>{i+1} · {paragraphs[i].slice(0,28)}</option>)}
          </select>}
          <div className={ui.settings}>
            <div><button aria-label="减小字号" onClick={()=>setSize(Math.max(15,size-2))}>A−</button>
              {size}<button aria-label="增大字号" onClick={()=>setSize(Math.min(29,size+2))}>A+</button></div>
            <button onClick={()=>setPaper(!paper)}>{paper?"夜读":"纸色"}</button>
          </div>
          <button className="button button-secondary button-small" disabled={!loaded} aria-pressed={marked}
            onClick={()=>setPosition(toggleAnchor(position,!marked))}>{marked?"移除书签":"添加书签"}</button>
          <select aria-label="书签" disabled={!bookmarks.length} value="" onChange={e=>apply({...position,anchor:bookmarks[Number(e.target.value)]})}>
            <option value="" disabled>{bookmarks.length ? bookmarks.length+" 处书签":"暂无书签"}</option>
            {bookmarks.map((m,i)=><option key={i} value={i}>第 {m.spineIndex+1} {unit}{pdf?"":" · 第 "+(m.blockId+1)+" 段"}</option>)}
          </select>
          {loaded && selected?.privateCopy && token && <TranslationLauncher key={index}
            {...{revisionId,token,title,index,pdf,paragraphs}} block={anchor.blockId} total={selected.total} />}
          {page.privateCopy && <div className={styles.sync} inert={!loaded}>
            <ReadingSync pdf={pdf} revisionId={revisionId} position={position} apply={apply} valid={valid}/>
          </div>}
          <p className={ui.storage}>{page.privateCopy ? "关闭后不保留未同步的更改。":"当前按授权阅读，书签只在本次保留。"}{pdf?"按原页定位。":"点选段落可标记阅读位置。"}</p>
        </>}
      </aside>
      <section className={`${ui.sheet} ${paper ? ui.paper : ""}`} aria-busy={!loaded&&!error}>
        {error ? <div className={styles.notice}><p role="alert">{error}</p>
          <button className="inline-button" onClick={()=>setReload(reload+1)}>重试</button></div>
          : !loaded || !selected ? <p role="status" className={styles.notice}>正在核对权限并读取第 {index+1} {unit}…</p> : <>
          <article className={styles.page} style={{fontSize:size}} aria-labelledby="chapter-title">
            <h2 id="chapter-title">{selected.title}</h2>
            {pdf && !!paragraphs.length && <button className="inline-button" onClick={()=>setTextMode(!textMode)}>{textMode?"查看原页":"重排本页文字"}</button>}
            {pdf && !textMode && selected.image ? <img src={"data:image/jpeg;base64,"+selected.image} alt={"PDF 第 "+(index+1)+" 页"}/>
              : !paragraphs.length && pdf && selected.image ? <img src={"data:image/jpeg;base64,"+selected.image} alt="无文字层的原页"/>
              : paragraphs.slice(batch*60,batch*60+60).map((line,k)=>{
                const i=batch*60+k;
                const current=!pdf && anchor.blockId===i;
                return <p key={i} ref={current?focus:undefined} dir="auto" aria-current={current?"location":undefined}
                  onClick={()=>{if(!pdf)jump(index,i)}} className={hits.includes(i)?styles.hit:undefined}>{line}</p>;
              })}
          </article>
          <div className={ui.pager}>
            <button disabled={!index} onClick={()=>jump(index-1)}>上一{unit}</button>
            <span>{index+1} / {selected.total}</span>
            <button disabled={index+1===selected.total} onClick={()=>jump(index+1)}>下一{unit}</button>
          </div>
          {paragraphs.length>60 && (!pdf || textMode) && <div className={ui.pager}>
            <button disabled={!batch} onClick={()=>pdf ? setBatch(batch-1):jump(index,(batch-1)*60)}>前一组</button>
            <span>第 {batch*60+1}–{Math.min((batch+1)*60,paragraphs.length)} 段</span>
            <button disabled={(batch+1)*60>=paragraphs.length} onClick={()=>pdf ? setBatch(batch+1):jump(index,(batch+1)*60)}>后一组</button>
          </div>}
        </>}
      </section>
    </div>
  </div>;
}
