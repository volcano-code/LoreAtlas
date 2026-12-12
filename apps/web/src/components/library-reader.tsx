"use client";

import Link from "next/link";
import {useEffect,useState} from "react";
import {useApi} from "@/lib/use-api";
import {type Work} from "@/lib/types";
import {safeExternalUrl,categoryInfo} from "@/lib/catalogue";
import {openEdition,readableEditions,type ReaderSession} from "@/lib/library-api";
import {useAuth} from "./auth-provider";
import {BookCover} from "./art";
import {ChapterReader} from "./chapter-reader";
import {LocalReader} from "./local-reader";
import styles from "./library-reader.module.css";

type Identity={id:string;token:string|null};
type Access=Awaited<ReturnType<typeof readableEditions>>;

export function LibraryReader({workId}:{workId:string}) {
  const auth=useAuth();
  const [previous,setPrevious]=useState<Identity>();
  const {data:work,loading}=useApi<Work>("/api/v1/works/"+encodeURIComponent(workId));
  useEffect(()=>{
    if (auth.status!=="loading") setPrevious({id:auth.user?.id??"guest",token:auth.csrfToken});
  },[auth.status,auth.user,auth.csrfToken]);
  const identity=auth.status==="loading" ? previous : {id:auth.user?.id??"guest",token:auth.csrfToken};
  if (loading || !identity) return <p className="container page-container" role="status">正在核对书目…</p>;
  if (!work) return <p className="container page-container" role="alert">作品暂不可用。<Link href="/catalog">返回书库</Link></p>;
  return <div hidden={auth.status==="loading"}><Selection key={identity.id} work={work} token={identity.token}/></div>;
}

function Selection({work,token}:{work:Work;token:string|null}) {
  const [session,setSession]=useState<ReaderSession>();
  const [access,setAccess]=useState<Access>();
  const [failed,setFailed]=useState(false);
  useEffect(()=>{
    if(session) return;
    const controller=new AbortController();
    setFailed(false);
    setAccess(undefined);
    readableEditions(work.id,token,controller.signal).then(data=>{
      if(!controller.signal.aborted) setAccess(data);
    }).catch(()=>{if(!controller.signal.aborted)setFailed(true)});
    return ()=>controller.abort();
  },[work.id,token,session]);
  const close=()=>setSession(undefined);
  const name=work.chineseTitle||work.title;
  if(session?.revisionId) return <ChapterReader title={name} revisionId={session.revisionId} workId={work.id} token={token} close={close}/>;
  if(session) return <>
    <div className={`container ${styles.return}`}>
      <button className="inline-button" onClick={close}>返回《{name}》阅读选择</button>
      <span>{session.mode==="local"?"正文与位置仅在设备上使用":"选书后需另行点击「启用位置同步」"}</span>
    </div>
    <LocalReader onReturn={close} localOnly={session.mode==="local"}/>
  </>;
  return <div className={`container page-container ${styles.desk}`}>
    <nav className="breadcrumb"><Link href={"/works/"+work.id}>返回作品</Link><span>/</span>阅读与续读</nav>
    <div className={styles.layout}>
      <aside>
        <BookCover category={work.category} title={work.title} author={work.author} large/>
        <p className="cover-caption">原创书目封签 · 非出版物封面</p>
      </aside>
      <section>
        <span className="eyebrow">{categoryInfo(work.category)?.name}　·　{work.author}</span>
        <h1>{name}</h1>
        {work.chineseTitle && <p className="detail-original">{work.title}</p>}
        <section className={styles.group}>
          <h2>打开手中的书</h2>
          <p>直接选择 TXT、EPUB 或 PDF。仅本机阅读时，文件和校验标识留在此设备。</p>
          <div className={styles.actions}>
            <button className="button button-primary" onClick={()=>setSession(openEdition(work.id,undefined,"local"))}>仅在本机阅读</button>
            {token ? <button className="button button-secondary" onClick={()=>setSession(openEdition(work.id,undefined,"positionOnly"))}>只同步位置</button>
              : <Link className="text-link" href="/account">登录后可同步位置</Link>}
          </div>
        </section>
        <section className={styles.group}>
          <h2>按版次阅读</h2>
          <p>核对书名、出版社和书号。只有已授权的修订可以逐章打开。私有副本需另行确认上传。</p>
          {failed && <p role="alert">暂时无法确认权限，请刷新后重试。</p>}
          {!work.editions.length && <p>尚未收录具体版次。可在<Link className="text-link" href="/library">私有书库</Link>保存未关联的自有文件。</p>}
          {[...work.editions].sort((a,b)=>Number(b.language==="zh-CN")-Number(a.language==="zh-CN")).map(edition=>{
            const revisions=access?.filter(item=>item.editionId===edition.id)??[];
            const url=safeExternalUrl(edition.url);
            return <article className={styles.edition} key={edition.id}>
              <h3><span className="language-badge">{edition.language==="zh-CN"?"中文":"EN"}</span>{edition.title}</h3>
              <p>{[edition.publisher,edition.translator && edition.translator+" 译",edition.isbn && "ISBN "+edition.isbn].filter(Boolean).join("　·　")}</p>
              <div className={styles.actions}>
                {url && <a className="text-link" target="_blank" rel="noreferrer" href={url}>查看版本来源</a>}
                <Link className="text-link" href={openEdition(work.id,edition.id,"privateCopy").href!}>导入我的原件</Link>
                {access && !revisions.length && <small>暂无可读副本</small>}
              </div>
              {revisions.map((r,i)=><div className={styles.actions} key={r.revisionId}>
                <button className="button button-secondary button-small" onClick={()=>setSession(openEdition(work.id,edition.id,"hosted",r))}>
                  逐章阅读{revisions.length>1?" · "+(i+1):""}</button>
                <small>{r.uses.includes("sync")?"可同步进度与笔记":"按授权取阅"}　{r.uses.includes("export")?"允许取回原件":"仅限在线阅读"}</small>
              </div>)}
            </article>;
          })}
        </section>
        <div className={styles.actions}><Link className="text-link" href="/shelf">我的书架</Link><Link className="text-link" href="/library">管理私有书库</Link></div>
      </section>
    </div>
  </div>;
}
