"use client";

import Link from "next/link";
import { useEffect, useRef, useState } from "react";
import { readLocalText, type TextBook } from "@/lib/local-text";
import { parsePosition, positionKey, toggleBookmark, type Position } from "@/lib/reader-position";
import { Icon } from "./icon";
import { Sigil } from "./art";
import styles from "./local-reader.module.css";

type Reading = {
  book: TextBook;
  title: string;
  position: Position;
  key: string | null;
};
const unavailable = "本机存储不可用。本次可继续阅读，新的进度和书签只在当前页面保留。";

export function LocalReader() {
  const input = useRef<HTMLInputElement>(null);
  const [reading, setReading] = useState<Reading | null>(null);
  const [remember, setRemember] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [dragging, setDragging] = useState(false);
  const sequence = useRef(0);

  useEffect(() => () => { sequence.current++; }, []);

  async function open(file: File) {
    const request = ++sequence.current;
    setBusy(true);
    setError("");
    try {
      const book = await readLocalText(file, remember);
      if (request !== sequence.current) return;
      let key = remember && book.fingerprint ? positionKey(book.fingerprint) : null;
      let position: Position = { page: 0, bookmarks: [] };
      if (key) {
        try {
          const saved = localStorage.getItem(key);
          position = parsePosition(saved, book.pages.length);
          if (saved === null) localStorage.setItem(key, JSON.stringify(position));
        } catch {
          key = null;
        }
      }
      if (remember && !key) setError(unavailable);
      setReading({ book, title: file.name.replace(/\.txt$/i, "") || "本机文稿", position, key });
      setRemember(false);
    } catch (cause) {
      if (request === sequence.current) {
        setError(cause instanceof Error && !(cause instanceof DOMException)
          ? cause.message : "无法读取这个文件，请检查文件权限后重试。");
      }
    } finally {
      if (request === sequence.current) setBusy(false);
    }
  }

  if (reading) {
    return <ReaderPages reading={reading} warning={error} onClose={() => {
      setReading(null);
      setError("");
      window.scrollTo({ top: 0, behavior: "instant" });
    }} />;
  }
  return <div className={`container page-container ${styles.container}`}>
    <Link className="text-link" href="/shelf">返回我的书架</Link>
    <section className={`${styles.welcome} ${dragging ? styles.target : ""}`} aria-busy={busy}
      onDragOver={event => { event.preventDefault(); setDragging(true); }}
      onDragLeave={event => {
        if (!(event.relatedTarget instanceof Node) || !event.currentTarget.contains(event.relatedTarget)) setDragging(false);
      }}
      onDrop={event => {
        event.preventDefault();
        setDragging(false);
        if (busy) return;
        if (event.dataTransfer.files.length !== 1) setError("请每次选择一个 TXT 文件。");
        else void open(event.dataTransfer.files[0]);
      }}>
      <div className={styles.cover} aria-hidden="true">
        <div><span>LoreAtlas</span><Sigil /><i /></div>
      </div>
      <div className={styles.intro}>
        <h1>本机阅读</h1>
        <p>打开你有权阅读的文本。正文只在当前页面显示，不上传到服务器，也不加入公开书库。</p>
        <label className={styles.consent}>
          <input type="checkbox" checked={remember} onChange={event => setRemember(event.target.checked)} disabled={busy} />
          在本机记住进度和书签
        </label>
        <p className={styles.note}>勾选后，浏览器会保存文件指纹、页码和书签，不保存文件名或正文。下次勾选并打开同一份文件即可续读。共用设备建议不勾选。</p>
        <input type="file" hidden ref={input} accept=".txt,text/plain" aria-label="选择 TXT 文件"
          onChange={event => {
            const file = event.target.files?.[0];
            event.target.value = "";
            if (file) void open(file);
          }} />
        <button type="button" className="button button-primary" onClick={() => input.current?.click()} disabled={busy}>
          <Icon name="book" size={18} />{busy ? "正在分章…" : "打开 TXT 文件"}
        </button>
        <p className={styles.hint}>{dragging ? "松开即可打开文件" : "也可拖入文件，支持 UTF-8 编码，最大 5 MiB。"}</p>
        {error && <p role="alert" className={styles.warning}>{error}</p>}
      </div>
    </section>
  </div>;
}

function ReaderPages({ reading, warning, onClose }: { reading: Reading; warning: string; onClose: () => void }) {
  const { pages, chapters } = reading.book;
  const [key, setKey] = useState(reading.key);
  const [writeFailed, setWriteFailed] = useState(false);
  const [position, setPosition] = useState(reading.position);
  const [notice, setNotice] = useState(warning);
  const [size, setSize] = useState(19);
  const [paper, setPaper] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const article = useRef<HTMLElement>(null);
  const { page, bookmarks } = position;
  const current = pages[page];
  const marked = bookmarks.includes(page);

  useEffect(() => { article.current?.focus({ preventScroll: true }); }, []);

  function stopSaving() {
    setKey(null);
    setConfirm(false);
    setNotice("其他页面已清除本书记录。此页已切换为临时阅读。");
  }

  useEffect(() => {
    if (!key) return;
    function sync(event: StorageEvent) {
      if (event.storageArea !== localStorage || (event.key !== null && event.key !== key)) return;
      if (event.newValue === null) {
        stopSaving();
      } else if (!writeFailed) {
        // Share bookmarks across tabs without moving the reader away from the current page.
        const saved = parsePosition(event.newValue, pages.length);
        setPosition(previous => ({ ...previous, bookmarks: saved.bookmarks }));
      }
    }
    window.addEventListener("storage", sync);
    return () => window.removeEventListener("storage", sync);
  }, [key, pages.length, writeFailed]);

  function update(next: Position) {
    setPosition(next);
    if (!key || writeFailed) return;
    try {
      const raw = localStorage.getItem(key);
      if (raw === null) return stopSaving();
      const saved = parsePosition(raw, pages.length);
      const latest = { ...saved, page: next.page };
      const changed = next.bookmarks.includes(page) !== saved.bookmarks.includes(page);
      const merged = next.page === page && changed ? toggleBookmark(latest) : latest;
      localStorage.setItem(key, JSON.stringify(merged));
      setPosition(merged);
    } catch {
      setWriteFailed(true);
      setNotice(unavailable);
    }
  }

  function forget() {
    if (!key) return;
    try {
      localStorage.removeItem(key);
      setKey(null);
      setNotice("已清除这份文件的本机记录。本次阅读的进度和书签将在关闭文件后消失。");
    } catch {
      setNotice("无法清除记录，请检查浏览器的本机存储权限。");
    }
    setConfirm(false);
  }

  function jump(next: number) {
    if (!Number.isInteger(next) || next < 0 || next >= pages.length || next === page) return;
    update({ ...position, page: next });
    article.current?.focus({ preventScroll: true });
    article.current?.scrollIntoView({ block: "start", behavior: "instant" });
  }

  return <div className={`container ${styles.reader}`} onKeyDown={event => {
    if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey || event.target instanceof HTMLSelectElement) return;
    if (event.key === "ArrowLeft" || event.key === "ArrowRight") {
      event.preventDefault();
      jump(page + (event.key === "ArrowLeft" ? -1 : 1));
    }
  }}>
    <header className={styles.mast}>
      <h1><Icon name="book" size={22} /><bdi>{reading.title}</bdi></h1>
      <button type="button" className="button button-secondary button-small" onClick={onClose}><Icon name="close" size={15} />关闭文件</button>
    </header>
    <div className={styles.layout}>
      <aside className={styles.tools} aria-label="阅读工具">
        <label>章节
          <select aria-label="章节" value={current.chapter} onChange={event => jump(chapters[Number(event.target.value)].firstPage)}>
            {chapters.map((chapter, i) => <option key={i} value={i}>{chapter.title}</option>)}
          </select>
        </label>
        <label>书签
          <select aria-label="书签" value="" disabled={!bookmarks.length}
            onChange={event => { if (event.target.value) jump(Number(event.target.value)); }}>
            <option value="" disabled>{bookmarks.length ? `共 ${bookmarks.length} 处书签` : "暂无书签"}</option>
            {bookmarks.map(index => <option key={index} value={index}>第 {index+1} 页 · {chapters[pages[index].chapter].title}</option>)}
          </select>
        </label>
        <button type="button" className={`button button-secondary button-small ${styles.mark}`}
          aria-pressed={marked} onClick={() => update(toggleBookmark(position))}>
          <Icon name="bookmark" size={16} />{marked ? "移除书签" : "添加书签"}
        </button>
        <div className={styles.settings}>
          <div role="group" aria-label="正文字号">
            <button type="button" aria-label="减小字号" disabled={size <= 15} onClick={() => setSize(size-2)}>A−</button>
            <span>{size}</span>
            <button type="button" aria-label="增大字号" disabled={size >= 29} onClick={() => setSize(size+2)}>A+</button>
          </div>
          <button type="button" onClick={() => setPaper(!paper)}><i />{paper ? "夜读" : "纸色"}</button>
        </div>
        <div className={styles.storage}>
          <p role="status">{notice || (key ? "已开启本机续读，不同步到账户。" : "临时阅读，关闭文件后不保留本次进度和书签。")}</p>
          {key && (confirm ? <div>
            <p>清除这份文件的进度和所有书签？</p>
            <button type="button" className="inline-button" onClick={forget}>确认清除</button>
            <button type="button" className="inline-button" onClick={() => setConfirm(false)}>取消</button>
          </div> : <button type="button" className="inline-button" onClick={() => setConfirm(true)}>清除本书记录</button>)}
        </div>
      </aside>
      <div className={`${styles.sheet} ${paper ? styles.paper : ""}`}>
        <article ref={article} tabIndex={-1} style={{ fontSize: size }} aria-labelledby="chapter-title">
          {marked && <span className={styles.ribbon} aria-label="已收藏本页" />}
          <h2 id="chapter-title" dir="auto">{chapters[current.chapter].title}</h2>
          {current.paragraphs.map((line, index) => <p key={index} dir="auto">{line}</p>)}
        </article>
        <div className={styles.pager}>
          <button type="button" disabled={page === 0} onClick={() => jump(page-1)}><Icon name="chevron" size={15} />上一页</button>
          <span aria-live="polite" aria-atomic="true">第 {page+1} / {pages.length} 页</span>
          <button type="button" disabled={page === pages.length-1} onClick={() => jump(page+1)}>下一页<Icon name="chevron" size={15} /></button>
        </div>
      </div>
    </div>
  </div>;
}
