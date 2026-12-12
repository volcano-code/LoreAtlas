import type { Anchor } from "./reader-anchor";

export type TextPage = {
  chapter: number;
  paragraphs: string[];
  // Parallel to paragraphs. Offsets are in the source block, end exclusive.
  anchors: Anchor[];
  endOffsets: number[];
};
type SourceChapter = { title: string; paragraphs: string[] };
export type TextBook = {
  readonly blocks: readonly (readonly string[])[];
  readonly chapters: readonly { readonly title: string; readonly firstPage: number }[];
  pages: TextPage[];
};

const MAX_BYTES = 5 * 1024 * 1024;
const MAX_LINES = 200_000;
const MAX_CHAPTERS = 2_000;
// Fixed v1 layout for interpreting previously saved page numbers.
const PAGE_TARGET = 900;
const PAGE_LIMIT = 1_200;
const PAGE_LINES = 60;
const splitBook = "文件超过 20 万行或 2000 章，请分卷后再打开。";

// Only short, standalone lines can become headings. Keep prose and markup as text.
const chineseHeading = /^(?:第\s*[零〇一二三四五六七八九十百千万两壹贰叁肆伍陆柒捌玖拾佰仟0-9０-９]{1,16}\s*[章回卷部篇节](?:[^\s，。！？；]{1,24})?|序章|序言|前言|楔子|引子|序幕|尾声|终章|后记|番外)(?:[\s:：—·-].*)?$/u;
const englishHeading = /^(?:prologue|epilogue|preface|foreword|afterword|introduction|(?:chapter|book|part)\s+(?:\d+|[ivxlcdm]+|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty))(?:[\s.:：—–-].*)?$/iu;

const segmenter = typeof Intl.Segmenter === "function"
  ? new Intl.Segmenter("zh", { granularity: "grapheme" })
  : null;

export function* characters(line: string) {
  // String iteration on older browsers still preserves surrogate pairs.
  if (!segmenter || /^[\x20-\x7e\u3000-\u3029\u3030-\u303f\u3400-\u9fff]+$/u.test(line)) {
    yield* line;
  } else {
    for (const { segment } of segmenter.segment(line)) yield segment;
  }
}

const binary = /[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f-\u009f]/u;
const noText = "文件中没有可阅读的文字，请选择其他文件。";

function parseText(text: string): SourceChapter[] {
  const chapters: SourceChapter[] = [];
  let lines = 0;
  // Iterate rather than allocating an array for millions of possible newlines.
  for (const [line] of text.matchAll(/[^\r\n\u2028\u2029]+/gu)) {
    const title = line.trim();
    if (!title) continue;
    if (++lines > MAX_LINES) throw new Error(splitBook);
    const heading = title.length <= 100 && (chineseHeading.test(title) || englishHeading.test(title));
    if (heading || !chapters.length) {
      if (chapters.length === MAX_CHAPTERS) throw new Error(splitBook);
      chapters.push({ title: heading ? title : "", paragraphs: [] });
      if (heading) continue;
    }
    chapters.at(-1)!.paragraphs.push(line);
  }
  if (!chapters.length) throw new Error(noText);
  if (!chapters[0].title) chapters[0].title = chapters.length === 1 ? "正文" : "前言";
  return chapters;
}

function paginate(blocks: TextBook["blocks"], target: number, limit: number): TextPage[] {
  if (!Number.isSafeInteger(target) || !Number.isSafeInteger(limit) || target < 1 || limit < target) {
    throw new RangeError("分页参数无效。");
  }
  const pages: TextPage[] = [];
  for (const [spineIndex, lines] of blocks.entries()) {
    let used = 0;
    function newPage(): TextPage {
      const page = { chapter: spineIndex, paragraphs: [], anchors: [], endOffsets: [] };
      pages.push(page);
      used = 0;
      return page;
    }
    let page = newPage();
    for (const [blockId, line] of lines.entries()) {
      if (used >= target || page.paragraphs.length >= PAGE_LINES) page = newPage();
      // UTF-16 positions slice the original string. Grapheme positions survive
      // reflow, including a cut moved back to punctuation on the previous page.
      let start = 0, end = 0, breakAt = 0, breakCount = 0, spaces = 0;
      let graphemeOffset = 0, count = 0;
      function append(cut: number, offset: number) {
        page.paragraphs.push(line.slice(start, cut));
        page.anchors.push({ spineIndex, blockId, graphemeOffset });
        page.endOffsets.push(offset);
        start = cut;
        graphemeOffset = offset;
      }
      for (const character of characters(line)) {
        if (character.length > 64) throw new Error("文件中有过长的组合字符，请检查文本后重试。");
        spaces = /^\s$/u.test(character) ? spaces + 1 : 0;
        if (spaces >= PAGE_TARGET) throw new Error("文件中有过长的连续空白，请整理段落后重试。");
        if (used === limit) {
          const carry = breakAt ? used - breakCount : 0;
          append(breakAt || end, count - carry);
          page = newPage();
          used = carry;
          breakAt = 0;
        }
        end += character.length;
        count++;
        used++;
        if (used >= target && /[\s。！？；，.!?;,]/u.test(character)) {
          breakAt = end;
          breakCount = used;
        }
      }
      append(end, count);
    }
  }
  return pages;
}

function buildBook(source: SourceChapter[]): TextBook {
  const blocks = Object.freeze(source.map(chapter => Object.freeze(chapter.paragraphs)));
  const pages = paginate(blocks, PAGE_TARGET, PAGE_LIMIT);
  let firstPage = 0;
  const chapters = source.map(({ title }, index) => {
    while (pages[firstPage].chapter !== index) firstPage++;
    return Object.freeze({ title, firstPage });
  });
  return { chapters: Object.freeze(chapters), blocks, pages };
}

export function repaginate(book: TextBook, target: number, limit: number): TextPage[] {
  return paginate(book.blocks, target, limit);
}

// Structured documents supply their own chapter boundaries. Never interpret a
// line of their prose as a TXT heading, or change its block ID on reflow.
export function fromChapters(chapters: SourceChapter[]): TextBook {
  if (chapters.length > MAX_CHAPTERS) throw new Error(splitBook);
  let units = 0, lines = 0;
  function normalize(value: string) {
    units += value.length;
    if (units > 5 * 1024 * 1024) throw new Error("正文过长，请分卷后再打开。");
    if (binary.test(value)) throw new Error("文件含有非文本数据，请选择其他文件。");
    return value.replace(/[\r\n\u2028\u2029]+/gu, " ");
  }
  const source = chapters.map(({ title, paragraphs }) => {
    lines += paragraphs.length;
    if (lines > MAX_LINES) throw new Error(splitBook);
    return { title: normalize(title).trim(), paragraphs: paragraphs.map(normalize).filter(line => line.trim()) };
  });
  if (!source.some(chapter => chapter.title || chapter.paragraphs.length)) throw new Error(noText);
  return buildBook(source);
}

export async function fingerprint(bytes: ArrayBuffer): Promise<string | null> {
  try {
    if (!globalThis.crypto?.subtle) return null;
    const hash = await globalThis.crypto.subtle.digest("SHA-256", bytes);
    return Array.from(new Uint8Array(hash), value => value.toString(16).padStart(2, "0")).join("");
  } catch {
    // A restricted context can still read the book without a stable identifier.
    return null;
  }
}

export async function readLocalText(file: File, identify = true): Promise<TextBook & { fingerprint: string | null; legacySafe: boolean }> {
  if (!/\.txt$/i.test(file.name)) throw new Error("请选择扩展名为 .txt 的纯文本文件。");
  if (file.size > MAX_BYTES) throw new Error("文件超过 5 MiB，请分卷后再打开。");
  let bytes: ArrayBuffer;
  try {
    bytes = await file.arrayBuffer();
  } catch {
    throw new Error("无法读取此文件，请重新选择。");
  }
  let text: string;
  try {
    text = new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  } catch {
    throw new Error("无法识别文字编码，请将文件另存为 UTF-8 后再打开。");
  }
  if (binary.test(text)) {
    throw new Error("文件含有非文本数据，请选择 UTF-8 纯文本文件。");
  }
  const book = buildBook(parseText(text));
  // v1 incorrectly counted CJK combining tone marks as separate characters.
  // Avoid guessing their original page boundary during migration.
  return { ...book, fingerprint: identify ? await fingerprint(bytes) : null,
    legacySafe: !/[\u302a-\u302f]/u.test(text) };
}
