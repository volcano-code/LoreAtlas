"use client";

import Link from "next/link";
import { useCallback, useEffect, useRef, useState, type ReactNode } from "react";
import { useAuth } from "./auth-provider";
import { desk, hint, personalPath, standard } from "@/lib/translation-api";
import styles from "./translation.module.css";

// A session recheck on focus can coincide with a file dialog or an unsaved edit.
// Hide the previous subtree and only reuse it for the same confirmed account.
export function TranslationSession({children}:{children:(token:string)=>ReactNode}) {
  const {user,status,csrfToken}=useAuth();
  const [prior,remember]=useState<{id:string;token:string}>();
  useEffect(()=>{
    if (status!=="loading") remember(user && csrfToken ? {id:user.id,token:csrfToken}:undefined);
  },[user,status,csrfToken]);
  const account=status==="loading"?prior:user && csrfToken?{id:user.id,token:csrfToken}:undefined;
  return <>
    {status==="loading" && <p role="status">正在核对账户…</p>}
    {account?<div key={account.id+account.token} hidden={status==="loading"}>{children(account.token)}</div>
      : status!=="loading" && <p>请先 <Link className="text-link" href="/account">登录账户</Link> 后访问个人内容。</p>}
  </>;
}

// Single-flight writes retain a stable request body when a control is double-clicked.
export function useAction() {
  const [pending,setPending]=useState(false);
  const [message,setMessage]=useState("");
  const current=useRef<AbortController|null>(null);
  useEffect(()=>()=>{current.current?.abort()},[]);
  const run=async <T,>(request:(signal:AbortSignal)=>Promise<T>,commit:(value:T)=>void)=>{
    if (current.current) return;
    const ctrl=current.current=new AbortController();
    setPending(true); setMessage("");
    try {
      const value=await request(ctrl.signal);
      if (!ctrl.signal.aborted) commit(value);
    } catch(e) {
      if (!ctrl.signal.aborted) setMessage(hint(e));
    } finally {
      if (!ctrl.signal.aborted) {current.current=null; setPending(false)}
    }
  };
  return {run,pending,message};
}

type RecordState<T>={key:string;data?:T;error?:string};
export function useRecord<T>(path:string,token:string,refresh=0) {
  const [state,set]=useState<RecordState<T>>();
  const [tick,setTick]=useState(0);
  const reload=useCallback(()=>setTick(n=>n+1),[]);
  useEffect(()=>{
    const ctrl=new AbortController();
    desk<T>(path,token,ctrl.signal)
      .then(data=>{ if (!ctrl.signal.aborted) set({key:path,data}) })
      .catch(e=>{ if (!ctrl.signal.aborted) set({key:path,error:hint(e)}) });
    return ()=>ctrl.abort();
  },[path,token,tick,refresh]);
  return {data:state?.key===path?state.data:undefined,error:state?.key===path?state.error:undefined,reload};
}

export function VersionSelector({token,value,choose}:{token:string;value:string;choose:(version:string)=>void}) {
  const {data,error,reload}=useRecord<{versions:string[]}>(personalPath,token);
  return <>
    <label className={styles.field}>术语版本
      <select value={value} onChange={e=>choose(e.target.value)}>
        <option value={standard}>战锤基础词表 · 01</option>
        {Array.from(new Set([...(data?.versions??[]),value])).filter(v=>v!==standard).map((v,i)=>
          <option key={v} value={v}>个人词表 {i+1} · {v}</option>)}
      </select>
    </label>
    {error && <button type="button" className="text-link inline-button" onClick={reload}>重新获取个人词表</button>}
  </>;
}

export function Problem({message,retry}:{message?:string;retry?:()=>void}) {
  return message?<p className={styles.warning} role="alert">{message} {retry &&
    <button type="button" className="text-link inline-button" onClick={retry}>重试</button>}</p>:null;
}
