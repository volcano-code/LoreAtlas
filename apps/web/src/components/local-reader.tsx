"use client";

import Link from "next/link";
import { Fragment, useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { characters, fingerprint, fromChapters, readLocalText, repaginate, type TextBook } from "@/lib/local-text";
import { compareAnchors, locate, pageAnchor, type Anchor } from "@/lib/reader-anchor";
import { legacyKey, migrateV1, parseV2, positionKey, storePosition, toggleAnchor, type Position } from "@/lib/reader-position";
import { parseEpub, type EpubDocument, type EpubPosition } from "@/lib/epub-reader";
import { useAuth } from "./auth-provider";
import { ReadingSync } from "./reading-sync";
import { PdfReader } from "./pdf-page";
import { Icon } from "./icon";
import { Sigil } from "./art";
import styles from "./local-reader.module.css";

type Selection = {
  file: File;
  book: TextBook & { fingerprint: string | null; legacySafe: boolean };
  title: string;
  epub?: EpubDocument;
  remember: boolean;
};
type Reading = {
  file?: File;
  revisionId?: string;
  book: TextBook;
  title: string;
  epub?: EpubDocument;
  position: Position;
  key: string | null;
  oldKey: string | null;
  blocked: string;
};
const unavailable = "本机存储不可用。本次可继续阅读，新的进度和书签只在当前页面保留。";

const uncertain = "无法定位原有记录，已保留原数据。本次为临时阅读，可清除本书记录后重新打开。";

function restore(book: TextBook, digest: string | null, legacySafe: boolean): Pick<Reading, "key" | "oldKey" | "position" | "blocked"> {
  const position: Position = { anchor: pageAnchor(book.pages, 0), bookmarks: [] };
  const temporary = { position, key: null, oldKey: null, blocked: "" };
  if (!digest) return temporary;
  const key = positionKey(digest);
  const oldKey = legacyKey(digest);
  let previous: Position | null = null;
  let existing = false;
  try {
    const saved = localStorage.getItem(key);
    const old = saved === null ? localStorage.getItem(oldKey) : null;
    existing = saved !== null || old !== null;
    previous = saved !== null ? parseV2(saved, book.pages)
      : old === null ? position : legacySafe ? migrateV1(old, book.pages) : null;
    if (!previous) return { key, oldKey, position, blocked: uncertain };
    if (saved === null) {
      storePosition(key, previous);
      // Delete the legacy record only after its replacement was saved.
      if (old !== null) localStorage.removeItem(oldKey);
    }
    return { key, oldKey, position: previous, blocked: "" };
  } catch {
    return existing ? { key, oldKey, position: previous ?? position, blocked: unavailable } : temporary;
  }
}

export function LocalReader({ sourceFile, revisionId, onReturn, localOnly }: { localOnly?: boolean; revisionId?: string; sourceFile?: File; onReturn?: () => void }) {
  const [pdf, setPdf] = useState<{ file: File; remember: boolean } | null>(null);
  const input = useRef<HTMLInputElement>(null);
  const [reading, setReading] = useState<Reading | null>(null);
  const [remember, setRemember] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [dragging, setDragging] = useState(false);
  const auth = useAuth();
  const active = useRef<AbortController | null>(null);
  const [pending, setPending] = useState<Selection | null>(null);
  const sequence = useRef(0);

  const owner = useRef<string | undefined>(undefined);
  useLayoutEffect(() => {
    if (sourceFile || auth.status === "loading") return;
    if (owner.current && owner.current !== auth.user?.id) {
      sequence.current++;
      active.current?.abort();
      setPending(null);
      setReading(null);
      setPdf(null);
      setBusy(false);
    }
    owner.current = auth.user?.id;
  }, [auth.status, auth.user, sourceFile]);

  // Returning from the native file chooser may trigger an account refresh.
  // Wait for the guest check before touching the shared browser record.
  useLayoutEffect(() => {
    if (auth.status === "authenticated" || auth.status === "unavailable") setRemember(false);
    if (auth.status === "authenticated" && reading?.key) {
      setReading(null);
      setError("访客续读已关闭。请重新选取文件进行临时阅读。");
      return;
    }
    if (!pending || (pending.remember && auth.status === "loading")) return;
    const { book, epub, title } = pending;
    const maySave = pending.remember && auth.status === "guest" && auth.scope.isCurrent(auth.revision);
    const stored = restore(book, maySave ? book.fingerprint : null, book.legacySafe);
    if (pending.remember && !maySave) setError("暂时无法确认访客身份。本次仅临时阅读。");
    else if (stored.blocked) setError(stored.blocked);
    else if (pending.remember && !stored.key) setError(unavailable);
    setReading({ file:sourceFile || localOnly ? undefined : pending.file, revisionId, book, epub, title, ...stored });
    setPending(null);
    setRemember(false);
    setBusy(false);
  }, [auth.status, auth.scope, auth.revision, pending, reading]);

  useEffect(() => () => { sequence.current++; active.current?.abort(); }, []);

  useEffect(() => {
    if (sourceFile) void open(sourceFile, false);
  }, [sourceFile]);

  async function open(file: File, save = remember) {
    const request = ++sequence.current;
    const controller = new AbortController();
    active.current?.abort();
    active.current = controller;
    setBusy(true);
    setError("");
    try {
      if (/\.pdf$/i.test(file.name)) {
        setBusy(false);
        setPdf({ file, remember: save });
        return;
      }
      const epub = /\.epub$/i.test(file.name) ? await parseEpub(file, controller.signal) : undefined;
      const book = epub
        ? { ...fromChapters(epub.chapters), fingerprint: save ? await fingerprint(await file.arrayBuffer()) : null, legacySafe: false }
        : await readLocalText(file, save);
      if (request !== sequence.current) return;
      setPending({ file, book, epub, remember: save, title: file.name.replace(/\.(txt|epub)$/i, "") || "本机文稿" });
    } catch (cause) {
      if (request === sequence.current) {
        setBusy(false);
        setError(cause instanceof Error && !(cause instanceof DOMException)
          ? cause.message : "无法读取这个文件，请检查文件权限后重试。");
      }
    } finally {
      if (request === sequence.current) active.current = null;
    }
  }

  if (pdf) return <PdfReader local={!sourceFile} localOnly={localOnly} revisionId={revisionId} file={pdf.file} remember={pdf.remember} onClose={message => {
    setPdf(null);
    setRemember(false);
    setError(message ?? "");
    if (!message) onReturn?.();
  }} />;
  if (reading) {
    return <ReaderPages reading={reading} warning={error} onClose={() => {
      setReading(null);
      onReturn?.();
      setError("");
      window.scrollTo({ top: 0, behavior: "instant" });
    }} />;
  }
  if (sourceFile) return <div className="container page-container">
    {error ? <p role="alert">{error}</p> : <p role="status">正在准备阅读…</p>}
    <button type="button" className="button button-secondary" onClick={onReturn}>返回书库</button>
  </div>;
  return <div className={`container page-container ${styles.container}`}>
    <Link className="text-link" href="/shelf">返回我的书架</Link>　<Link href="/library" className="text-link">我的私有书库</Link>
    <section className={`${styles.welcome} ${dragging ? styles.target : ""}`} aria-busy={busy}
      onDragOver={event => { event.preventDefault(); setDragging(true); }}
      onDragLeave={event => {
        if (!(event.relatedTarget instanceof Node) || !event.currentTarget.contains(event.relatedTarget)) setDragging(false);
      }}
      onDrop={event => {
        event.preventDefault();
        setDragging(false);
        if (busy) return;
        if (event.dataTransfer.files.length !== 1) setError("请每次选择一个 TXT、EPUB 或 PDF 文件。");
        else void open(event.dataTransfer.files[0]);
      }}>
      <div className={styles.cover} aria-hidden="true">
        <div><span>LoreAtlas</span><Sigil /><i /></div>
      </div>
      <div className={styles.intro}>
        <h1>本机阅读</h1>
        <p>打开你有权阅读的文本。正文只在当前页面显示，不上传到服务器，也不加入公开书库。本机扫描版 PDF 可识别简体中文和英文。</p>
        <label className={styles.consent}>
          <input type="checkbox" checked={remember} onChange={event => setRemember(event.target.checked)} disabled={busy || auth.status !== "guest"} />
          在本机记住进度和书签
        </label>
        <p className={styles.note}>{auth.status === "guest"
          ? "勾选后只保存文件指纹、阅读位置和书签。下次勾选并打开同一份文件即可续读。共用设备建议不勾选。"
          : auth.status === "loading" ? "正在确认访客身份。你可以直接打开文件临时阅读。"
           : localOnly ? "本次阅读记录不会同步到账户。" : "本机续读仅限访客。登录后可在阅读工具中选择同步位置。"}</p>
        <input type="file" hidden ref={input} accept=".txt,.epub,.pdf,application/pdf,text/plain,application/epub+zip" aria-label="选择 TXT、EPUB 或 PDF 文件"
          onChange={event => {
            const file = event.target.files?.[0];
            event.target.value = "";
            if (file) void open(file);
          }} />
        <button type="button" className="button button-primary" onClick={() => input.current?.click()} disabled={busy}>
          <Icon name="book" size={18} />{busy ? (pending ? "正在确认访客身份…" : "正在分章…") : "打开 TXT、EPUB 或 PDF 文件"}
        </button>
        {busy && <button type="button" className="inline-button" onClick={() => {
          sequence.current++;
          active.current?.abort();
          setPending(null);
          setBusy(false);
        }}>取消打开</button>}
        <p className={styles.hint}>{dragging ? "松开即可打开文件" : "也可拖入 UTF-8 TXT（5 MiB）、可重排 EPUB（30 MiB）或 PDF（100 MiB，1000 页以内）。仅支持未加密文件。"}</p>
        {error && <p role="alert" className={styles.warning}>{error}</p>}
      </div>
    </section>
  </div>;
}

function useNarrowLayout() {
  const [narrow, setNarrow] = useState(() => window.matchMedia("(max-width: 640px)").matches);
  useEffect(() => {
    const query = window.matchMedia("(max-width: 640px)");
    const refresh = () => setNarrow(query.matches);
    refresh();
    query.addEventListener("change", refresh);
    return () => query.removeEventListener("change", refresh);
  }, []);
  return narrow;
}

function LocalImage({ image }: { image: EpubDocument["images"][number] }) {
  const ref = useRef<HTMLImageElement>(null);
  useEffect(() => {
    const url = URL.createObjectURL(image.blob);
    if (ref.current) ref.current.src = url;
    return () => URL.revokeObjectURL(url);
  }, [image]);
  return <img ref={ref} className={styles.illustration} alt={image.alt} />;
}

function sourceAnchor(item: EpubPosition): Anchor {
  return { spineIndex: item.chapter, blockId: item.paragraph, graphemeOffset: item.graphemeOffset ?? 0 };
}

function usePageSize(size: number) {
  const [layout, setLayout] = useState(size);
  useEffect(() => {
    const timeout = setTimeout(() => setLayout(size), 140);
    return () => clearTimeout(timeout);
  }, [size]);
  return layout;
}

// Convert the caret to a source position, keeping a selected passage available for copying.
function clickedOffset(element: HTMLElement, line: string) {
  const selection = window.getSelection();
  if (!selection?.isCollapsed || !selection.focusNode || !element.contains(selection.focusNode)) return null;
  const range = document.createRange();
  range.selectNodeContents(element);
  range.setEnd(selection.focusNode, selection.focusOffset);
  const offset = range.toString().length;
  let cursor = 0;
  const parts = Array.from(characters(line));
  for (let i = 0; i < parts.length; i++) {
    cursor += parts[i].length;
    if (cursor > offset) return i;
  }
  return Math.max(0, parts.length - 1);
}

function ReaderPages({ reading, warning, onClose }: { reading: Reading; warning: string; onClose: () => void }) {
  const { book, epub } = reading;
  const auth = useAuth();
  const { chapters } = book;
  const [key, setKey] = useState(reading.key);
  const refreshing = Boolean(key && auth.status === "loading");
  const [writeFailed, setWriteFailed] = useState(Boolean(reading.blocked));
  const [position, setPosition] = useState(reading.position);
  const [notice, setNotice] = useState(warning);
  const [size, setSize] = useState(19);
  const [paper, setPaper] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const article = useRef<HTMLElement>(null);
  const marker = useRef<HTMLElement>(null);
  const narrow = useNarrowLayout();
  const layoutSize = usePageSize(size);
  const pages = useMemo(() => {
    if (!narrow && layoutSize === 19) return book.pages;
    const scale = (narrow ? 0.46 : 1) * (19 / layoutSize) ** 2;
    return repaginate(book, Math.round(900 * scale), Math.round(1200 * scale));
  }, [book, narrow, layoutSize]);
  const { anchor, bookmarks } = position;
  const page = locate(pages, anchor)!;
  const current = pages[page];
  const references = useMemo(() => {
    const links = new Map<number, EpubDocument["links"]>();
    for (const link of epub?.links ?? []) {
      if (link.chapter !== current.chapter) continue;
      if (!links.has(link.paragraph)) links.set(link.paragraph, []);
      links.get(link.paragraph)!.push(link);
    }
    return links;
  }, [epub, current.chapter]);
  const marked = bookmarks.some(item => compareAnchors(item, anchor) === 0);
  const options = useMemo(() => {
    const seen = new Set<number>();
    return bookmarks.map(item => {
      const index = locate(pages, item)!;
      const value = seen.has(index) ? [index, item.blockId, item.graphemeOffset].join("-") : String(index);
      seen.add(index);
      return { index, item, value };
    });
  }, [bookmarks, pages]);
  const follow = useRef(false);
  useLayoutEffect(() => {
    if (follow.current) {
      article.current?.focus({ preventScroll: true });
      follow.current = false;
    }
    const target = marker.current;
    if (target) {
      const top = target.getBoundingClientRect().top;
      if (top < 90 || top > window.innerHeight - 60) target.scrollIntoView({block:"center",behavior:"instant"});
    } else if (article.current && article.current.getBoundingClientRect().top < 0) {
      article.current.scrollIntoView({block:"start",behavior:"instant"});
    }
  }, [anchor, pages]);
  useEffect(() => { article.current?.focus({ preventScroll: true }); }, []);

  useLayoutEffect(() => {
    if (key && auth.status === "unavailable") {
      setKey(null);
      setConfirm(false);
      setNotice("暂时无法确认访客身份，已转为临时阅读。上次保存的记录仍保留在本机。");
    }
  }, [key, auth.status]);

  function stopSaving() {
    setKey(null);
    setConfirm(false);
    setNotice("其他页面已清除本书记录。此页已切换为临时阅读。");
  }

  useEffect(() => {
    if (!key) return;
    function sync(event: StorageEvent) {
      if (event.storageArea !== localStorage || (event.key !== null && event.key !== key)) return;
      if (event.newValue === null) return stopSaving();
      if (writeFailed) return;
      const saved = parseV2(event.newValue, book.pages);
      if (saved) setPosition(previous => ({ ...previous, bookmarks: saved.bookmarks }));
      else { setNotice(uncertain); setWriteFailed(true); }
    }
    window.addEventListener("storage", sync);
    return () => window.removeEventListener("storage", sync);
  }, [key, book, writeFailed]);

  function update(next: Anchor, changeMark = false) {
    const merge = (prior: Position) => {
      const nextPosition = { ...prior, anchor: next };
      return changeMark ? toggleAnchor(nextPosition, !marked) : nextPosition;
    };
    setPosition(merge(position));
    if (!key || writeFailed || auth.status !== "guest" || !auth.scope.isCurrent(auth.revision)) return;
    try {
      const raw = localStorage.getItem(key);
      if (raw === null) return stopSaving();
      const saved = parseV2(raw, book.pages);
      if (!saved) { setWriteFailed(true); setNotice(uncertain); return; }
      const merged = merge(saved);
      storePosition(key, merged);
      setPosition(merged);
    } catch {
      setWriteFailed(true);
      setNotice(unavailable);
    }
  }

  function forget() {
    if (!key || auth.status !== "guest" || !auth.scope.isCurrent(auth.revision)) return;
    try {
      if (reading.oldKey) localStorage.removeItem(reading.oldKey);
      localStorage.removeItem(key);
      setKey(null);
      setNotice("已清除这份文件的本机记录。本次阅读的进度和书签将在关闭文件后消失。");
    } catch {
      setNotice("无法清除记录，请检查浏览器的本机存储权限。");
    }
    setConfirm(false);
  }

  function goTo(next: Anchor) {
    if (locate(pages, next) === null) return;
    follow.current = true;
    update({ ...next });
  }

  function jump(next: number) {
    if (next >= 0 && next < pages.length) goTo(pageAnchor(pages, next));
  }

  return <div inert={refreshing} aria-busy={refreshing} className={`container ${styles.reader}`} onKeyDown={event => {
    if (event.altKey || event.ctrlKey || event.metaKey || event.shiftKey || event.target instanceof HTMLInputElement || event.target instanceof HTMLTextAreaElement || event.target instanceof HTMLSelectElement) return;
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
          <select aria-label="章节" value={current.chapter} onChange={event => goTo({spineIndex:Number(event.target.value), blockId:0, graphemeOffset:0})}>
            {chapters.map((chapter, i) => <option key={i} value={i}>{chapter.title}</option>)}
          </select>
        </label>
        {!!epub?.toc.length && <label>原书目录
          <select aria-label="原书目录" value="" onChange={event => {
            const entry = epub.toc[Number(event.target.value)];
            if (entry) goTo(sourceAnchor(entry));
          }}>
            <option value="" disabled>跳到目录位置</option>
            {epub.toc.map((entry, i) => <option key={i} value={i}>{entry.title}</option>)}
          </select>
        </label>}
        <label>书签
          <select aria-label="书签" value="" disabled={!bookmarks.length}
            onChange={event => { const mark = options.find(o => o.value === event.target.value); if (mark) goTo(mark.item); }}>
            <option value="" disabled>{bookmarks.length ? `共 ${bookmarks.length} 处书签` : "暂无书签"}</option>
            {options.map(({index, item, value}) => <option key={value} value={value}>
              第 {index+1} 页 · {chapters[item.spineIndex].title} · 第 {item.blockId+1} 段 · 第 {item.graphemeOffset+1} 字
            </option>)}
          </select>
        </label>
        <button type="button" className={`button button-secondary button-small ${styles.mark}`}
          aria-pressed={marked} onClick={() => update(anchor, true)}>
          <Icon name="bookmark" size={16} />{marked ? "移除书签" : "添加书签"}
        </button>
        <ReadingSync file={reading.file} revisionId={reading.revisionId} position={position}
          valid={a => locate(pages,a) !== null} apply={setPosition} />
        <div className={styles.settings}>
          <div role="group" aria-label="正文字号">
            <button type="button" aria-label="减小字号" disabled={size <= 15} onClick={() => setSize(size-2)}>A−</button>
            <span>{size}</span>
            <button type="button" aria-label="增大字号" disabled={size >= 29} onClick={() => setSize(size+2)}>A+</button>
          </div>
          <button type="button" onClick={() => setPaper(!paper)}><i />{paper ? "夜读" : "纸色"}</button>
        </div>
        <div className={styles.storage}>
          <p className={styles.location}>第 {anchor.blockId+1} 段 · 第 {anchor.graphemeOffset+1} 字　点击正文定位</p>
          <p role="status">{refreshing ? "正在确认访客身份…" : notice || (key ? "已开启本机续读，不同步到账户。" : auth.user && (reading.file || reading.revisionId) ? "关闭后不保留未同步的更改。" : "临时阅读，关闭文件后不保留本次进度和书签。")}</p>
          {key && (confirm ? <div>
            <p>清除这份文件的进度和所有书签？</p>
            <button type="button" className="inline-button" onClick={forget}>确认清除</button>
            <button type="button" className="inline-button" onClick={() => setConfirm(false)}>取消</button>
          </div> : <button type="button" className="inline-button" onClick={() => setConfirm(true)}>清除本书记录</button>)}
        </div>
      </aside>
      <div className={`${styles.sheet} ${paper ? styles.paper : ""}`}>
        <article ref={article} tabIndex={-1} style={{ fontSize: size }} aria-labelledby="chapter-title">
          {marked && <span className={styles.ribbon} aria-label="已收藏此处" />}
          <h2 id="chapter-title" dir="auto">{chapters[current.chapter].title}</h2>
          {current.paragraphs.map((line, index) => {
            const start = current.anchors[index];
            const active = start.blockId === anchor.blockId;
            const offset = anchor.graphemeOffset - start.graphemeOffset;
            const chars = active ? Array.from(characters(line)) : [];
            const image = !start.graphemeOffset && epub?.images.find(item =>
              item.chapter === start.spineIndex && item.paragraph === start.blockId);
            const links = references.get(start.blockId)?.filter(link => {
              const offset = link.graphemeOffset ?? 0;
              return start.graphemeOffset <= offset && offset < current.endOffsets[index];
            });
            return <Fragment key={index}>
              {image && <LocalImage image={image} />}
              <p dir="auto" onClick={event => {
                const relative = clickedOffset(event.currentTarget, line);
                if (relative !== null) update({ ...start, graphemeOffset: start.graphemeOffset + relative });
              }}>{active ? <>
                {chars.slice(0, offset).join("")}
                <mark ref={marker} className={styles.cursor}>{chars[offset]}</mark>
                {chars.slice(offset + 1).join("")}
              </> : line}</p>
              {!!links?.length && <div className={styles.references}>{links.map((link, n) =>
                <button key={n} type="button" onClick={() => goTo(sourceAnchor(link.target))}>{link.label}</button>
              )}</div>}
            </Fragment>;
          })}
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
