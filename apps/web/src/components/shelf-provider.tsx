"use client";

import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from "react";
import type { Work } from "@/lib/types";
import { ApiError, apiFetch } from "@/lib/api";
import {
  accountShelfEntries, guestImportItems, shelfConflictMessage,
  type AccountShelfEntry, type ServerShelfItem, type ShelfImportResult,
} from "@/lib/account-state";
import { parseShelf, SHELF_KEY, toShelfEntry, type ReadingStatus, type ShelfEntry } from "@/lib/shelf-store";
import { useAuth } from "./auth-provider";

type ShelfMode = "guest" | "account" | "loading" | "unavailable";
type ShelfContextType = {
  entries: ShelfEntry[];
  mode: ShelfMode;
  ready: boolean;
  busy: boolean;
  error: string | null;
  notice: string | null;
  guestCount: number;
  guestError: string | null;
  toggle: (work: Work) => Promise<void>;
  remove: (id: string) => Promise<void>;
  setStatus: (id: string, status: ReadingStatus) => Promise<void>;
  saveStatus: (work: Work, status: ReadingStatus) => Promise<void>;
  importGuest: () => Promise<void>;
  retry: () => void;
};
type ServerState = {
  owner: string;
  entries: AccountShelfEntry[];
  ready: boolean;
  error: string | null;
  notice: string | null;
};
const emptyServer: ServerState = { owner: "", entries: [], ready: false, error: null, notice: null };
const ShelfContext = createContext<ShelfContextType | null>(null);

export function ShelfProvider({ children }: { children: ReactNode }) {
  const auth = useAuth();
  const mode: ShelfMode = auth.status === "authenticated" ? "account" : auth.status;
  const owner = `${mode}:${auth.user?.id ?? ""}:${auth.revision}`;
  const ownerRef = useRef(owner);
  ownerRef.current = owner;
  const [guest, setGuest] = useState<{ entries: ShelfEntry[]; ready: boolean; error: string | null }>({ entries: [], ready: false, error: null });
  const [server, setServer] = useState<ServerState>(emptyServer);
  const serverRef = useRef(server);
  const readController = useRef<AbortController | null>(null);
  const readGeneration = useRef(0);
  const operation = useRef<{ owner: string; controller: AbortController } | null>(null);
  const [busyOwner, setBusyOwner] = useState<string | null>(null);

  const commitServer = useCallback((next: ServerState) => {
    serverRef.current = next;
    setServer(next);
  }, []);
  const current = useCallback((key: string, revision: number) => (
    ownerRef.current === key && auth.scope.isCurrent(revision)
  ), [auth.scope]);

  const syncGuest = useCallback(() => {
    try {
      setGuest({ entries: parseShelf(localStorage.getItem(SHELF_KEY)), ready: true, error: null });
    } catch {
      setGuest({ entries: [], ready: true, error: "浏览器未允许本地存储，本机书架暂时无法保存。" });
    }
  }, []);
  useEffect(() => {
    syncGuest();
    const onStorage = (event: StorageEvent) => {
      if (event.key === SHELF_KEY || event.key === null) syncGuest();
    };
    window.addEventListener("storage", onStorage);
    return () => window.removeEventListener("storage", onStorage);
  }, [syncGuest]);

  const loadServer = useCallback(async (key: string, revision: number): Promise<boolean> => {
    if (!current(key, revision)) return false;
    readController.current?.abort();
    const active = new AbortController();
    readController.current = active;
    const generation = ++readGeneration.current;
    const old = serverRef.current;
    commitServer({ ...(old.owner === key ? old : emptyServer), owner: key, ready: false, error: null });
    try {
      const data = await apiFetch<{ items: ServerShelfItem[]; total: number }>("/api/v1/me/shelf", { signal: active.signal });
      const entries = accountShelfEntries(data.items);
      if (!current(key, revision) || generation !== readGeneration.current) return false;
      commitServer({ ...serverRef.current, owner: key, entries, ready: true, error: null });
      return true;
    } catch (error) {
      if (!current(key, revision) || generation !== readGeneration.current || active.signal.aborted) return false;
      commitServer({ ...serverRef.current, owner: key, ready: false, error: error instanceof Error ? error.message : "账户书架暂时无法读取，请重试。" });
      if (error instanceof ApiError && (error.status === 401 || error.status === 403)) {
        void auth.refresh("登录状态发生变化，请确认当前账户后继续。");
      }
      return false;
    }
  }, [auth.refresh, commitServer, current]);

  useEffect(() => {
    // Public entries are also filtered by owner during render, before this cleanup runs.
    readController.current?.abort();
    ++readGeneration.current;
    operation.current?.controller.abort();
    operation.current = null;
    setBusyOwner(null);
    commitServer({ ...emptyServer, owner });
    if (mode === "account") void loadServer(owner, auth.revision);
    if (mode === "guest") syncGuest();
    return () => {
      readController.current?.abort();
      ++readGeneration.current;
      operation.current?.controller.abort();
      operation.current = null;
    };
  }, [owner, mode, auth.revision, commitServer, loadServer, syncGuest]);

  const updateGuest = (change: (entries: ShelfEntry[]) => ShelfEntry[]) => {
    if (mode !== "guest" || !current(owner, auth.revision)) return;
    try {
      const next = change(parseShelf(localStorage.getItem(SHELF_KEY)));
      if (next.length > 500) throw new Error("本机书架最多保存 500 部作品，请先移除一些记录。");
      localStorage.setItem(SHELF_KEY, JSON.stringify(next));
      setGuest({ entries: next, ready: true, error: null });
    } catch (error) {
      setGuest(old => ({ ...old, error: error instanceof Error && error.message.includes("500")
        ? error.message : "本机书架保存失败，请检查浏览器存储权限或可用空间。" }));
    }
  };

  const mutateServer = async (
    perform: (signal: AbortSignal, headers: Record<string, string>, entries: AccountShelfEntry[]) => Promise<void>,
  ) => {
    const revision = auth.revision;
    const old = serverRef.current;
    if (mode !== "account" || !auth.csrfToken || !current(owner, revision) ||
      old.owner !== owner || !old.ready || operation.current) return;
    const active = new AbortController();
    const pending = { owner, controller: active };
    operation.current = pending;
    setBusyOwner(owner);
    // A read begun before this write cannot overwrite its result.
    readController.current?.abort();
    ++readGeneration.current;
    commitServer({ ...old, error: null, notice: null });
    try {
      await perform(active.signal, { "Content-Type": "application/json", "X-CSRF-Token": auth.csrfToken }, old.entries);
    } catch (error) {
      if (!current(owner, revision) || active.signal.aborted) return;
      if (error instanceof ApiError && error.status === 409) {
        const refreshed = await loadServer(owner, revision);
        if (current(owner, revision)) commitServer({ ...serverRef.current, error: shelfConflictMessage(refreshed) });
      } else {
        commitServer({ ...serverRef.current, error: error instanceof Error ? error.message : "账户书架保存失败，请重试。" });
        if (error instanceof ApiError && (error.status === 401 || error.status === 403)) {
          void auth.refresh("登录状态发生变化，请确认当前账户后继续。");
        }
      }
    } finally {
      if (operation.current === pending) {
        operation.current = null;
        setBusyOwner(null);
      }
    }
  };

  const remove = async (id: string) => {
    if (mode === "guest") {
      updateGuest(old => old.filter(entry => entry.id !== id));
      return;
    }
    await mutateServer(async (signal, headers, entries) => {
      const entry = entries.find(item => item.id === id);
      if (!entry) return;
      await apiFetch<void>(`/api/v1/me/shelf/${encodeURIComponent(id)}?expectedVersion=${entry.version}`, { method: "DELETE", signal, headers });
      if (current(owner, auth.revision)) commitServer({ ...serverRef.current, entries: entries.filter(item => item.id !== id) });
    });
  };

  const put = async (id: string, status: ReadingStatus) => {
    await mutateServer(async (signal, headers, entries) => {
      const entry = entries.find(item => item.id === id);
      if (!entry && entries.length >= 500) throw new Error("账户书架最多保存 500 部作品，请先移除一些记录。");
      const item = await apiFetch<ServerShelfItem>(`/api/v1/me/shelf/${encodeURIComponent(id)}`, {
        method: "PUT", signal, headers,
        body: JSON.stringify({ status, expectedVersion: entry?.version ?? 0 }),
      });
      const [next] = accountShelfEntries([item]);
      if (current(owner, auth.revision)) commitServer({
        ...serverRef.current,
        entries: entry ? entries.map(value => value.id === id ? next : value) : [...entries, next],
      });
    });
  };

  const toggle = async (work: Work) => {
    if (mode === "guest") {
      updateGuest(old => old.some(entry => entry.id === work.id)
        ? old.filter(entry => entry.id !== work.id) : [...old, toShelfEntry(work)]);
      return;
    }
    if (serverRef.current.owner !== owner) return;
    if (serverRef.current.entries.some(entry => entry.id === work.id)) await remove(work.id);
    else await put(work.id, "want");
  };

  const setStatus = async (id: string, status: ReadingStatus) => {
    if (mode === "guest") {
      updateGuest(old => old.map(entry => entry.id === id ? { ...entry, status } : entry));
      return;
    }
    if (serverRef.current.entries.some(entry => entry.id === id)) await put(id, status);
  };

  const saveStatus = async (work: Work, status: ReadingStatus) => {
    if (mode === "guest") {
      updateGuest(old => old.some(entry => entry.id === work.id)
        ? old.map(entry => entry.id === work.id ? { ...entry, status } : entry)
        : [...old, toShelfEntry(work, status)]);
      return;
    }
    await put(work.id, status);
  };

  const importGuest = async () => {
    await mutateServer(async (signal, headers) => {
      let entries: ShelfEntry[];
      try { entries = parseShelf(localStorage.getItem(SHELF_KEY)); }
      catch { throw new Error("无法读取本机书架，请检查浏览器存储权限。"); }
      if (!entries.length) {
        syncGuest();
        commitServer({ ...serverRef.current, notice: "本机书架暂无可导入的作品。" });
        return;
      }
      const result = await apiFetch<ShelfImportResult>("/api/v1/me/shelf/import", {
        method: "POST", signal, headers, body: JSON.stringify({ items: guestImportItems(entries) }),
      });
      if (!current(owner, auth.revision)) return;
      await loadServer(owner, auth.revision);
      if (current(owner, auth.revision)) commitServer({
        ...serverRef.current,
        notice: `导入完成：新增 ${result.created} 部，保留 ${result.preserved} 部已有记录的阅读状态。本机副本已保留。`,
      });
    });
  };

  const ownsServer = server.owner === owner;
  const entries = mode === "guest" ? guest.entries : mode === "account" && ownsServer ? server.entries : [];
  const ready = mode === "guest" ? guest.ready : mode === "account" && ownsServer && server.ready;
  const error = mode === "guest" ? guest.error : mode === "account" && ownsServer ? server.error : null;
  const retry = () => {
    if (mode === "account" && !operation.current) void loadServer(owner, auth.revision);
    else if (mode === "guest") syncGuest();
    else if (mode === "unavailable") void auth.refresh();
  };

  return <ShelfContext.Provider value={{
    entries, mode, ready, error, busy: busyOwner === owner,
    notice: mode === "account" && ownsServer ? server.notice : null,
    guestCount: guest.entries.length, guestError: guest.error,
    toggle, remove, setStatus, saveStatus, importGuest, retry,
  }}>{children}</ShelfContext.Provider>;
}

export function useShelf() {
  const context = useContext(ShelfContext);
  if (!context) throw new Error("ShelfProvider missing");
  return context;
}
