"use client";

import { useEffect, useLayoutEffect, useRef, useState, type PointerEvent } from "react";
import { openPdf, searchPdf, selectPdfBlocks, type PdfBox, type PdfHit, type PdfPage, type PdfSession } from "@/lib/pdf-reader";
import { usePdfProgress } from "./pdf-progress";
import { OcrReview } from "./ocr-review";
import { ReadingSync } from "./reading-sync";
import { Icon } from "./icon";
import reader from "./local-reader.module.css";
import styles from "./pdf-page.module.css";

type Props = { localOnly?:boolean, local?:boolean, revisionId?:string, file: File, remember?: boolean, onClose: (error?: string) => void };

export function PdfReader({ localOnly, local, revisionId, file, remember = false, onClose }: Props) {
  const [pdf, setPdf] = useState<PdfSession | null>(null);
  const close = useRef(onClose);
  useLayoutEffect(() => { close.current = onClose; });
  useEffect(() => {
    const stop = new AbortController();
    openPdf(file, stop.signal, remember).then(result => {
      if (!stop.signal.aborted) setPdf(result);
    }, error => {
      if (!stop.signal.aborted) close.current(error.message);
    });
    return () => stop.abort();
  }, [file, remember]);
  if (!pdf) return <div className={`container ${styles.opening}`}>
    <p role="status">正在本机打开 PDF…</p>
    <button type="button" className="button button-secondary" onClick={() => onClose()}>取消打开</button>
  </div>;
  return <PdfView localOnly={localOnly} local={local} file={file} revisionId={revisionId} pdf={pdf} title={file.name.replace(/\.pdf$/i, "") || "本机 PDF"} remember={remember} onClose={onClose} />;
}

type Jump = (page: number, blocks?: number[]) => void;
function Search({ pdf, jump, corrections }: { corrections:Record<number,PdfPage>, pdf: PdfSession, jump: Jump }) {
  const [query, setQuery] = useState("");
  const [status, setStatus] = useState("");
  const [hits, setHits] = useState<PdfHit[]>([]);
  const [busy, setBusy] = useState(false);
  const active = useRef<AbortController | null>(null);
  useEffect(() => () => active.current?.abort(), []);
  async function find() {
    if (!query.trim() || busy) return;
    const controller = new AbortController();
    active.current = controller;
    setBusy(true);
    setHits([]);
    setStatus("正在搜索…");
    try {
      const result = await searchPdf(pdf, query, controller.signal, page => {
        if (page % 5 === 0) setStatus(`已查找 ${page} / ${pdf.count} 页`);
      }, corrections);
      if (controller.signal.aborted) return;
      setHits(result.hits);
      const count = result.truncated ? "仅列出前 200 条" : result.hits.length ? `找到 ${result.hits.length} 条` : "未找到匹配文字";
      setStatus(count + (result.skipped ? `，跳过 ${result.skipped} 个无可用文本的页面` : ""));
      const first = result.hits[0];
      if (first) jump(first.page, [first.block]);
    } catch {
      if (!controller.signal.aborted) setStatus("搜索未完成，请缩短关键词后重试。");
    } finally {
      if (!controller.signal.aborted) setBusy(false);
    }
  }
  return <form className={styles.search} onSubmit={event => { event.preventDefault(); void find(); }}>
    <div>
      <input type="search" aria-label="搜索全文" placeholder="搜索全文" maxLength={200} value={query}
        disabled={busy} onChange={e => { setQuery(e.target.value); setHits([]); setStatus(""); }} />
      {busy ? <button type="button" className="inline-button" onClick={() => {
        active.current?.abort(); setBusy(false); setStatus("已取消搜索。");
      }}>取消搜索</button> : <button className="inline-button" disabled={!query.trim()}>查找</button>}
    </div>
    {status && <p role="status">{status}</p>}
    {!!hits.length && <select value="" aria-label="搜索结果" onChange={event => {
      const hit = hits[Number(event.target.value)];
      if (hit) jump(hit.page, [hit.block]);
    }}>
      <option value="" disabled>查看搜索结果</option>
      {hits.map((hit, index) => <option key={index} value={index}>第 {hit.page} 页 · {hit.text}</option>)}
    </select>}
  </form>;
}

const styleBox = (box: PdfBox) => ({
  left: box.x * 100 + "%", top: box.y * 100 + "%", width: box.width * 100 + "%", height: box.height * 100 + "%",
});

function Original({ pdf, number, zoom, selecting, boxes, selected, select }: {
  pdf: PdfSession, number: number, zoom: number, selecting: boolean,
  boxes: PdfBox[], selected: number[], select: (indices: number[]) => void,
}) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const highlight = useRef<HTMLElement>(null);
  const [ready, setReady] = useState(false);
  const [error, setError] = useState("");
  const [area, setArea] = useState<PdfBox | null>(null);
  const origin = useRef<{ x: number, y: number, id: number } | null>(null);
  useEffect(() => {
    const stop = new AbortController();
    const element = canvas.current!;
    pdf.render(number, element, stop.signal).then(() => {
      if (!stop.signal.aborted) setReady(true);
    }, cause => {
      if (!stop.signal.aborted) setError(cause.message);
    });
    return () => {
      stop.abort();
      element.width = element.height = 0;
    };
  }, [pdf, number]);
  useLayoutEffect(() => {
    if (ready) highlight.current?.scrollIntoView({ block: "center", inline: "nearest", behavior: "instant" });
  }, [selected, ready]);
  function point(event: PointerEvent<HTMLCanvasElement>) {
    const bounds = event.currentTarget.getBoundingClientRect();
    const clamp = (n: number) => Math.max(0, Math.min(1, n));
    return { x: clamp((event.clientX - bounds.x) / bounds.width), y: clamp((event.clientY - bounds.y) / bounds.height) };
  }
  function drag(event: PointerEvent<HTMLCanvasElement>, finish: boolean) {
    const start = origin.current;
    if (!selecting || !start || start.id !== event.pointerId) return;
    const { x, y } = point(event);
    const rect = { x: Math.min(x, start.x), y: Math.min(y, start.y), width: Math.abs(x - start.x), height: Math.abs(y - start.y) };
    if (!finish) { setArea(rect); return; }
    origin.current = null;
    setArea(null);
    select(selectPdfBlocks(boxes, rect));
  }
  return <div className={styles.viewport}>
    {error ? <p role="alert" className={styles.message}>{error}</p>
      : !ready && <p role="status" className={styles.message}>正在绘制第 {number} 页…</p>}
    <div className={styles.page} style={{ width: zoom + "%" }} hidden={!ready}>
      <canvas ref={canvas} role="img" aria-label={`PDF 第 ${number} 页`} className={selecting ? styles.selecting : ""}
        onPointerDown={event => {
          if (!selecting || !event.isPrimary || event.button !== 0) return;
          event.currentTarget.setPointerCapture(event.pointerId);
          origin.current = { ...point(event), id: event.pointerId };
        }} onPointerMove={event => drag(event, false)} onPointerUp={event => drag(event, true)}
        onPointerCancel={() => { setArea(null); origin.current = null; }} />
      {selected.map((index, i) => boxes[index] && <i key={index} ref={i === 0 ? highlight : undefined}
        className={styles.highlight} style={styleBox(boxes[index])} />)}
      {area && <i className={styles.area} style={styleBox(area)} />}
    </div>
  </div>;
}

function PdfView({ pdf, title, remember, onClose, localOnly, local, file, revisionId }: Props & {
  pdf: PdfSession, title: string, remember: boolean, onClose: Props["onClose"],
}) {
  const progress = usePdfProgress(pdf, remember, onClose);
  const number = progress?.page;
  const [loaded, setLoaded] = useState<{ number: number, data?: PdfPage, error?: string }>();
  const [zoom, setZoom] = useState(100);
  const [reflow, setReflow] = useState(false);
  const [selecting, setSelecting] = useState(false);
  const [selected, setSelected] = useState<number[]>([]);
  const [hint, setHint] = useState("");
  const [confirm, setConfirm] = useState(false);
  const current = loaded?.number === number ? loaded : undefined;
  const [corrections, setCorrections] = useState<Record<number,PdfPage>>({});
  const [generation, setGeneration] = useState(0);
  const text = number && current?.data?.needsOcr ? corrections[number] ?? current.data : current?.data;
  const canRead = !!text?.blocks.length;
  const showText = reflow && canRead;
  const article = useRef<HTMLElement>(null);
  const highlight = useRef<HTMLElement>(null);
  useEffect(() => {
    if (!number) return;
    const controller = new AbortController();
    pdf.read(number, controller.signal).then(data => {
      if (controller.signal.aborted) return;
      setLoaded({ number, data });
      if (data.confidence !== "high") setReflow(false);
    }, error => {
      if (!controller.signal.aborted) { setLoaded({ number, error: error.message }); setReflow(false); }
    });
    return () => controller.abort();
  }, [pdf, number]);
  useLayoutEffect(() => {
    if (showText) highlight.current?.scrollIntoView({ block: "center", behavior: "instant" });
  }, [selected, showText, current]);
  useLayoutEffect(() => {
    article.current?.focus({ preventScroll: true });
  }, [number]);
  if (!progress || !number) return <p className="container" role="status">正在确认访客身份…</p>;
  const jump: Jump = (page, blocks = []) => {
    if (!Number.isInteger(page) || page < 1 || page > pdf.count) return;
    progress.update(page);
    setSelected(blocks);
    setHint("");
    setSelecting(false);
  };
  const message = current?.error || (!current ? "正在提取文字…" : text?.needsOcr
    ? "未检测到文本层，可能是扫描页或空白页。"
    : text?.confidence === "low" ? "文字顺序可能有误，请对照原页核对。" : "");
  return <div className={`container ${reader.reader}`} inert={progress.refreshing} aria-busy={progress.refreshing}
    onKeyDown={event => {
      if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey || event.target instanceof HTMLInputElement
        || event.target instanceof HTMLTextAreaElement || event.target instanceof HTMLSelectElement) return;
      if (event.key === "ArrowLeft" || event.key === "ArrowRight") {
        event.preventDefault();
        jump(number + (event.key === "ArrowLeft" ? -1 : 1));
      }
    }}>
    <header className={reader.mast}>
      <h1><Icon name="book" size={22} /><bdi>{title}</bdi></h1>
      <button className="button button-secondary button-small" onClick={() => onClose()}><Icon name="close" size={15} />关闭文件</button>
    </header>
    <div className={reader.layout}>
      <aside className={`${reader.tools} ${styles.tools}`} aria-label="阅读工具">
        <form className={styles.jump} onSubmit={event => {
          event.preventDefault();
          jump(Number(new FormData(event.currentTarget).get("page")));
        }}>
          <input key={number} name="page" type="number" aria-label="跳至页码" min={1} max={pdf.count} defaultValue={number} required />
          <span>/ {pdf.count} 页</span><button className="inline-button">跳转</button>
        </form>
        <Search key={generation} pdf={pdf} jump={jump} corrections={corrections} />
        <select value="" disabled={!progress.bookmarks.length} aria-label="书签" onChange={event => jump(Number(event.target.value))}>
          <option value="" disabled>{progress.bookmarks.length ? `共 ${progress.bookmarks.length} 处书签` : "暂无书签"}</option>
          {progress.bookmarks.map(n => <option key={n} value={n}>第 {n} 页</option>)}
        </select>
        <button className={`button button-secondary button-small ${reader.mark}`} aria-pressed={progress.marked}
          onClick={() => progress.update(number, true)}><Icon name="bookmark" size={16} />{progress.marked ? "移除书签" : "添加书签"}</button>
        <ReadingSync pdf file={local && !localOnly ? file : undefined} revisionId={revisionId} position={progress.position}
          valid={a => a.spineIndex >= 0 && a.spineIndex < pdf.count && a.blockId === 0 && a.graphemeOffset === 0}
          apply={p => { progress.apply(p); setSelected([]); setHint(""); setSelecting(false); }} />
        <div className={reader.storage}>
          <p role="status">{progress.refreshing ? "正在确认访客身份…" : progress.notice}</p>
          {progress.canForget && (confirm ? <div>
            <p>清除这份文件的进度和所有书签？</p>
            <button className="inline-button" onClick={() => { progress.forget(); setConfirm(false); }}>确认清除</button>
            <button className="inline-button" onClick={() => setConfirm(false)}>取消</button>
          </div> : <button className="inline-button" onClick={() => setConfirm(true)}>清除本书记录</button>)}
        </div>
      </aside>
      <section className={`${reader.sheet} ${styles.sheet}`}>
        <div className={styles.bar}>
          <div role="group" aria-label="阅读模式">
            <button aria-pressed={!showText} onClick={() => setReflow(false)}>原页</button>
            <button disabled={!canRead} aria-pressed={showText} onClick={() => { setReflow(true); setSelecting(false); }}>文本重排</button>
          </div>
          <button aria-pressed={selecting} disabled={!canRead || showText} onClick={() => { setSelecting(!selecting); setHint(""); }}>框选定位</button>
          <div role="group" aria-label="缩放">
            <button aria-label="缩小" disabled={zoom <= 75} onClick={() => setZoom(zoom - 25)}>−</button>
            <button aria-label="重置缩放" onClick={() => setZoom(100)}>{zoom}%</button>
            <button aria-label="放大" disabled={zoom >= 250} onClick={() => setZoom(zoom + 25)}>+</button>
          </div>
        </div>
        {message && <p role="status" className={styles.note}>{message}</p>}
        {local && <OcrReview pdf={pdf} file={file} page={number} scan={!!current?.data?.needsOcr} jump={jump}
          publish={(n,data) => {
            setCorrections(old => ({...old,[n]:data}));
            setGeneration(value => value+1);
            setSelected([]);
            setHint("");
          }} />}
        {(selecting || hint) && <p role="status" className={styles.note}>{selecting ? "在原页上点击或框选文字，再切换到文本重排查看。" : hint}</p>}
        <article className={styles.content} tabIndex={-1} ref={article} aria-label={`PDF 第 ${number} 页正文`}>
          {showText ? <div key={number} className={styles.text} style={{ fontSize: 19 * zoom / 100 }}>
            {text.blocks.map((line, index) => <p key={index} dir="auto" onClick={() => setSelected([index])}>
              {selected.includes(index) ? <mark ref={index === selected[0] ? highlight : undefined}>{line}</mark> : line}
            </p>)}
          </div> : <Original key={number} pdf={pdf} number={number} zoom={zoom} selecting={selecting} selected={selected}
            boxes={text?.boxes ?? []} select={indices => {
              setSelected(indices);
              setSelecting(false);
              setHint(indices.length ? `已定位 ${indices.length} 行，切换到文本重排可查看对应文字。` : "此处没有可定位的文字，请重新框选。");
            }} />}
        </article>
        <div className={reader.pager}>
          <button disabled={number === 1} onClick={() => jump(number - 1)}><Icon name="chevron" size={15} />上一页</button>
          <span aria-live="polite" aria-atomic="true">第 {number} / {pdf.count} 页</span>
          <button disabled={number === pdf.count} onClick={() => jump(number + 1)}>下一页<Icon name="chevron" size={15} /></button>
        </div>
      </section>
    </div>
  </div>;
}
