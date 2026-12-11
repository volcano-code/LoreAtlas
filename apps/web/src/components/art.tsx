import type { CSSProperties } from "react";
import { categoryInfo } from "@/lib/catalogue";
export function Sigil({ className = "" }: { className?: string }) {
  return <svg viewBox="0 0 64 64" fill="none" className={className} aria-hidden="true"><path d="M32 4 54 17v30L32 60 10 47V17Z" /><circle cx="32" cy="32" r="15" /><path d="m32 12 9 20-9 20-9-20ZM32 4v56M10 32h44" /><circle cx="32" cy="32" r="3" /></svg>;
}
export function WorldMark({ category, className = "" }: { category: string; className?: string }) {
  return <svg viewBox="0 0 120 120" fill="none" stroke="currentColor" strokeWidth="1.3" className={className} aria-hidden="true">
    <circle cx="60" cy="60" r="48" opacity=".3" /><circle cx="60" cy="60" r="41" opacity=".16" />
    {category === "fantasy" ? <><path d="M27 85h66M32 85V50l10-18 10 18v35M68 85V50l10-18 10 18v35M46 85V61l14-23 14 23v24M60 23v13M54 29h12" /><path d="M55 85V71a5 5 0 0 1 10 0v14M37 51h10M73 51h10" /></> : category === "aos" ? <><path d="m65 18-27 45h20l-3 39 28-50H63Z" /><path d="M28 33 20 25M91 33l8-8M21 62H10M99 62h11M29 90l-8 9M91 90l8 9" /></> : category === "30k" ? <><path d="m60 19 8 27 27-8-17 22 17 22-27-8-8 27-8-27-27 8 17-22-17-22 27 8Z" /><circle cx="60" cy="60" r="16" /><path d="M49 60h22M60 49v22" /></> : <><path d="m60 19 8 22 22-4-12 19 12 16-22-2-8 28-8-28-22 2 12-16-12-19 22 4Z" /><circle cx="60" cy="57" r="11" /><path d="M20 57h14M86 57h14M60 8v8M60 103v9" /></>}
  </svg>;
}
export function BookCover({ category, title, author, large = false }: { category: string; title: string; author?: string; large?: boolean }) {
  const info = categoryInfo(category);
  return <div className={`book-cover ${large ? "book-cover-large" : ""}`} style={{ "--cover-color": info?.color ?? "#c3a66d" } as CSSProperties} aria-hidden="true">
    <span className="book-cover-rule" /><span className="cover-universe">{info?.english ?? "LOREATLAS"}</span>
    <WorldMark category={category} className="cover-mark" />
    <span className="cover-title">{title}</span><span className="cover-author">{author ?? "READING ARCHIVE"}</span>
    <span className="cover-edition">LOREATLAS · 书目封签</span><span className="book-cover-rule bottom" />
  </div>;
}
export function AtlasArt() {
  return <div className="atlas-art" aria-hidden="true"><svg viewBox="0 0 520 520" fill="none">
    <defs><linearGradient id="atlas-gold" x1="260" y1="20" x2="260" y2="490" gradientUnits="userSpaceOnUse"><stop stopColor="#b99d65" /><stop offset="1" stopColor="#b99d65" stopOpacity=".12" /></linearGradient><radialGradient id="atlas-glow"><stop stopColor="#8f6c32" stopOpacity=".12" /><stop offset="1" stopColor="#8f6c32" stopOpacity="0" /></radialGradient></defs>
    <circle cx="260" cy="260" r="250" fill="url(#atlas-glow)" />
    <g stroke="url(#atlas-gold)" strokeWidth=".9"><circle cx="260" cy="260" r="210" strokeDasharray="1 10" /><circle cx="260" cy="260" r="190" /><circle cx="260" cy="260" r="179" opacity=".35" /><path d="M260 20v480M20 260h480M91 91l338 338M91 429 429 91" opacity=".25" /><path d="M130 422V246c0-91 65-156 130-206 65 50 130 115 130 206v176Z" /><path d="M145 422V248c0-80 57-140 115-188 58 48 115 108 115 188v174Z" opacity=".45" /><path d="M175 422V263c0-58 38-107 85-152 47 45 85 94 85 152v159Z" /><path d="M190 422V266c0-49 30-90 70-131 40 41 70 82 70 131v156Z" opacity=".3" /><circle cx="260" cy="261" r="73" /><circle cx="260" cy="261" r="65" opacity=".4" /><path d="m260 168 23 70 69 23-69 23-23 70-23-70-69-23 69-23Z" /><path d="m260 207 13 41 41 13-41 13-13 41-13-41-41-13 41-13Z" /><circle cx="260" cy="261" r="10" /><path d="M100 422h320M120 435h280M145 448h230M260 354v68M215 365v57M305 365v57" /><path d="m88 250 10 10-10 10-10-10ZM432 250l10 10-10 10-10-10ZM250 65l10 10 10-10-10-10ZM250 455l10 10 10-10-10-10Z" /></g>
    <g fill="#b99d65"><circle cx="260" cy="261" r="3" /><circle cx="75" cy="160" r="2" /><circle cx="437" cy="181" r="2" /><circle cx="413" cy="386" r="2" /></g>
    <g fill="#9c8964" fontSize="9" fontFamily="serif" letterSpacing="4"><text x="245" y="23">N</text><text x="487" y="264">E</text><text x="247" y="510">S</text><text x="15" y="264">W</text></g>
  </svg><span className="art-caption">AN ATLAS OF STORIES</span></div>;
}
