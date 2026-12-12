"use client";

import Link from "next/link";
import { useState } from "react";
import { useShelf } from "./shelf-provider";
import { useAuth } from "./auth-provider";
import type { ReadingStatus } from "@/lib/shelf-store";
import { categoryInfo } from "@/lib/catalogue";
import { BookCover } from "./art";
import { Icon } from "./icon";
import { EmptyState, LoadingCards } from "./common";

const statuses: { id: ReadingStatus; name: string }[] = [
  { id: "want", name: "想读" }, { id: "reading", name: "在读" }, { id: "read", name: "已读" },
];

export function Bookshelf() {
  const shelf = useShelf();
  const auth = useAuth();
  const [filter, setFilter] = useState("all");
  const filtered = shelf.entries.filter(entry => filter === "all" || entry.status === filter);
  const unreadable = shelf.mode === "unavailable" || (!shelf.ready && Boolean(shelf.error));

  return <div className="container page-container shelf-page">
    <div className="page-heading route-page-heading"><div><span className="eyebrow">YOUR PERSONAL ARCHIVE</span><h1>我的书架</h1><p>把想读的故事留下，让下一次出发有迹可循。</p></div><div className="shelf-reading-links">
      <Link className="button button-secondary" href="/reader"><Icon name="book" size={17} />本机阅读</Link>
      <Link className="button button-secondary" href="/library"><Icon name="shield" size={17} />私有书库</Link>
      <Link className="button button-secondary" href="/plans"><Icon name="compass" size={17} />我的阅读计划</Link>
    </div></div>
    <div className="shelf-storage-note"><Icon name="info" size={18} />
      {shelf.mode === "account" ? <p><strong>账户书架</strong> · {auth.user?.username} · 记录保存在当前账户，登录后可在其他设备继续整理。</p>
        : shelf.mode === "guest" ? <p><strong>本机书架</strong> · 记录保存在当前浏览器，不跨设备同步。清除浏览器数据会移除这些记录。 <Link href="/account">登录或创建账户</Link></p>
        : <p>{shelf.mode === "loading" ? "正在确认当前书架…" : "暂时无法确认登录状态，请重试后继续整理书架。"}</p>}
    </div>
    {shelf.mode === "account" && <div className="shelf-import-panel">
      <div><h2>接续本机书架</h2><p>本机有 {shelf.guestCount} 部作品。导入会保留账户内已有作品的阅读状态，本机副本仍会保留。</p>
        {shelf.guestError && <p className="inline-error">{shelf.guestError}</p>}
      </div>
      <button type="button" className="button button-secondary button-small" onClick={() => void shelf.importGuest()} disabled={!shelf.ready || shelf.busy || !shelf.guestCount || Boolean(shelf.guestError)}><Icon name="upload" size={16} />导入本机书架</button>
    </div>}
    {shelf.notice && <div className="shelf-result-notice" role="status"><Icon name="check" size={17} /><p>{shelf.notice}</p></div>}
    {shelf.error && shelf.ready && <div className="shelf-result-notice shelf-result-error" role="alert"><p>{shelf.error}</p><button className="inline-button" type="button" disabled={shelf.busy} onClick={shelf.retry}>重新读取书架</button></div>}
    <div className="shelf-tabs" role="group" aria-label="阅读状态筛选">
      <button className={filter === "all" ? "active" : ""} onClick={() => setFilter("all")}>全部<span>{shelf.entries.length}</span></button>
      {statuses.map(status => <button key={status.id} className={filter === status.id ? "active" : ""} onClick={() => setFilter(status.id)}>{status.name}<span>{shelf.entries.filter(entry => entry.status === status.id).length}</span></button>)}
    </div>
    {unreadable ? <div className="state-panel error-panel" role="alert"><Icon name="info" size={30} /><h2>书架暂时无法读取</h2><p>{shelf.error ?? auth.error ?? "请重新确认登录状态。"}</p><button className="button button-secondary" type="button" onClick={shelf.retry}>重试</button></div>
      : !shelf.ready ? <LoadingCards count={3} />
      : filtered.length === 0 ? <EmptyState title={shelf.entries.length ? "这个分区暂时没有作品" : "书架的第一格，留给你想读的故事"} message="在作品卡片或详情页点击收藏，就能把作品加入这里。" />
      : <div className="shelf-grid">{filtered.map(entry => <article className="shelf-card" key={entry.id}>
        <Link href={`/works/${entry.id}`} className="shelf-cover" aria-label={`查看 ${entry.title}`}><BookCover category={entry.category} title={entry.title} /></Link>
        <div className="shelf-card-content">
          <span className="eyebrow">{categoryInfo(entry.category)?.name}</span><h2><Link href={`/works/${entry.id}`}>{entry.chineseTitle || entry.title}</Link></h2>
          {entry.chineseTitle && <p className="original-title">{entry.title}</p>}<p className="work-author">{entry.author}</p>
          <Link className="text-link" href={"/read/"+entry.id}>阅读与续读</Link>
          <div className="shelf-card-actions">
            <label className="sr-only" htmlFor={`status-${entry.id}`}>修改 {entry.title} 的阅读状态</label>
            <select id={`status-${entry.id}`} value={entry.status} disabled={shelf.busy} onChange={event => void shelf.setStatus(entry.id, event.target.value as ReadingStatus)}>{statuses.map(status => <option key={status.id} value={status.id}>{status.name}</option>)}</select>
            <button className="icon-button" disabled={shelf.busy} onClick={() => void shelf.remove(entry.id)} aria-label={`从书架移除 ${entry.title}`} title="从书架移除"><Icon name="trash" size={17} /></button>
          </div>
        </div>
      </article>)}</div>}
    <p className="shelf-footnote">{shelf.mode === "account" ? "账户书架展示当前书目名称，阅读状态会在保存后同步。" : "本机书架展示收藏时的书目名称。"}最新版本与来源信息请以作品详情为准。</p>
  </div>;
}
