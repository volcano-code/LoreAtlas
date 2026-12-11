"use client";

import { useEffect, useRef, useState } from "react";
import { useAuth } from "@/components/auth-provider";
import { ApiError, apiFetch } from "./api";
import { AUTH_REQUEST_TIMEOUT_MS, withRequestDeadline } from "./request-deadline";
import {
  appendRunEvent, isRunStateCurrent, isRunTerminal, readRunStream, RunStreamError,
  validateRunDetail, validateRunEventPage, type RunDetail, type RunEvent, type RunEventPage,
} from "./run-state";

type Connection = "connecting" | "live" | "reconnecting" | "complete" | "paused";
type State = { key: string; ticket: number; run: RunDetail | null; events: RunEvent[]; loading: boolean; connection: Connection; error: string | null };

function pause(ms: number, signal: AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    if (signal.aborted) { reject(new DOMException("Request cancelled", "AbortError")); return; }
    const abort = () => { clearTimeout(timer); reject(new DOMException("Request cancelled", "AbortError")); };
    const timer = setTimeout(() => { signal.removeEventListener("abort", abort); resolve(); }, ms);
    signal.addEventListener("abort", abort, { once: true });
  });
}

/** The stream is a bounded subscription, independent from the durable task's lifetime. */
export function useRecommendationRun(id: string) {
  const auth = useAuth();
  const [attempt, setAttempt] = useState(0);
  const key = `${auth.revision}:${id}:${attempt}`;
  const keyRef = useRef(key); keyRef.current = key;
  const [state, setState] = useState<State | null>(null);
  const allowed = auth.status === "authenticated";

  useEffect(() => {
    if (!allowed) { setState(null); return; }
    const controller = new AbortController(), ticket = auth.revision;
    const current = () => !controller.signal.aborted && keyRef.current === key && auth.scope.isCurrent(ticket);
    let run: RunDetail | null = null, events: RunEvent[] = [];
    const publish = (connection: Connection, error: string | null = null) => {
      if (current()) setState({ key, ticket, run, events, loading: !run, connection, error });
    };
    const path = `/api/v1/me/recommendation-runs/${encodeURIComponent(id)}`;
    const read = <T,>(url: string) => withRequestDeadline(signal => apiFetch<T>(url, { signal }),
      controller.signal, AUTH_REQUEST_TIMEOUT_MS, "读取运行记录超时，请重新连接。");
    const readDetail = async () => {
      const next = validateRunDetail(await read<RunDetail>(path));
      if (next.id !== id) throw new Error("运行记录不匹配，请返回历史列表重新选择。");
      run = next;
      return next;
    };
    const fail = (error: unknown) => {
      if (!current()) return;
      publish("paused", error instanceof Error ? error.message : "暂时无法读取运行记录，请重试。");
      if ((error instanceof ApiError || error instanceof RunStreamError) && (error.status === 401 || error.status === 403))
        void auth.refresh("登录状态发生变化，请确认当前账户后继续。");
    };
    publish("connecting");
    void (async () => {
      try {
        await readDetail();
        if (!current()) return;
        const page = validateRunEventPage(await read<RunEventPage>(`${path}/events?after=0`), id);
        events = page.items;
        await readDetail();
        if (!current()) return;
        // Detail may be newer than the event snapshot. Always resume from an event
        // actually received, so a concurrent completion cannot erase its progress.
        if (isRunTerminal(page.status)) { publish("complete"); return; }
        publish("connecting");
        for (let reconnect = 0; reconnect <= 3; reconnect++) {
          if (!current()) return;
          if (reconnect) { publish("reconnecting"); await pause(1000, controller.signal); }
          let streamError: unknown = null;
          try {
            await withRequestDeadline(signal => readRunStream(`${path}/stream`, events.at(-1)?.sequence ?? 0, signal, event => {
              if (!current()) return;
              events = appendRunEvent(events, event);
              if (run && event.type === "started" && !isRunTerminal(run.status))
                run = { ...run, status: "running", startedAt: event.createdAt, lastSequence: event.sequence };
              else if (run && event.type === "terminal")
                run = { ...run, status: event.data.status, error: event.data.error, finishedAt: event.createdAt, lastSequence: event.sequence };
              publish("live");
            }), controller.signal, 25_000, "实时连接已暂停，正在确认最新运行状态。");
          } catch (error) {
            if (!current()) return;
            if ((error instanceof ApiError || error instanceof RunStreamError) && (error.status === 401 || error.status === 403)) throw error;
            streamError = error;
          }
          if (!current()) return;
          // GET is authoritative for the final immutable result, even if the last
          // SSE connection closed before delivering its terminal event.
          const latest = await readDetail();
          if (!current()) return;
          if (isRunTerminal(latest.status)) {
            const complete = validateRunEventPage(await read<RunEventPage>(`${path}/events?after=0`), id);
            events = complete.items;
            publish("complete"); return;
          }
          if (reconnect === 3) {
            publish("paused", streamError instanceof Error ? streamError.message : "自动续接次数已用完。任务仍在服务端执行，可重新连接查看。");
            return;
          }
        }
      } catch (error) { fail(error); }
    })();
    return () => controller.abort();
    // auth.refresh is stable; the revision and synchronous scope are the ownership boundary.
  }, [allowed, auth.revision, auth.scope, id, key]);

  const visible = allowed && isRunStateCurrent(state, key, auth.scope);
  return {
    run: visible ? state!.run : null, events: visible ? state!.events : [],
    loading: allowed && (!visible || state!.loading), error: visible ? state!.error : null,
    connection: visible ? state!.connection : "connecting" as Connection,
    retry: () => setAttempt(value => value + 1),
  };
}

export function useRunMutation(id: string) {
  const auth = useAuth();
  const controller = useRef<AbortController | null>(null);
  const key = `${auth.revision}:${id}`;
  const keyRef = useRef(key); keyRef.current = key;
  const [state, setState] = useState<{ key: string; ticket: number; busy: boolean; error: string | null } | null>(null);
  useEffect(() => () => { controller.current?.abort(); controller.current = null; }, [key]);
  const visible = isRunStateCurrent(state, key, auth.scope);

  async function perform(action: "cancel" | "delete"): Promise<boolean> {
    if (auth.status !== "authenticated" || !auth.csrfToken || controller.current || !auth.scope.isCurrent(auth.revision)) return false;
    const active = new AbortController(), ticket = auth.revision;
    controller.current = active;
    const current = () => !active.signal.aborted && keyRef.current === key && auth.scope.isCurrent(ticket);
    setState({ key, ticket, busy: true, error: null });
    try {
      await withRequestDeadline(signal => apiFetch(`/api/v1/me/recommendation-runs/${encodeURIComponent(id)}${action === "cancel" ? "/cancel" : ""}`, {
        method: action === "cancel" ? "POST" : "DELETE", signal, headers: { "X-CSRF-Token": auth.csrfToken! },
      }), active.signal, AUTH_REQUEST_TIMEOUT_MS, "操作响应超时，请重新读取运行状态后确认。");
      if (!current()) return false;
      setState({ key, ticket, busy: false, error: null }); return true;
    } catch (error) {
      if (!current()) return false;
      setState({ key, ticket, busy: false, error: error instanceof Error ? error.message : "操作未完成，请重试。" });
      if (error instanceof ApiError && (error.status === 401 || error.status === 403)) void auth.refresh("登录状态发生变化，请确认当前账户后继续。");
      return false;
    } finally { if (controller.current === active) controller.current = null; }
  }
  return { perform, busy: visible && state!.busy, error: visible ? state!.error : null };
}
