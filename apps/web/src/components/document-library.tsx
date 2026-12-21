"use client";

import Link from "next/link";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { DocumentSessionChanged, importFile, listDocuments, readDocument, removeDocument, type Access, type DocumentItem } from "@/lib/document-import";
import { useAuth } from "./auth-provider";
import { Icon } from "./icon";
import { ChapterReader } from "./chapter-reader";
import { discardRevision } from "@/lib/library-api";
import { LocalReader } from "./local-reader";
import styles from "./document-library.module.css";

export type Binding = {workId:string; editionId:string; title:string};
type Identity = { id: string; username: string; csrfToken: string };

export function DocumentLibrary({ admin, workId, binding }: { binding?: Binding; admin?: boolean; workId?: string }) {
  const auth = useAuth();
  // A file chooser returning to this tab can trigger a session refresh. Hide
  // the previous tree until the same account is confirmed, then reuse it.
  const [previous, setPrevious] = useState<Identity>();
  const { user, csrfToken, status } = auth;
  useEffect(() => {
    if (status !== "loading") setPrevious(user && csrfToken ? { ...user, csrfToken } : undefined);
  }, [status, user, csrfToken]);
  if (admin) return <AdminLibrary />;
  if (workId !== undefined) return <Collection key={workId} access={{ workId }} />;
  const current = status === "loading" ? previous : user && csrfToken ? { ...user, csrfToken } : undefined;
  return <>
    {status === "loading" && <p className="container page-container" role="status">正在确认账户…</p>}
    {current ? <div hidden={status === "loading"}>
      <Collection binding={binding} key={current.id + (binding?.editionId ?? "")} access={{ csrfToken: current.csrfToken }} username={current.username} />
    </div> : status !== "loading" && <section className="container page-container page-heading">
      <span className="eyebrow">PERSONAL LIBRARY</span>
      <h1>私有书库</h1>
      <p>{status === "guest" ? "登录后可上传自有文件，在其他设备打开。" : "暂时无法确认登录状态，请重新登录。"}</p>
      <div className={styles.actions}><Link href="/account" className="button button-primary">登录或创建账户</Link>
        <Link className="text-link" href="/reader">继续本机阅读</Link></div>
    </section>}
  </>;
}

function AdminLibrary() {
  const [token, setToken] = useState("");
  const credential = useRef<HTMLInputElement>(null);
  if (token) return <Collection access={{ token }} clear={() => setToken("")} />;
  return <div className="container page-container page-heading">
    <Link className="text-link" href="/admin">返回档案管理</Link>
    <h1>授权原件管理</h1>
    <form className={styles.panel} onSubmit={e => {
      e.preventDefault();
      setToken(credential.current?.value ?? "");
    }}>
      <label>管理员凭据<input type="password" required minLength={32} autoComplete="new-password" ref={credential} /></label>
      <p>凭据仅在当前页面使用。离开前请退出管理。</p>
      <button className="button button-secondary">读取授权记录</button>
    </form>
  </div>;
}

type Task = (signal: AbortSignal) => Promise<void>;

function Collection({ access, username, clear, binding }: { binding?: Binding; access: Access; username?: string; clear?: () => void }) {
  const auth = useAuth();
  const admin = "token" in access;
  const work = "workId" in access;
  const [items, setItems] = useState<DocumentItem[]>([]);
  const [chapter,setChapter]=useState<DocumentItem>();
  const [opened, setOpened] = useState<{file:File; revisionId?:string}>();
  const [resume, setResume] = useState<DocumentItem>();
  const [progress, setProgress] = useState("");
  const [notice, setNotice] = useState("");
  const [failure, setFailure] = useState("");
  const [ready, setReady] = useState(false);
  const form = useRef<HTMLFormElement>(null);
  const task = useRef<AbortController | null>(null);

  async function run(label: string, action: Task) {
    if (task.current) return;
    const controller = new AbortController();
    task.current = controller;
    setProgress(label);
    setFailure("");
    setNotice("");
    try {
      await action(controller.signal);
    } catch (cause) {
      if (task.current !== controller) return;
      if (cause instanceof DocumentSessionChanged) {
        setItems([]);
        setResume(undefined);
        setReady(false);
        form.current?.reset();
        void auth.refresh();
      }
      setFailure(controller.signal.aborted ? "已停止等待。请刷新列表确认进度，待传文件保留 24 小时。"
        : cause instanceof Error && !(cause instanceof DOMException) ? cause.message : "操作未完成，请重试。");
    } finally {
      if (task.current === controller) {
        task.current = null;
        setProgress("");
      }
    }
  }

  async function refresh(signal: AbortSignal) {
    const rows = await listDocuments(access, signal);
    signal.throwIfAborted();
    setItems(rows);
    setResume(old => rows.find(row => row.uploadId === old?.uploadId && !row.revisionId));
    setReady(true);
  }

  useEffect(() => {
    void run("正在读取书库…", refresh);
    return () => { task.current?.abort(); task.current = null; };
  }, []);

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const data = new FormData(event.currentTarget);
    const value = (name: string) => String(data.get(name) ?? "").trim();
    const file = data.get("file");
    if (!(file instanceof File)) return;
    void run("正在准备文件…", async signal => {
      const settings = {
        title: resume?.title ?? value("title"), consent: data.has("consent"),
        ...(!resume && value("workId") && { workId: value("workId"), editionId: value("editionId") }),
        ...(!admin && !resume && data.has("allowTranslate") && { allowTranslate: true }),
        ...(!resume && admin && { evidenceRef: value("evidence"), expiresAt: new Date(value("until")).toISOString(),
          allowExport: data.has("allowExport") }),
      };
      if (!resume && (!!value("workId") !== !!value("editionId") || !settings.title))
        throw new Error("请输入书名。关联书目时请同时填写作品和版次编号。");
      const result = await importFile(access, file, settings, signal, setProgress, resume);
      signal.throwIfAborted();
      setItems(old => [result, ...old.filter(row => row.uploadId !== result.uploadId)]);
      setResume(undefined);
      form.current?.reset();
      setNotice(admin ? "已发布授权原件。" : "已加入私有书库。");
    });
  }

  function remove(row: DocumentItem) {
    if (!window.confirm(`确定删除《${row.title}》及其全部分片？此操作无法撤销。`)) return;
    void run("正在删除…", async signal => {
      let purgeId;
      if ("csrfToken" in access && row.revisionId) {
        purgeId=await discardRevision(row.revisionId,access.csrfToken,signal);
      } else await removeDocument(access, row, signal);
      setItems(old => old.filter(item => item.uploadId !== row.uploadId));
      if (resume?.uploadId === row.uploadId) setResume(undefined);
      setNotice(purgeId ? "文件已删除。已阻止访问，后台清理编号 "+purgeId : "文件已删除。");
    });
  }

  if (chapter?.revisionId) return <ChapterReader title={chapter.title} revisionId={chapter.revisionId}
    workId={chapter.workId ?? undefined} token={"csrfToken" in access ? access.csrfToken:null} close={()=>setChapter(undefined)}/>;
  if (opened) return <LocalReader sourceFile={opened.file} revisionId={opened.revisionId} onReturn={() => setOpened(undefined)} />;
  return <div className={`container page-container ${styles.page}`}>
    <header className={styles.header}>
      <div className="page-heading">
        <span className="eyebrow">{admin ? "ARCHIVE MANAGEMENT" : work ? "LICENSED EDITIONS" : "PERSONAL LIBRARY"}</span>
        <h1>{admin ? "授权原件管理" : work ? "授权原件" : "私有书库"}</h1>
        <p>{admin ? "只发布有完整授权的版本。授权到期后停止提供原件。"
          : work ? "这里仅列出当前获准公开阅读和获取原件的版本。"
          : `仅账户 ${username} 可访问。文件加密保存在服务器，逐章阅读只取当前章节。打开阅读会取回完整原件，可选择同步进度、书签和笔记。`}</p>
      </div>
      {admin ? <button className="text-link inline-button" onClick={clear}>退出管理</button>
        : <div className={styles.links}>
          <Link className="text-link" href={work ? "/works/" + encodeURIComponent(access.workId) : "/shelf"}>{work ? "返回作品" : "我的书架"}</Link>
          {!work && <Link className="text-link" href="/translations">翻译记录</Link>}
          <Link className="text-link" href="/reader">本机阅读</Link>
        </div>}
    </header>

    <div className={styles.feedback}>
      {failure && <p role="alert">{failure}</p>}
      <span role="status">{progress || notice}</span>
      {progress && <button type="button" className="inline-button" onClick={() => task.current?.abort()}>停止等待</button>}
    </div>

    <div className={work ? undefined : styles.layout}>
      {!work && <form key={resume?.uploadId ?? "new"} className={styles.panel} ref={form} onSubmit={submit}>
        <fieldset disabled={!!progress || !ready}>
          <legend>{resume ? "继续上传" : admin ? "发布原件" : "导入自有文件"}</legend>
          {resume ? <>
            <strong>《{resume.title}》</strong>
            {resume.editionId && <p>作品 {resume.workId} · 版次 {resume.editionId}</p>}
            {admin && resume.grantExpiresAt && <p>授权 {resume.evidenceRef} · {new Date(resume.grantExpiresAt).toLocaleString()} 到期</p>}
            <p>重选同一份原文件。系统会核对摘要，沿用先前设置，只补传缺少的分片。</p>
          </> : <label>书名<input name="title" defaultValue={binding?.title} required maxLength={200} autoComplete="off" placeholder="在书库中显示的名称" /></label>}
          <label>{resume ? "重选原文件" : "选择文件"}<input name="file" type="file" accept=".txt,.epub,.pdf" required /></label>
          <p>UTF-8 TXT ≤ 5 MiB，EPUB ≤ 30 MiB，PDF ≤ 100 MiB。未完成的上传保留 24 小时。</p>
          {!resume && <details open={admin || !!binding}>
            <summary>{admin ? "版本与授权" : "关联书目（可选）"}</summary>
            {binding && <p>请核对手中原件是否为<Link className="text-link" href={"/works/" + binding.workId}>《{binding.title}》</Link>这一版。仅导入你有权保存的文件。</p>}
            <label>作品编号<input name="workId" defaultValue={binding?.workId} maxLength={120} required={admin} /></label>
            <label>版次编号<input name="editionId" defaultValue={binding?.editionId} maxLength={120} required={admin} /></label>
            {admin && <>
              <label>授权凭据编号<input name="evidence" required maxLength={128} autoComplete="off" /></label>
              <label>有效期至（当地时间）<input type="datetime-local" name="until" required /></label>
            </>}
          </details>}
          <label className={styles.consent}><input type="checkbox" name="consent" required />
            {admin ? "我已核验此版本的托管与公开阅读许可。" : "我有权上传此文件，同意本站为本人保存原件，供我阅读和取回。"}</label>
          {!admin && !resume && <label className={styles.consent}><input type="checkbox" name="allowTranslate" />
            我有翻译权限，允许本机模型翻译此文件（可选）。逐章阅读时另行确认范围，原文仅送至书库主机上的模型。</label>}
          {admin && <label className={styles.consent}><input type="checkbox" name="allowExport" required />
            我已确认许可允许公开提供完整原件。</label>}
          <div className={styles.actions}>
            <button className="button button-primary"><Icon name="upload" size={16} />{resume ? "补传分片" : admin ? "上传并发布" : "上传至私有书库"}</button>
            {resume && <button type="button" className="inline-button" onClick={() => setResume(undefined)}>放弃选择</button>}
          </div>
        </fieldset>
      </form>}

      <section className={styles.list} aria-label="书库文件">
        <div className={styles.bar}>
          <h2>{work ? "可读版本" : "全部文件"} {ready && <small> / {items.length}</small>}</h2>
          <button className="inline-button text-link" disabled={!!progress} onClick={() => void run("正在读取书库…", refresh)}><Icon name="refresh" size={14} />刷新列表</button>
        </div>
        {ready && !items.length && <div className={styles.empty}><Icon name="book" size={30} />
          <p>{work ? "暂时没有可公开阅读的授权原件。" : "尚未导入文件"}</p>
          {!work && <span>中断后刷新列表，选择待传文件即可继续。</span>}</div>}
        {items.map(row => <article key={row.uploadId} className={styles.row}>
          <span className={styles.spine}>{row.format.toUpperCase()}</span>
          <div className={styles.info}><h3>{row.title}</h3>
            <p>{row.byteLength < 1024 ? row.byteLength + " B" : (row.byteLength / 1024).toFixed(1) + " KiB"} · {row.revisionId ? row.available ? "已导入" : "授权已失效"
              : `已上传 ${row.received.length} / ${Math.ceil(row.byteLength / row.partSize)} 片 · ${new Date(row.expiresAt!).toLocaleString()} 前可续传`}</p>
            {row.editionId && <p>{admin && row.workId + " · "}版次 {row.editionId}　{row.workId && !work && <Link className="text-link" href={"/works/"+row.workId}>查看作品</Link>}</p>}
            {row.grantExpiresAt && <p>{admin && row.evidenceRef + " · "}{new Date(row.grantExpiresAt).toLocaleString()} 到期</p>}
          </div>
          {row.available && !admin && !work && <button className="inline-button" disabled={!!progress}
            onClick={()=>setChapter(row)}>{row.format==="pdf"?"逐页阅读":"逐章阅读"}</button>}
          {row.available ? <button disabled={!!progress} className="button button-secondary button-small" onClick={() => void run("正在打开…", async signal => {
            if (work || admin) { setChapter(row); return; }
            const file = await readDocument(access, row, signal, setProgress);
            signal.throwIfAborted();
            setOpened({ file, revisionId: !admin && !work ? row.revisionId ?? undefined : undefined });
            window.scrollTo(0, 0);
          })}>打开阅读</button> : !work && !row.revisionId && <button disabled={!!progress} className="button button-secondary button-small" onClick={() => {
            setResume(row);
            setFailure("");
            setNotice("");
            requestAnimationFrame(() => form.current?.querySelector("input")?.focus());
          }}>续传</button>}
          {!work && <button disabled={!!progress} className="inline-button" onClick={() => remove(row)}>删除</button>}
        </article>)}
      </section>
    </div>
  </div>;
}
