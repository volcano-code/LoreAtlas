import { useEffect, useLayoutEffect, useMemo, useState } from "react";
import type { PdfSession } from "@/lib/pdf-reader";
import { parseV2, positionKey, storePosition, toggleAnchor, type Position } from "@/lib/reader-position";
import { useAuth } from "./auth-provider";

type State = { position: Position, key: string | null, blocked: boolean, notice: string };
const unavailable = "本机记录不可用。本次进度和书签只在当前页面保留。";
const invalid = "无法定位原有记录，已保留原数据。可清除本书记录后重新打开。";
const cleared = "本书记录已清除。本次已转为临时阅读。";
const at = (page: number) => ({ spineIndex: page - 1, blockId: 0, graphemeOffset: 0 });

// A PDF page has one stable original-page anchor even when it has no text layer.
// Reuse v2's numeric-only records, validation and bookmark merging.
export function usePdfProgress(pdf: PdfSession, remember: boolean, close: (error?: string) => void) {
  const auth = useAuth();
  const guest = auth.status === "guest" && auth.scope.isCurrent(auth.revision);
  const pages = useMemo(() => Array.from({ length: pdf.count }, (_, chapter) => ({
    chapter, paragraphs: [], anchors: [], endOffsets: [],
  })), [pdf]);
  const [state, setState] = useState<State | null>(null);

  useLayoutEffect(() => {
    if (remember && auth.status === "authenticated") {
      close("访客续读已关闭。请重新选取文件进行临时阅读。");
      return;
    }
    if (state) {
      if (state.key && auth.status === "unavailable") setState({ ...state, key: null, notice: unavailable });
      return;
    }
    if (remember && auth.status === "loading") return;
    const initial: State = { position: { anchor: at(1), bookmarks: [] }, key: null, blocked: false, notice: "" };
    if (!remember || !guest || !pdf.digest) {
      setState({ ...initial, notice: remember ? unavailable : "" });
      return;
    }
    const key = positionKey(pdf.digest);
    try {
      const saved = localStorage.getItem(key);
      const position = saved === null ? initial.position : parseV2(saved, pages);
      if (!position) { setState({ ...initial, key, blocked: true, notice: invalid }); return; }
      if (saved === null) storePosition(key, position);
      setState({ ...initial, key, position });
    } catch { setState({ ...initial, notice: unavailable }); }
  }, [state, auth.status, guest, remember, pages, pdf, close]);

  const key = state?.key;
  useEffect(() => {
    if (!key) return;
    function sync(event: StorageEvent) {
      if (event.storageArea !== localStorage || (event.key !== null && event.key !== key)) return;
      const removed = event.newValue === null;
      const saved = parseV2(event.newValue, pages);
      setState(current => {
        if (!current || current.key !== key) return current;
        if (removed) return { ...current, key: null, notice: cleared };
        if (!saved) return { ...current, blocked: true, notice: invalid };
        return { ...current, position: { ...current.position, bookmarks: saved.bookmarks } };
      });
    }
    window.addEventListener("storage", sync);
    return () => window.removeEventListener("storage", sync);
  }, [key, pages]);

  if (!state) return null;
  const page = state.position.anchor.spineIndex + 1;
  const bookmarks = state.position.bookmarks.map(item => item.spineIndex + 1);
  const marked = bookmarks.includes(page);

  function update(number: number, toggle = false) {
    if (!state || !Number.isInteger(number) || number < 1 || number > pdf.count) return;
    function merge(previous: Position) {
      const next = { ...previous, anchor: at(number) };
      return toggle ? toggleAnchor(next, !marked) : next;
    }
    const local = { ...state, position: merge(state.position) };
    if (!key || state.blocked || !guest || !auth.scope.isCurrent(auth.revision)) { setState(local); return; }
    try {
      const raw = localStorage.getItem(key);
      if (raw === null) { setState({ ...local, key: null, notice: cleared }); return; }
      const saved = parseV2(raw, pages);
      if (!saved) { setState({ ...local, blocked: true, notice: invalid }); return; }
      const position = merge(saved);
      storePosition(key, position);
      setState({ ...state, position });
    } catch { setState({ ...local, blocked: true, notice: unavailable }); }
  }

  function forget() {
    if (!state || !key || !guest || !auth.scope.isCurrent(auth.revision)) return;
    try {
      localStorage.removeItem(key);
      setState({ ...state, key: null, notice: cleared });
    } catch { setState({ ...state, blocked: true, notice: "清除失败，请检查本机存储权限。" }); }
  }

  return {
    position:state.position, apply:(position:Position) => setState({...state,position}),
    page, bookmarks, marked, update, forget, canForget: !!key && guest,
    refreshing: !!key && auth.status === "loading",
    notice: state.notice || (key ? "已开启本机续读，仅保存原页页码和书签。" : auth.user ? "关闭后不保留未同步的更改。" : "临时阅读，关闭后不保留进度和书签。"),
  };
}
