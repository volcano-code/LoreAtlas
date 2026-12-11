import type { CategoryId, Work } from "./types";
export type ReadingStatus = "want" | "reading" | "read";
export type ShelfEntry = Pick<Work, "id" | "title" | "chineseTitle" | "chineseTitleStatus" | "category" | "author"> & { status: ReadingStatus; addedAt: string };
export const SHELF_KEY = "loreatlas.shelf.v1";
const categories = new Set<CategoryId>(["fantasy", "aos", "30k", "40k"]);
export function parseShelf(raw: string | null): ShelfEntry[] {
  if (!raw) return [];
  try {
    const value: unknown = JSON.parse(raw);
    if (!Array.isArray(value)) return [];
    const seen = new Set<string>();
    return value.filter((item): item is ShelfEntry => {
      if (!item || typeof item !== "object") return false;
      const v = item as Record<string, unknown>;
      if (typeof v.id !== "string" || !/^[a-z0-9][a-z0-9-]{0,119}$/.test(v.id) || seen.has(v.id)) return false;
      if (typeof v.title !== "string" || typeof v.author !== "string" || typeof v.addedAt !== "string" || Number.isNaN(Date.parse(v.addedAt))) return false;
      if (!(v.chineseTitle === null || typeof v.chineseTitle === "string")) return false;
      if (!["official", "working", "none"].includes(String(v.chineseTitleStatus))) return false;
      if (!categories.has(v.category as CategoryId) || !["want", "reading", "read"].includes(String(v.status))) return false;
      seen.add(v.id); return true;
    }).slice(0, 500);
  } catch { return []; }
}
export function toShelfEntry(work: Work, status: ReadingStatus = "want"): ShelfEntry {
  return { id: work.id, title: work.title, chineseTitle: work.chineseTitle, chineseTitleStatus: work.chineseTitleStatus, category: work.category, author: work.author, status, addedAt: new Date().toISOString() };
}
