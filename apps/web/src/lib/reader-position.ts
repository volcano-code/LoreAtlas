import type { TextPage } from "./local-text";
import { compareAnchors, locate, pageAnchor, type Anchor } from "./reader-anchor.ts";

export type Position = { anchor: Anchor; bookmarks: Anchor[] };
export const legacyKey = (digest: string) => "loreatlas.reader.v1." + digest;
export const positionKey = (digest: string) => "loreatlas.reader.v2." + digest;

// The raw file digest is in the key. Only bounded numeric positions go in the
// value. Do not let an unreadable record get silently replaced on the next turn.
const maxRecord = 2 * 1024 * 1024;

function decode(raw: string | null, read: (item: unknown) => Anchor | null, legacy: boolean): Position | null {
  if (!raw || raw.length > (legacy ? 128 * 1024 : maxRecord)) return null;
  try {
    const saved = JSON.parse(raw);
    if (!Array.isArray(saved?.bookmarks)) return null;
    const anchor = read(legacy ? saved.page : saved.anchor);
    if (!anchor) return null;
    const marks: Anchor[] = [];
    for (const item of saved.bookmarks) {
      const bookmark = read(item);
      if (!bookmark) return null;
      marks.push(bookmark);
    }
    marks.sort(compareAnchors);
    const bookmarks = marks.filter((mark, i) => !i || compareAnchors(marks[i - 1], mark) !== 0);
    return { anchor, bookmarks };
  } catch {
    return null;
  }
}

export function migrateV1(raw: string | null, originalPages: TextPage[]): Position | null {
  return decode(raw, n => typeof n === "number" && Number.isInteger(n) && n >= 0 && n < originalPages.length
    ? pageAnchor(originalPages, n) : null, true);
}

export function parseV2(raw: string | null, pages: TextPage[]): Position | null {
  return decode(raw, item => {
    if (!item || typeof item !== "object") return null;
    const { spineIndex, blockId, graphemeOffset } = item as Anchor;
    const anchor = { spineIndex, blockId, graphemeOffset };
    return locate(pages, anchor) === null ? null : anchor;
  }, false);
}

export function toggleAnchor({anchor, bookmarks}: Position, add = !bookmarks.some(b => !compareAnchors(b, anchor))): Position {
  const marks = bookmarks.filter(b => compareAnchors(b, anchor) !== 0);
  if (add) marks.push(anchor);
  return { anchor, bookmarks: marks.sort(compareAnchors) };
}

export function storePosition(key: string, position: Position) {
  const serialized = JSON.stringify(position);
  if (serialized.length > maxRecord) throw new RangeError("进度记录过大");
  localStorage.setItem(key, serialized);
}
