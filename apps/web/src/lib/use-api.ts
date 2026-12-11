"use client";
import { useEffect, useState } from "react";
import { apiFetch } from "./api";
export function useApi<T>(url: string | null) {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(Boolean(url));
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    if (!url) { setData(null); setError(null); setLoading(false); return; }
    const controller = new AbortController();
    setLoading(true); setError(null); setData(null);
    apiFetch<T>(url, { signal: controller.signal }).then(result => { if (!controller.signal.aborted) setData(result); }).catch(err => {
      if (!controller.signal.aborted) setError(err instanceof Error ? err.message : "加载失败，请重试。");
    }).finally(() => { if (!controller.signal.aborted) setLoading(false); });
    return () => controller.abort();
  }, [url, attempt]);
  return { data, error, loading, retry: () => setAttempt(x => x + 1) };
}
