import type { CategoryId } from "./types";

export const CATEGORIES: { id: CategoryId; name: string; english: string; roman: string; subtitle: string; color: string }[] = [
  { id: "fantasy", name: "中古战锤", english: "WARHAMMER FANTASY", roman: "I", subtitle: "旧日世界的故事", color: "#b6aa78" },
  { id: "aos", name: "西格玛时代", english: "AGE OF SIGMAR", roman: "II", subtitle: "诸界之间的传奇", color: "#91b7b4" },
  { id: "30k", name: "荷鲁斯之乱", english: "THE HORUS HERESY", roman: "III", subtitle: "30K · 追溯故事的起点", color: "#bf8c75" },
  { id: "40k", name: "战锤 40,000", english: "WARHAMMER 40,000", roman: "IV", subtitle: "遥远未来的阅读档案", color: "#a8a3bd" },
];
export function categoryInfo(id: string) { return CATEGORIES.find(c => c.id === id); }
export const KIND_LABELS: Record<string, string> = { novel: "长篇小说", novella: "中篇小说", anthology: "短篇集", omnibus: "合订本" };
export const ROLE_LABELS: Record<string, string> = { protagonist: "主要人物", major_support: "重要关联", setting: "背景关联" };
export function buildCatalogueUrl(values: { q?: string; category?: string; entity?: string; chineseOnly?: boolean; offset?: number }) {
  const p = new URLSearchParams();
  if (values.q?.trim()) p.set("q", values.q.trim());
  if (values.category) p.set("category", values.category);
  if (values.entity) p.set("entity", values.entity);
  if (values.chineseOnly) p.set("chineseOnly", "true");
  if (values.offset && values.offset > 0) p.set("offset", String(values.offset));
  return `/catalog${p.size ? `?${p.toString()}` : ""}`;
}
export function safeExternalUrl(value: string | null | undefined): string | null {
  if (!value) return null;
  try { const url = new URL(value); return url.protocol === "https:" && !url.username && !url.password ? url.href : null; } catch { return null; }
}
