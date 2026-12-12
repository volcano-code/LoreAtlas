import { useEffect, useRef, useState } from "react";
import { fingerprint } from "@/lib/local-text";
import { corrected, recognize, revisionId, type Language, type OcrBlock } from "@/lib/ocr-page";
import type { PdfPage, PdfSession } from "@/lib/pdf-reader";
import styles from "./reader-actions.module.css";

type Draft = { blocks: OcrBlock[]; lines: string[] };
type Revision = { id: string; blocks: OcrBlock[] };
type Props = {
  pdf: PdfSession; file: File; page: number; scan: boolean;
  jump: (page:number) => void; publish: (page:number, text:PdfPage) => void;
};

function download(revision: Revision, n: number) {
  const link = document.createElement("a");
  link.href = URL.createObjectURL(new Blob([revision.blocks.map(b => b.text).join("\n")], {type:"text/plain;charset=utf-8"}));
  link.download = "校正稿-" + n + "-" + revision.id.slice(0,12) + ".txt";
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 30000);
}

export function OcrReview({ pdf, file, page, scan, jump, publish }: Props) {
  const [language,setLanguage] = useState<Language>("chi_sim");
  const [drafts,setDrafts] = useState<Record<number,Draft>>({});
  const [history,setHistory] = useState<Record<number,Revision[]>>({});
  const [status,setStatus] = useState("");
  const [error,setError] = useState("");
  const [busy,setBusy] = useState(false);
  const active = useRef<AbortController | null>(null);
  const end = useRef<HTMLInputElement>(null);
  const digest = useRef<string | null>(null);
  useEffect(() => () => active.current?.abort(), []);
  const draft = drafts[page];
  const versions = history[page] ?? [];
  const last = versions.at(-1);
  const pending = Object.keys(drafts).map(Number);
  const limit = Math.min(pdf.count,page+9);

  function edit(n: number, blocks: OcrBlock[]) {
    setDrafts(old => ({...old,[n]:{blocks,lines:blocks.map(b => b.text)}}));
  }
  function discard() {
    setDrafts(old => { const next = {...old}; delete next[page]; return next; });
    setError("");
  }
  async function run() {
    const until = Number(end.current?.value);
    if (active.current || !Number.isInteger(until) || until < page || until > limit)
      return setError("结束页须在第 " + page + " 至 " + limit + " 页之间。");
    const controller = new AbortController();
    const signal = controller.signal;
    active.current = controller;
    setBusy(true);
    setError("");
    try {
      for (let n=page;n<=until;n++) {
        if (drafts[n] || history[n]) continue;
        setStatus("正在识别第 " + n + " 页…");
        const data = await pdf.read(n,signal);
        if (!data.needsOcr) continue;
        const blocks = await recognize({hasText:false,render:async () => {
          const canvas = document.createElement("canvas");
          await pdf.render(n,canvas,signal,language);
          return canvas;
        }},language,signal);
        signal.throwIfAborted();
        edit(n,blocks.length ? blocks : [{text:"",box:{x:0,y:0,width:1,height:1},confidence:0,review:true,engine:"manual",language}]);
      }
    } catch (cause) {
      if (!signal.aborted) setError(cause instanceof Error && !(cause instanceof TypeError) ? cause.message : "请联网安装识别资源后重试。");
    } finally {
      active.current = null;
      setBusy(false);
      setStatus(signal.aborted ? "已停止，未完成页未写入。" : "");
    }
  }
  async function save() {
    if (busy || !draft) return;
    setBusy(true);
    setError("");
    try {
      const blocks = corrected(draft.blocks,draft.lines);
      digest.current ??= await fingerprint(await file.arrayBuffer());
      if (!digest.current) throw new Error("请使用 HTTPS 或本机地址保存修订。");
      const id = await revisionId(digest.current,page,blocks);
      if (id !== last?.id) setHistory(old => ({...old,[page]:[...versions,{blocks,id}]}));
      publish(page,{blocks:blocks.map(b => b.text),boxes:blocks.map(b => b.box),needsOcr:false,confidence:"high"});
      discard();
    } catch (cause) { setError(cause instanceof Error ? cause.message : "保存失败，请重试。"); }
    finally { setBusy(false); }
  }
  if (!scan && !busy && !pending.length && !error) return null;
  return <section className={styles.panel} aria-label="本机文字识别">
    <strong>扫描页识别 · 仅在本机处理</strong>
    {scan && !draft && !last && !busy && !pending.length && <>
      <p>请仅处理有权识别的原件。首次需联网下载引擎与语言包（中文包约 20 MiB）。每批最多 10 页，自动跳过已有文字的页面。</p>
      <div className={styles.actions}>
        <select aria-label="识别语言" value={language} onChange={e => setLanguage(e.target.value as Language)}>
          <option value="chi_sim">简体中文</option><option value="eng">English</option>
        </select>
        <label>第 {page} 页至 <input key={page} ref={end} type="number" aria-label="识别结束页" min={page} max={limit} defaultValue={page} /> 页</label>
        <button className="inline-button" onClick={run}>开始识别</button>
      </div>
    </>}
    {status && <span role="status">　{status}</span>}
    {active.current && <button className="inline-button" onClick={() => active.current?.abort()}>停止识别</button>}
    {error && <p role="alert">{error}</p>}
    {!!pending.length && <div className={styles.actions}>待校正 {pending.map(n =>
      <button className="inline-button" disabled={page===n} key={n} onClick={() => jump(n)}>第 {n} 页</button>)}</div>}
    {scan && draft && <>
      <p>请对照原页核对书名、人名和数字，评分高的行也可能有误。</p>
      <div className={styles.list}>{draft.blocks.map((block,index) => <label key={index} className={styles.line}>
        <span className={block.review ? styles.warning : undefined}>{block.engine === "manual" ? "未识别出文字，可手动录入"
          : "第 " + (index+1) + " 行 · " + Math.round(block.confidence) + "%" + (block.review ? " · 请重点核对" : "")}</span>
        <textarea aria-label={"校正第 " + (index+1) + " 行"} rows={1} maxLength={4096} disabled={busy} value={draft.lines[index]}
          onChange={e => {
            const lines = [...draft.lines]; lines[index] = e.target.value;
            setDrafts({...drafts,[page]:{...draft,lines}});
          }} />
      </label>)}</div>
      <div className={styles.actions}>
        <button className="inline-button" disabled={busy} onClick={save}>确认校正</button>
        <button className="inline-button" disabled={busy} onClick={discard}>丢弃草稿</button>
      </div>
    </>}
    {scan && last && <>
      <p>修订 {last.id.slice(0,12)} · 已用于搜索和文本重排。原页不变，关闭文件前请下载留存。</p>
      <div className={styles.actions}>
        {!draft && <button className="inline-button" disabled={busy} onClick={() => edit(page,last.blocks)}>继续校正</button>}
        <button className="inline-button" onClick={() => download(last,page)}>下载本页 TXT</button>
      </div>
      {versions.length > 1 && <details><summary>过往修订</summary>{versions.slice(0,-1).map(({id},i) =>
        <button key={i} className={styles.link} onClick={() => download(versions[i],page)}>{id.slice(0,12)} · 下载 TXT</button>)}</details>}
    </>}
  </section>;
}
