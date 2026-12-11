"use client";
import { useEffect, useState } from "react";
import { apiFetch } from "./api";
import { AUTH_REQUEST_TIMEOUT_MS, withRequestDeadline } from "./request-deadline";
import type { RequestScope } from "./account-state";

/** Query state is scoped at render time as well as at completion, preventing a flash of an old user's data. */
export function useReviewQuery<T>(url: string | null, scope?: RequestScope, revision = 0, refreshKey = "") {
  const [attempt, setAttempt] = useState(0);
  const key = `${revision}:${attempt}:${url ?? ""}:${refreshKey}`;
  const [state, setState] = useState<{ key: string; ticket: number; data: T | null; error: string | null; loading: boolean } | null>(null);
  useEffect(() => {
    if (!url) { setState(null); return; }
    const controller = new AbortController();
    const ticket = scope?.capture() ?? 0;
    const current = () => !controller.signal.aborted && (!scope || scope.isCurrent(ticket));
    setState({ key, ticket, data: null, error: null, loading: true });
    withRequestDeadline(signal => apiFetch<T>(url, { signal }), controller.signal, AUTH_REQUEST_TIMEOUT_MS, "读取档案超时，请重试。")
      .then(data => { if (current()) setState({ key, ticket, data, error: null, loading: false }); })
      .catch(error => { if (current()) setState({ key, ticket, data: null, error: error instanceof Error ? error.message : "读取失败，请重试。", loading: false }); });
    return () => controller.abort();
  }, [url, key, scope]);
  const valid = !!url && state?.key === key && (!scope || scope.isCurrent(state.ticket));
  return { data: valid ? state.data : null, error: valid ? state.error : null, loading: !!url && (!valid || state.loading), retry: () => setAttempt(value => value + 1) };
}
