import type { TextPage } from "./local-text";

// The caller scopes these zero-based coordinates to a single document revision.
export type Anchor = { spineIndex: number; blockId: number; graphemeOffset: number };

export function compareAnchors(a: Anchor, b: Anchor): number {
  return a.spineIndex - b.spineIndex || a.blockId - b.blockId || a.graphemeOffset - b.graphemeOffset;
}

export function pageAnchor(pages: TextPage[], page: number): Anchor {
  if (!Number.isInteger(page) || page < 0 || page >= pages.length) throw new RangeError("页码超出范围。");
  const current = pages[page];
  // Heading-only chapters have one virtual position and no body fragment.
  return current.anchors[0] ?? { spineIndex: current.chapter, blockId: 0, graphemeOffset: 0 };
}

export function locate(pages: TextPage[], anchor: Anchor): number | null {
  if (!anchor || typeof anchor !== "object" || Array.isArray(anchor)) return null;
  const { spineIndex, blockId, graphemeOffset } = anchor;
  if (![spineIndex, blockId, graphemeOffset].every(n => Number.isSafeInteger(n) && n >= 0)) return null;

  // Find the last page starting at or before this position, then verify the
  // actual fragment. A bogus offset must never fall back to an adjacent block.
  let low = 0, high = pages.length;
  while (low < high) {
    const mid = Math.floor((low + high) / 2);
    if (compareAnchors(pageAnchor(pages, mid), anchor) <= 0) low = mid + 1;
    else high = mid;
  }
  const index = low - 1;
  const page = pages[index];
  if (!page || page.chapter !== spineIndex) return null;
  if (!page.anchors.length) return blockId === 0 && graphemeOffset === 0 ? index : null;
  const i = page.anchors.findIndex(start => start.blockId === blockId);
  if (i < 0 || graphemeOffset < page.anchors[i].graphemeOffset || graphemeOffset >= page.endOffsets[i]) return null;
  return index;
}
