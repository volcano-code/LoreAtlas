export type TextPage = { chapter: number; paragraphs: string[] };
export type TextBook = {
  chapters: { title: string; firstPage: number }[];
  pages: TextPage[];
};

const MAX_BYTES = 5 * 1024 * 1024;
const MAX_LINES = 200_000;
const MAX_CHAPTERS = 2_000;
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

function* characters(line: string) {
  // String iteration on older browsers still preserves surrogate pairs.
  if (!segmenter || /^[\x20-\x7e\u3000-\u303f\u3400-\u9fff]+$/u.test(line)) {
    yield* line;
  } else {
    for (const { segment } of segmenter.segment(line)) yield segment;
  }
}

function paginate(text: string): TextBook {
  const chapters: TextBook["chapters"] = [];
  const pages: TextPage[] = [];
  let lines = 0;
  let used = 0;
  function newPage() {
    pages.push({ chapter: chapters.length - 1, paragraphs: [] });
    used = 0;
  }

  // Iterate rather than allocating an array for millions of possible newlines.
  for (const [line] of text.matchAll(/[^\r\n\u2028\u2029]+/gu)) {
    const title = line.trim();
    if (!title) continue;
    if (++lines > MAX_LINES) throw new Error(splitBook);
    const heading = title.length <= 100 && (chineseHeading.test(title) || englishHeading.test(title));
    if (heading || !chapters.length) {
      if (chapters.length === MAX_CHAPTERS) throw new Error(splitBook);
      chapters.push({ title: heading ? title : "", firstPage: pages.length });
      newPage();
      if (heading) continue;
    }
    if (used >= PAGE_TARGET || pages.at(-1)!.paragraphs.length >= PAGE_LINES) newPage();

    // Save a natural break near the end. Slice the original line so no spaces,
    // punctuation or combining marks disappear when a paragraph spans pages.
    let start = 0, end = 0, breakAt = 0, breakCount = 0, spaces = 0;
    for (const character of characters(line)) {
      // A combining-mark sequence may form a single, arbitrarily large grapheme.
      if (character.length > 64) throw new Error("文件中有过长的组合字符，请检查文本后重试。");
      spaces = /^\s$/u.test(character) ? spaces + 1 : 0;
      if (spaces >= PAGE_TARGET) throw new Error("文件中有过长的连续空白，请整理段落后重试。");
      if (used === PAGE_LIMIT) {
        const cut = breakAt || end;
        const carry = breakAt ? used - breakCount : 0;
        pages.at(-1)!.paragraphs.push(line.slice(start, cut));
        newPage();
        start = cut;
        used = carry;
        breakAt = 0;
      }
      end += character.length;
      used++;
      if (used >= PAGE_TARGET && /[\s。！？；，.!?;,]/u.test(character)) {
        breakAt = end;
        breakCount = used;
      }
    }
    pages.at(-1)!.paragraphs.push(line.slice(start));
  }
  if (!chapters.length) throw new Error("文件中没有可阅读的文字，请选择其他 TXT 文件。");
  if (!chapters[0].title) chapters[0].title = chapters.length === 1 ? "正文" : "前言";
  return { chapters, pages };
}

async function fingerprint(bytes: ArrayBuffer): Promise<string | null> {
  try {
    if (!globalThis.crypto?.subtle) return null;
    const hash = await globalThis.crypto.subtle.digest("SHA-256", bytes);
    return Array.from(new Uint8Array(hash), value => value.toString(16).padStart(2, "0")).join("");
  } catch {
    // A restricted context can still read the book without a stable identifier.
    return null;
  }
}

export async function readLocalText(file: File, identify = true): Promise<TextBook & { fingerprint: string | null }> {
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
  if (/[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f-\u009f]/u.test(text)) {
    throw new Error("文件含有非文本数据，请选择 UTF-8 纯文本文件。");
  }
  const book = paginate(text);
  return { ...book, fingerprint: identify ? await fingerprint(bytes) : null };
}
