import type { PageViewport, PDFPageProxy } from "pdfjs-dist";
import type { TextContent, TextItem } from "pdfjs-dist/types/src/display/api";

// Normalized to the displayed page, origin at the top left. The same boxes work
// at any zoom and device pixel ratio. Each block is one line in reading order.
export type PdfBox = { x: number, y: number, width: number, height: number };
export type PdfPage = {
  blocks: string[];
  boxes: PdfBox[];
  needsOcr: boolean;
  confidence: "high" | "low" | "none";
};
type Run = PdfBox & { text: string };

export function selectPdfBlocks(boxes: PdfBox[], area: PdfBox) {
  const selected: number[] = [];
  boxes.forEach(({ x, y, width, height }, index) => {
    if (x <= area.x + area.width && x + width >= area.x && y <= area.y + area.height && y + height >= area.y) {
      selected.push(index);
    }
  });
  return selected;
}

// Map the text baseline, advance vector and font ascent into viewport space,
// bounding all four corners for a rotated page. Off-page runs are not searchable.
function geometry(view: PageViewport, item: TextItem, ascent: number) {
  const [a, b, , , x, y] = item.transform;
  const [left, base] = view.convertToViewportPoint(x, y);
  const [right, bottom] = view.convertToViewportPoint(x + a, y + b);
  const angle = Math.atan2(bottom - base, right - left);
  const c = Math.cos(angle), s = Math.sin(angle);
  const h = item.height * view.userUnit, w = item.width * view.userUnit;
  const l = left + s * h * ascent, t = base - c * h * ascent;
  const x1 = Math.max(0, l + Math.min(0, c*w) + Math.min(0, -s*h));
  const x2 = Math.min(view.width, l + Math.max(0, c*w) + Math.max(0, -s*h));
  const y1 = Math.max(0, t + Math.min(0, s*w) + Math.min(0, c*h));
  const y2 = Math.min(view.height, t + Math.max(0, s*w) + Math.max(0, c*h));
  if (!(x2 > x1 && y2 > y1)) return null;
  return { x: x1, y: y1, width: x2-x1, height: y2-y1, angle };
}

function order(runs: Run[], view: PageViewport, uncertain: boolean): PdfPage {
  const rows: Run[][] = [];
  for (const run of runs.sort((a, b) => a.y - b.y)) {
    const row = rows.at(-1);
    if (row && run.y - row[0].y < Math.min(run.height, row[0].height) * .4) row.push(run);
    else rows.push([run]);
  }
  const lines: Run[] = [];
  for (const row of rows) {
    let line: Run | undefined;
    for (const run of row.sort((a, b) => a.x - b.x)) {
      const gap = line ? run.x - line.x - line.width : 0;
      if (!line || gap > Math.max(1.5 * run.height, .025 * view.width)) {
        if (line) uncertain = true;
        line = run;
        lines.push(line);
      } else {
        if (gap < -run.height * .5) uncertain = true;
        line.text += (gap > run.height * .12 ? " " : "") + run.text;
        line.width = Math.max(line.width, run.x + run.width - line.x);
        line.height = Math.max(line.height, run.y + run.height - line.y);
      }
    }
  }
  // Keep isolated running heads and folios in their original bands. They
  // often have a gutter of their own and must not interrupt either column.
  let start = 0, end = lines.length;
  for (let i = 1; i < lines.length; i++) {
    const prev = lines[i - 1], next = lines[i];
    const gap = next.y - prev.y - prev.height;
    if (gap <= 2 * Math.min(prev.height, next.height)) continue;
    if (prev.y + prev.height <= .10 * view.height) start = i;
    if (next.y >= .90 * view.height) { end = i; break; }
  }
  // A central gutter suggests columns, even when baselines do not align.
  // Flag inferred order and keep every block paired with its original box.
  const body = lines.slice(start, end);
  const left = body.filter(run => run.x + run.width <= view.width * .5);
  const right = body.filter(run => run.x >= view.width * .5);
  if (left.length && right.length) {
    uncertain = true;
    if (left.length + right.length === body.length) lines.splice(start, body.length, ...left, ...right);
  }
  return {
    blocks: lines.map(run => run.text),
    boxes: lines.map(run => ({
      x: run.x / view.width, y: run.y / view.height, width: run.width / view.width, height: run.height / view.height,
    })),
    needsOcr: lines.length === 0,
    confidence: !lines.length ? "none" : uncertain ? "low" : "high",
  };
}

export async function extract(page: PDFPageProxy, view: PageViewport, signal: AbortSignal): Promise<PdfPage> {
  const reader = page.streamTextContent().getReader();
  const cancel = () => { void reader.cancel().catch(() => {}); };
  signal.addEventListener("abort", cancel, { once: true });
  const runs: Run[] = [], ascents = new Map<string, number>();
  let uncertain = false, items = 0, units = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      signal.throwIfAborted();
      if (done) break;
      const chunk = value as TextContent;
      for (const [key, style] of Object.entries(chunk.styles)) ascents.set(key, style.ascent);
      for (const item of chunk.items) {
        if (!("str" in item)) continue;
        units += item.str.length;
        if (++items > 20_000 || units > 500_000) throw new Error("text limit");
        const text = item.str.trim();
        if (!text) continue;
        const bounds = geometry(view, item, ascents.get(item.fontName) || .8);
        if (!bounds) { uncertain = true; continue; }
        if (Math.abs(bounds.angle) > .05 || item.dir !== "ltr" || text.includes("\uFFFD")) uncertain = true;
        runs.push({ ...bounds, text });
      }
    }
    return order(runs, view, uncertain);
  } finally {
    signal.removeEventListener("abort", cancel);
    cancel();
  }
}
