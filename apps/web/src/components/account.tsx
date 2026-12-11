"use client";

import Link from "next/link";
import { useRef, useState, type FormEvent } from "react";
import { useAuth } from "./auth-provider";
import { Icon } from "./icon";

export function Account() {
  const auth = useAuth();
  const [formMode, setFormMode] = useState<"login" | "register">("login");
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [formError, setFormError] = useState<string | null>(null);
  const submitting = useRef(false);
  const [pending, setPending] = useState(false);

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (submitting.current || auth.busy) return;
    submitting.current = true;
    setPending(true);
    setFormError(null);
    try {
      if (formMode === "register") await auth.register(username.trim(), password, displayName.trim() || undefined);
      else await auth.login(username.trim(), password);
    } catch (error) {
      setFormError(error instanceof Error ? error.message : "账户操作未完成，请重试。");
    } finally {
      setPassword("");
      submitting.current = false;
      setPending(false);
    }
  };
  const logout = async () => {
    if (submitting.current || auth.busy) return;
    submitting.current = true;
    setPending(true);
    setFormError(null);
    try { await auth.logout(); }
    catch (error) { setFormError(error instanceof Error ? error.message : "退出未完成，请重试。"); }
    finally { submitting.current = false; setPending(false); }
  };
  const changeMode = (next: "login" | "register") => {
    setFormMode(next);
    setFormError(null);
    setPassword("");
  };
  const blocked = pending || auth.busy || auth.status === "loading";
  const error = formError ?? auth.error;

  return <div className="container page-container account-page">
    <div className="page-heading">
      <span className="eyebrow">YOUR READING IDENTITY</span>
      <h1>我的账户</h1>
      <p>为阅读留下持续的记录，在不同设备上接续你的书架。</p>
    </div>
    <div className="account-layout">
      <section className="account-panel" aria-label="账户管理" aria-busy={blocked}>
        {auth.status === "authenticated" && auth.user ? <>
          <div className="panel-title"><Icon name="shield" size={25} /><h2>阅读档案已连接</h2></div>
          <dl className="account-profile">
            <div><dt>用户名</dt><dd>{auth.user.username}</dd></div>
            <div><dt>显示名称</dt><dd>{auth.user.displayName}</dd></div>
          </dl>
          <p className="account-copy">账户书架会保留你的收藏与阅读状态。本机书架可以在书架页手动导入。</p>
          <div className="account-actions">
            <Link href="/shelf" className="button button-primary"><Icon name="book" size={18} />查看账户书架</Link>
            <Link href="/corrections" className="button button-secondary">我的纠错</Link>
            <Link href="/plans" className="button button-secondary">我的阅读计划</Link>
            <Link href="/runs" className="button button-secondary">我的运行记录</Link>
            <button type="button" className="button button-secondary" onClick={() => void logout()} disabled={blocked}>退出登录</button>
          </div>
        </> : <>
          <div className="account-tabs" role="tablist" aria-label="账户操作">
            <button id="login-tab" role="tab" aria-selected={formMode === "login"} aria-controls="account-form" className={formMode === "login" ? "active" : ""} onClick={() => changeMode("login")} disabled={blocked}>登录</button>
            <button id="register-tab" role="tab" aria-selected={formMode === "register"} aria-controls="account-form" className={formMode === "register" ? "active" : ""} onClick={() => changeMode("register")} disabled={blocked}>创建账户</button>
          </div>
          <form id="account-form" role="tabpanel" aria-labelledby={formMode === "register" ? "register-tab" : "login-tab"} onSubmit={submit}>
            <label htmlFor="account-username">用户名</label>
            <input id="account-username" name="username" autoComplete="username" autoCapitalize="none" spellCheck={false} value={username} onChange={event => setUsername(event.target.value)} minLength={3} maxLength={32} pattern="[a-zA-Z0-9_]{3,32}" required disabled={blocked} aria-describedby="username-hint" />
            <p className="field-hint" id="username-hint">3–32 位英文字母、数字或下划线，不区分大小写。</p>
            {formMode === "register" && <>
              <label htmlFor="account-display-name">显示名称</label>
              <input id="account-display-name" name="displayName" autoComplete="nickname" value={displayName} onChange={event => setDisplayName(event.target.value)} maxLength={40} disabled={blocked} aria-describedby="display-name-hint" />
              <p className="field-hint" id="display-name-hint">可选，最多 40 个字符。</p>
            </>}
            <label htmlFor="account-password">密码</label>
            <input id="account-password" name="password" type="password" autoComplete={formMode === "register" ? "new-password" : "current-password"} value={password} onChange={event => setPassword(event.target.value)} minLength={12} maxLength={128} required disabled={blocked} aria-describedby="password-hint" />
            <p className="field-hint" id="password-hint">12–128 个字符。请保管好密码，当前尚未提供密码找回。</p>
            <button className="button button-primary full-width" type="submit" disabled={blocked}>
              {pending ? <span className="spinner" /> : <Icon name="shield" size={18} />}
              {formMode === "register" ? "注册账户" : "登录"}
            </button>
          </form>
          {auth.status === "loading" && !pending && <p className="account-status" role="status">正在确认登录状态…</p>}
        </>}
        {error && <div className="account-error" role="alert"><p>{error}</p>
          {!blocked && <button type="button" className="inline-button" onClick={() => { setFormError(null); void auth.refresh(); }}>重新检查登录状态</button>}
        </div>}
      </section>
      <aside className="account-aside">
        <span className="eyebrow">ONE SHELF, EVERY CHAPTER</span>
        <h2>从收藏，到读完</h2>
        <div><Icon name="book" size={21} /><h3>账户书架</h3><p>登录后保存到当前账户，换设备登录即可继续整理。每个书架最多收录 500 部作品。</p></div>
        <div><Icon name="upload" size={21} /><h3>保留本机积累</h3><p>本机记录不会自动合并。你可以主动导入，账户内已有作品的阅读状态会被保留。</p></div>
        <div><Icon name="compass" size={21} /><h3>接续下一段阅读</h3><p>寻找下一本时，可按账户中最新的已读记录排除作品。</p></div>
        <Link href="/catalog" className="text-link">继续探索书库<Icon name="arrow" size={16} /></Link>
      </aside>
    </div>
  </div>;
}
