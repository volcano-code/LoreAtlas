"use client";
import { useEffect, useRef, useState } from "react";
import { useAuth } from "@/components/auth-provider";
import { ApiError, apiFetch } from "./api";
import { AUTH_REQUEST_TIMEOUT_MS, withRequestDeadline } from "./request-deadline";
import { isPlanStateCurrent, type PlanRequest } from "./reading-plan-state";

export function usePlanOperation<T>(selectionKey: string) {
  const auth = useAuth();
  const key = `${auth.revision}:${selectionKey}`;
  const keyRef = useRef(key);
  keyRef.current = key;
  const controller = useRef<AbortController | null>(null);
  const generation = useRef(0);
  const [state, setState] = useState<{ key: string; ticket: number; busy: boolean; data: T | null; error: string | null } | null>(null);
  useEffect(() => () => { controller.current?.abort(); ++generation.current; }, [key]);
  const visible = isPlanStateCurrent(state, key, auth.scope);

  async function perform(request: PlanRequest, validate?: (value: T) => T): Promise<T | null> {
    const ticket = auth.revision;
    if (!auth.scope.isCurrent(ticket)) return null;
    controller.current?.abort();
    const active = new AbortController();
    controller.current = active;
    const run = ++generation.current;
    const current = () => !active.signal.aborted && run === generation.current && key === keyRef.current && auth.scope.isCurrent(ticket);
    setState({ key, ticket, busy: true, data: null, error: null });
    try {
      const received = await withRequestDeadline(signal => apiFetch<T>(request.url, {
        method: request.method, headers: request.headers, signal,
        ...(request.body !== undefined ? { body: JSON.stringify(request.body) } : {}),
      }), active.signal, AUTH_REQUEST_TIMEOUT_MS, "阅读计划服务响应超时，请重新读取后再试。");
      const data: T = validate ? validate(received) : received;
      if (!current()) return null;
      setState({ key, ticket, busy: false, data, error: null });
      return data;
    } catch (error) {
      if (!current()) return null;
      setState({ key, ticket, busy: false, data: null, error: error instanceof Error ? error.message : "操作尚未完成，请重试。" });
      if (error instanceof ApiError && (error.status === 401 || error.status === 403)) void auth.refresh("登录状态发生变化，请确认当前账户后继续。");
      return null;
    }
  }

  const clear = () => { controller.current?.abort(); ++generation.current; setState(null); };
  return { perform, clear, data: visible ? state!.data : null, busy: visible && state!.busy, error: visible ? state!.error : null };
}
