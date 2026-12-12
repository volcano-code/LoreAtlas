"use client";

import Link from "next/link";
import { usePathname } from "next/navigation";
import type { ReactNode } from "react";
import { Sigil } from "./art";
import { Icon } from "./icon";
import { useShelf } from "./shelf-provider";
import { useAuth } from "./auth-provider";

const nav = [
  { href: "/", label: "阅读档案" }, { href: "/catalog", label: "探索书库" },
  { href: "/recommend", label: "寻找下一本" }, { href: "/graph", label: "书目图谱" }, { href: "/routes", label: "阅读路线" }, { href: "/shelf", label: "我的书架" },
];

export function Shell({ children }: { children: ReactNode }) {
  const pathname = usePathname();
  const shelf = useShelf();
  const auth = useAuth();
  const notice = shelf.error ?? (pathname !== "/account" ? auth.error : null);

  return <>
    <a className="skip-link" href="#main-content">跳转到主要内容</a>
    <header className="site-header"><div className="header-inner">
      <Link className="brand" href="/" aria-label="LoreAtlas 首页"><Sigil className="brand-sigil" /><span><strong>LoreAtlas</strong><small>故事有迹 · 阅读有序</small></span></Link>
      <nav aria-label="主导航">{nav.map(item => <Link href={item.href} key={item.href} className={pathname === item.href || (item.href === "/catalog" && pathname.startsWith("/works/")) || (item.href === "/routes" && pathname.startsWith("/routes/")) || (item.href === "/shelf" && pathname === "/plans") || (item.href === "/recommend" && pathname.startsWith("/runs")) ? "active" : ""} aria-current={pathname === item.href ? "page" : undefined}>
        {item.label}{item.href === "/shelf" && shelf.ready && shelf.entries.length > 0 && <span className="nav-count">{shelf.entries.length}</span>}
      </Link>)}</nav>
      <div className="header-actions">
        <Link className="header-search" href="/catalog" aria-label="搜索书目"><Icon name="search" size={18} /><span>搜索书目</span><kbd>⌕</kbd></Link>
        <Link className={`header-account ${pathname === "/account" ? "active" : ""}`} href="/account" aria-current={pathname === "/account" ? "page" : undefined}><Icon name="shield" size={16} /><span>{auth.user ? "账户" : "登录"}</span></Link>
      </div>
    </div></header>
    <main id="main-content">{children}</main>
    <footer className="site-footer">
      <div className="footer-inner">
        <Link href="/" className="footer-brand"><Sigil />LoreAtlas</Link>
        <p>一份持续整理的战锤中文阅读档案。<br /><span>书目信息、中文译本与站内全文分别核实。</span></p>
        <div className="footer-links"><Link href="/routes">阅读路线</Link><Link href="/admin">档案管理</Link><Link href="/glossary">战锤术语库</Link><span>非官方网站</span></div>
      </div>
      <div className="footer-bottom"><span>为每一段阅读旅程，留下可追溯的起点。</span><span>原创界面装饰 · 无小说全文托管</span></div>
    </footer>
    {notice && pathname !== "/shelf" && <div className="storage-notice" role="alert"><Icon name="info" /><span>{notice}</span>
      {auth.status === "unavailable" ? <button type="button" className="inline-button" onClick={() => void auth.refresh()}>重试</button> : shelf.error ? <button type="button" className="inline-button" disabled={shelf.busy} onClick={shelf.retry}>重试</button> : <Link href="/account">查看账户</Link>}
    </div>}
  </>;
}
