import { useEffect, useRef, useState } from "react";
import { fingerprint } from "@/lib/local-text";
import { compareAnchors, type Anchor } from "@/lib/reader-anchor";
import type { Position } from "@/lib/reader-position";
import { discardRevision } from "@/lib/library-api";
import { useAuth } from "./auth-provider";
import styles from "./reader-actions.module.css";

type Mark = { id: string; kind: "note" | "bookmark"; anchor: Anchor; text?: string | null };
type Change = Mark | { id: string; kind: "delete" };
type Snapshot = { version: number; anchor: Anchor | null; annotations: Mark[] };
type Props = { pdf?: boolean; file?: File; revisionId?: string; position: Position; apply: (p: Position) => void; valid: (a: Anchor) => boolean };
const has = (marks: Anchor[], anchor: Anchor) => marks.some(m => compareAnchors(m, anchor) === 0);
const bookmarks = (state: Snapshot) => state.annotations.filter(m => m.kind === "bookmark");
const api = "/api/v1/me/documents/";

export function ReadingSync(props: Props) {
  const { status, user, csrfToken } = useAuth();
  const [previous, setPrevious] = useState<string>();
  useEffect(() => { if (status !== "loading") setPrevious(user?.id); }, [status, user]);
  const account = status === "loading" ? previous : user?.id;
  if (!account || (!props.file && !props.revisionId)) return null;
  return <div hidden={!csrfToken} className={styles.panel}>
    <Sync key={account} {...props} account={account} token={csrfToken} />
  </div>;
}

function Sync({ account, token, file, revisionId, position, apply, valid, pdf }: Props & { account: string; token: string | null }) {
  const [cloud, setCloud] = useState<Snapshot>();
  const [conflict, setConflict] = useState<Snapshot>();
  const [draft, setDraft] = useState("");
  const [editing, setEditing] = useState<Mark>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const id = useRef("");
  const active = useRef<AbortController | null>(null);
  const latest = useRef(position);
  latest.current = position;
  useEffect(() => () => active.current?.abort(), []);

  function adopt(state: Snapshot, preserve = false) {
    setCloud(state);
    setConflict(undefined);
    const local = latest.current;
    apply({
      anchor: preserve ? local.anchor : state.anchor ?? local.anchor,
      bookmarks: file || !state.version ? local.bookmarks : bookmarks(state).map(m => m.anchor).sort(compareAnchors),
    });
    setEditing(undefined);
  }

  async function clearReference() {
    if (!token || !file || !id.current || active.current || !window.confirm("清除这份文件的云端位置并停止同步？本机原件不受影响。")) return;
    const controller=new AbortController();
    active.current=controller;
    setBusy(true);
    try {
      await discardRevision(id.current,token,controller.signal);
      setCloud(undefined);
      setConflict(undefined);
      setError("");
      id.current="";
    } catch { setError("未确认清除，请检查网络和登录状态。"); }
    finally { active.current=null; setBusy(false); }
  }

  async function sync(base?: Snapshot, extra?: Change, positionOnly = false) {
    if (active.current || !token) return;
    const controller = new AbortController();
    active.current = controller;
    const signal = AbortSignal.any([controller.signal, AbortSignal.timeout(25000)]);
    setBusy(true);
    setError("");
    async function request(path: string, method: string, body?: object) {
      const response = await fetch(api + path, {
        method, signal, credentials: "same-origin", cache: "no-store", redirect: "error",
        headers: { "X-CSRF-Token": token!, ...(body && { "Content-Type": "application/json" }) },
        body: JSON.stringify(body),
      });
      if (response.status === 413) throw new RangeError();
      if (!response.ok && !(method === "PUT" && response.status === 409)) throw new Error();
      return { data: await response.json(), conflict: response.status === 409 };
    }
    try {
      if (!base) {
        let matchKey;
        if (file) {
          const digest = await fingerprint(await file.arrayBuffer());
          if (!digest) throw new Error();
          matchKey = await fingerprint(new TextEncoder().encode("loreatlas:v1:" + account + ":" + digest).buffer);
          if (!matchKey) throw new Error();
        }
        const link = await request("links", "POST", { consent: true, matchKey, revisionId });
        id.current = link.data.revisionId;
      }
      const changes: Change[] = [];
      if (base && !file && !positionOnly) {
        const old = bookmarks(base);
        for (const mark of old) if (!has(position.bookmarks, mark.anchor)) changes.push({ kind:"delete", id:mark.id });
        for (const anchor of position.bookmarks) {
          if (!old.some(m => !compareAnchors(m.anchor,anchor))) changes.push({kind:"bookmark", id:crypto.randomUUID(), anchor});
        }
        if (extra) changes.push(extra);
      }
      if (changes.length > 128) throw new RangeError();
      const result = await request(id.current + "/state", base ? "PUT" : "GET", base && {
        expectedVersion:base.version, mutationId:crypto.randomUUID(), anchor:position.anchor, changes,
      });
      signal.throwIfAborted();
      const state: Snapshot = result.data;
      if ((state.anchor && !valid(state.anchor)) || state.annotations.some(m => !valid(m.anchor)))
        return setError("该位置无法映射到当前版本，请核对原件。");
      if (result.conflict) setConflict(state);
      else {
        if (!base || positionOnly) adopt(state, positionOnly);
        else setCloud(state);
        if (extra?.kind === "note" || (extra && editing?.id === extra.id)) { setDraft(""); setEditing(undefined); }
      }
    } catch (cause) {
      if (!controller.signal.aborted) setError(cause instanceof RangeError
        ? "已超过同步容量，请减少标注或缩短笔记。" : "同步未确认。请检查网络、登录和书库权限后重试。");
    } finally {
      active.current = null;
      setBusy(false);
    }
  }

  return <>
    <strong>{file ? "跨设备续读" : "私人阅读记录"}</strong>
    {!cloud ? <>
      <p>{file ? "仅发送账户内的文件校验标识和位置。换设备需重选同一文件。书签仅本次有效。"
        : "启用后载入上次记录。手动保存位置、书签和笔记到当前账户，不改变书架已读状态。"}</p>
      <button className="inline-button" disabled={busy} onClick={() => void sync()}>{file ? "启用位置同步" : "启用笔记与同步"}</button>
    </> : conflict ? <>
      <p role="alert">另一台设备已更新至版本 {conflict.version}。{file ? "选择要继续阅读的位置。" : "两种选择均采用云端标注，本机未保存的书签将丢弃，笔记草稿保留为新笔记。"}</p>
      {conflict.anchor && <p>云端第 {conflict.anchor.spineIndex+1} {pdf ? "页" : "节 · 第 " + (conflict.anchor.blockId+1) + " 段"}</p>}
      <div className={styles.actions}>
        <button className="inline-button" disabled={busy} onClick={() => adopt(conflict)}>使用云端版本</button>
        <button className="inline-button" disabled={busy} onClick={() => void sync(conflict, undefined, true)}>保留本机位置</button>
      </div>
    </> : <>
      <p role="status">云端版本 {cloud.version} · 关闭前请手动保存</p>
      <button className="inline-button" disabled={busy} onClick={() => void sync(cloud)}>{file ? "保存进度" : "保存进度与书签"}</button>
      {!file && <>
        <label>{editing ? "修改原位置笔记" : "当前位置笔记"}
          <textarea rows={3} maxLength={2000} value={draft} disabled={busy} onChange={e => setDraft(e.target.value)} />
        </label>
        <div className={styles.actions}>
          <button className="inline-button" disabled={busy || !draft.trim()} onClick={() => void sync(cloud,{
            kind:"note", id:editing?.id ?? crypto.randomUUID(), anchor:editing?.anchor ?? position.anchor, text:draft.trim(),
          })}>保存笔记与进度</button>
          {editing && <button className="inline-button" disabled={busy} onClick={() => {setEditing(undefined);setDraft("");}}>取消修改</button>}
        </div>
        <div className={styles.list}>{cloud.annotations.filter(m => m.kind === "note").map(note =>
          <div className={styles.line} key={note.id}>
            <button className={styles.link} onClick={() => apply({...position,anchor:note.anchor})}>{note.text}</button>
            <div className={styles.actions}>
              <button className="inline-button" disabled={busy || !!draft} onClick={() => {setEditing(note);setDraft(note.text!);}}>修改</button>
              <button className="inline-button" disabled={busy} onClick={() => {
                if (window.confirm("删除这条笔记并保存当前进度与书签？")) void sync(cloud, {kind:"delete",id:note.id});
              }}>删除笔记</button>
            </div>
          </div>)}</div>
      </>}
    </>}
    {file && cloud && <button disabled={busy} className={styles.link} onClick={clearReference}>清除云端位置</button>}
    {busy && <p role="status">正在同步…</p>}
    {error && <p role="alert">{error}</p>}
  </>;
}
