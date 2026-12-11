"use client";
import Link from "next/link";
import type { Work } from "@/lib/types";
import { categoryInfo, KIND_LABELS } from "@/lib/catalogue";
import { BookCover } from "./art";
import { Icon } from "./icon";
import { useShelf } from "./shelf-provider";
export function WorkCard({ work }: { work: Work }) {
  const { entries, ready, busy, toggle } = useShelf(); const saved = entries.some(x => x.id === work.id);
  return <article className="work-card"><div className="work-card-cover"><Link href={`/works/${encodeURIComponent(work.id)}`} aria-label={`查看 ${work.chineseTitle || work.title}`}><BookCover category={work.category} title={work.title} author={work.author} /></Link><button className={`bookmark-button ${saved ? "saved" : ""}`} disabled={!ready || busy} onClick={() => void toggle(work)} aria-label={`${saved ? "从书架移除" : "加入书架"} ${work.chineseTitle || work.title}`} aria-pressed={saved}><Icon name={saved ? "check" : "bookmark"} size={17} /></button></div>
    <div className="work-card-meta"><span>{categoryInfo(work.category)?.name}</span><span>{KIND_LABELS[work.kind] ?? work.kind}</span></div>
    <h3><Link href={`/works/${encodeURIComponent(work.id)}`}>{work.chineseTitle || work.title}</Link></h3>
    {work.chineseTitle && <p className="original-title">{work.title}</p>}
    <p className="work-author">{work.author}</p><div className="work-card-bottom">{work.verifiedChinese ? <span className="status-tag verified"><Icon name="check" size={12} />中文译本已核实</span> : <span className="status-tag">{work.chineseTitleStatus === "working" ? "参考译名 · 译本待核" : "中文译本待核实"}</span>}<span className="source-count">{work.sourceIds.length} 项来源</span></div>
  </article>;
}
