"use client";

import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from "react";
import { ApiError, apiFetch } from "@/lib/api";
import { RequestScope, validateSession, type AccountSession } from "@/lib/account-state";
import { AUTH_REQUEST_TIMEOUT_MS, withRequestDeadline } from "@/lib/request-deadline";

type AuthStatus = "loading" | "guest" | "authenticated" | "unavailable";
type AuthState = AccountSession & {
  status: AuthStatus;
  error: string | null;
  busy: boolean;
  revision: number;
};
type AuthContextValue = AuthState & {
  scope: RequestScope;
  refresh: (message?: string) => Promise<void>;
  login: (username: string, password: string) => Promise<void>;
  register: (username: string, password: string, displayName?: string) => Promise<void>;
  logout: () => Promise<void>;
};
const anonymous: AccountSession = { user: null, csrfToken: null, expiresAt: null };
const initial: AuthState = { ...anonymous, status: "loading", error: null, busy: false, revision: 0 };
const AuthContext = createContext<AuthContextValue | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [state, setState] = useState<AuthState>(initial);
  const stateRef = useRef(state);
  const scope = useRef(new RequestScope()).current;
  const busy = useRef(false);
  const controller = useRef<AbortController | null>(null);
  const channel = useRef<BroadcastChannel | null>(null);
  const pendingRefresh = useRef(false);

  const commit = useCallback((next: AuthState) => {
    stateRef.current = next;
    setState(next);
  }, []);

  const run = useCallback(async (path: string, body?: Record<string, unknown>, notice?: string): Promise<void> => {
    if (busy.current) {
      if (path !== "session") throw new Error("正在确认登录状态，请稍后再试。");
      return;
    }
    busy.current = true;
    const previous = stateRef.current;
    const revision = scope.invalidate();
    controller.current?.abort();
    const active = new AbortController();
    controller.current = active;
    commit({ ...anonymous, status: "loading", busy: true, error: null, revision });
    const mutation = path !== "session";
    try {
      const response = await withRequestDeadline(signal => apiFetch<AccountSession | undefined>(`/api/v1/auth/${path}`, {
        ...(mutation ? {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            ...(previous.csrfToken ? { "X-CSRF-Token": previous.csrfToken } : {}),
          },
          ...(body ? { body: JSON.stringify(body) } : {}),
        } : {}),
        signal,
      }), active.signal, AUTH_REQUEST_TIMEOUT_MS, "账户服务响应超时，请重试。");
      if (!scope.isCurrent(revision)) return;
      const session = path === "logout" ? anonymous : validateSession(response as AccountSession);
      commit({ ...session, status: session.user ? "authenticated" : "guest", busy: false, error: notice ?? null, revision });
    } catch (error) {
      if (!scope.isCurrent(revision) || active.signal.aborted) return;
      const message = error instanceof Error ? error.message : "账户服务暂时不可用，请重试。";
      if (path === "logout" && error instanceof ApiError && (error.status === 401 || error.status === 403)) {
        let confirmed: AccountSession;
        try {
          confirmed = validateSession(await withRequestDeadline(
            signal => apiFetch<AccountSession>("/api/v1/auth/session", { signal }),
            active.signal, AUTH_REQUEST_TIMEOUT_MS, "账户服务响应超时，请重试。",
          ));
        } catch (checkError) {
          if (!scope.isCurrent(revision) || active.signal.aborted) return;
          commit({ ...anonymous, status: "unavailable", busy: false, error: "暂时无法确认是否已退出，请重新检查登录状态。", revision });
          throw checkError;
        }
        if (!scope.isCurrent(revision)) return;
        const confirmationMessage = confirmed.user ? "登录状态已更新，请确认当前账户后再次退出。" : null;
        commit({ ...confirmed, status: confirmed.user ? "authenticated" : "guest", busy: false, error: confirmationMessage, revision });
        if (confirmed.user) throw new Error(confirmationMessage!);
        return;
      }
      // An uncertain network result must not silently become an anonymous session.
      const knownRejection = mutation && error instanceof ApiError && error.status >= 400 && error.status < 500;
      commit(knownRejection
        ? { ...previous, busy: false, error: message, revision }
        : { ...anonymous, status: "unavailable", busy: false, error: message, revision });
      if (mutation) throw error;
    } finally {
      // The browser cookie may already have changed even when this UI discarded
      // the response after focus, or could not finish reading its response body.
      if (mutation) channel.current?.postMessage({ type: "session-changed" });
      if (controller.current === active) {
        busy.current = false;
        if (pendingRefresh.current) {
          pendingRefresh.current = false;
          void run("session");
        }
      }
    }
  }, [commit, scope]);

  const refresh = useCallback((message?: string) => run("session", undefined, message), [run]);
  const login = useCallback((username: string, password: string) => run("login", { username, password }), [run]);
  const register = useCallback((username: string, password: string, displayName?: string) => (
    run("register", { username, password, ...(displayName ? { displayName } : {}) })
  ), [run]);
  const logout = useCallback(() => run("logout"), [run]);

  useEffect(() => {
    void refresh();
    const onFocus = () => {
      if (busy.current) {
        // Another tab may have changed the cookie while an auth request is pending.
        // Ignore its old response, then read the final browser session once it ends.
        pendingRefresh.current = true;
        const revision = scope.invalidate();
        commit({ ...anonymous, status: "loading", busy: true, error: null, revision });
      } else void refresh();
    };
    window.addEventListener("focus", onFocus);
    if (typeof BroadcastChannel !== "undefined") {
      channel.current = new BroadcastChannel("loreatlas.auth");
      channel.current.onmessage = event => {
        if (event.data?.type === "session-changed") onFocus();
      };
    }
    return () => {
      controller.current?.abort();
      controller.current = null;
      scope.invalidate();
      busy.current = false;
      pendingRefresh.current = false;
      window.removeEventListener("focus", onFocus);
      channel.current?.close();
      channel.current = null;
    };
  }, [commit, refresh, scope]);

  return <AuthContext.Provider value={{ ...state, scope, refresh, login, register, logout }}>{children}</AuthContext.Provider>;
}

export function useAuth() {
  const context = useContext(AuthContext);
  if (!context) throw new Error("AuthProvider missing");
  return context;
}
