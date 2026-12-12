import { characters } from "./local-text.ts";
import { SaxesParser } from "saxes";
import { EpubError, MiB, openArchive, resolve, type Archive, type Reference } from "./epub-archive.ts";
import type { EpubDocument, EpubPosition } from "./epub-reader.ts";
import { readImages, type ImageRef } from "./epub-images.ts";

// SAX produces text and metadata only. It never constructs live HTML, loads
// external resources or resolves DTDs. Reject internal entity declarations.
function scan(source: string, visitor: {
  open(name: string, attributes: Record<string, string>): void;
  close?(name: string): void;
  text?(value: string): void;
}) {
  const parser = new SaxesParser({ xmlns: false });
  Object.assign(parser.ENTITIES, {
    nbsp: " ", mdash: "—", ndash: "–", hellip: "…", ldquo: "“", rdquo: "”", lsquo: "‘", rsquo: "’", copy: "©",
  });
  const local = (name: string) => name.slice(name.lastIndexOf(":") + 1).toLowerCase();
  let depth = 0, nodes = 0, attributes = 0;
  parser.on("opentagstart", () => { attributes = 0; });
  parser.on("attribute", () => { if (++attributes > 128) throw new EpubError("EPUB 标签属性过多。"); });
  parser.on("doctype", value => { if (value.includes("[")) throw new EpubError(); });
  parser.on("opentag", ({ name, attributes }) => {
    if (++depth > 128 || ++nodes > 250_000) throw new EpubError("EPUB 文档结构过于复杂，请分卷后再打开。");
    visitor.open(local(name), attributes);
  });
  parser.on("closetag", ({ name }) => {
    visitor.close?.(local(name));
    depth--;
  });
  if (visitor.text) {
    parser.on("text", visitor.text);
    parser.on("cdata", visitor.text);
  }
  parser.write(source).close();
}

const clean = (value: string) => value.replace(/\s+/gu, " ").trim();
const fixed = "暂不支持固定版式 EPUB，请选择可重排的版本。";
const tooLong = "EPUB 正文、章节或标记过多，请分卷后再打开。";
type Item = { path: string, type: string };

async function readPackage(archive: Archive) {
  let opf = "";
  scan(await archive.xml("META-INF/container.xml"), {
    open(name, a) {
      if (!opf && name === "rootfile") opf = resolve("", a["full-path"])?.path ?? "";
    },
  });
  const items = new Map<string, Item>();
  const spine: string[] = [];
  const pictures = new Map<string, string>();
  let nav = "", ncx = "", toc = "", layout = false, valid = false;
  scan(await archive.xml(opf), {
    open(name, a) {
      if (name === "package") valid = /^[23](\.|$)/.test(a.version);
      if (name === "meta") layout = a.property === "rendition:layout";
      if (name === "spine") toc = a.toc;
      if (name === "itemref") {
        if (a.properties?.includes("rendition:layout-pre-paginated")) throw new EpubError(fixed);
        if (spine.length >= 2000) throw new EpubError(tooLong);
        spine.push(a.idref);
      }
      if (name !== "item") return;
      const path = resolve(opf, a.href)?.path;
      if (!path) return;
      const type = a["media-type"];
      if (!a.id || items.has(a.id) || items.size >= 4096) throw new EpubError();
      items.set(a.id, { path, type });
      if (a.properties?.split(/\s+/).includes("nav")) nav = path;
      if (type === "application/x-dtbncx+xml") ncx = path;
      if (type === "image/png" || type === "image/jpeg") pictures.set(path, type);
    },
    text(value) { if (layout && value.trim() === "pre-paginated") throw new EpubError(fixed); },
    close(name) { if (name === "meta") layout = false; },
  });
  if (!valid || !spine.length) throw new EpubError();
  const paths = spine.map(id => {
    const item = items.get(id);
    if (!item || !["application/xhtml+xml", "text/html"].includes(item.type)) throw new EpubError();
    return item.path;
  });
  return { paths, pictures, nav, ncx: items.get(toc)?.path ?? ncx };
}

type Heading = { title: string, ref?: Reference };

function navigation(path: string, source: string, ncx: boolean) {
  const entries: Heading[] = [], stack: Heading[] = [];
  let inToc = false, capture = false;
  scan(source, {
    open(name, a) {
      if (name === "nav") inToc = (a["epub:type"] ?? a.type ?? "toc").split(/\s+/).includes("toc");
      if ((ncx && name === "navpoint") || (!ncx && inToc && name === "a")) {
        if (entries.length >= 10_000) throw new EpubError(tooLong);
        const item = { title: "", ref: ncx ? undefined : resolve(path, a.href) };
        entries.push(item);
        stack.push(item);
        capture = !ncx;
      }
      if (ncx && name === "content" && stack.length) stack.at(-1)!.ref = resolve(path, a.src);
      if (ncx && name === "navlabel") capture = true;
    },
    text(value) {
      const item = stack.at(-1);
      if (item && capture) item.title = (item.title + value).slice(0, 300);
    },
    close(name) {
      if (name === "nav") inToc = false;
      if ((ncx && name === "navpoint") || (!ncx && name === "a")) stack.pop();
      if (name === "a" || name === "navlabel") capture = false;
    },
  });
  for (const item of entries) item.title = clean(item.title);
  return entries.filter(item => item.ref && item.title);
}

const block = /^(?:p|div|section|article|header|footer|aside|blockquote|pre|li|dt|dd|figure|figcaption|tr|hr|br|h[1-6])$/;
const ignore = /^(?:script|style|iframe|object|embed|svg|math|template|noscript|audio|video|canvas|form)$/;
type Link = EpubPosition & { label: string, ref: Reference };

type Marker = { at: number, position: EpubPosition };

// SAX markers arrive in UTF-16 order. Segment each complete paragraph once,
// including graphemes split across inline elements. A trailing empty anchor
// belongs to the last visible character, never the exclusive end offset.
function setOffsets(line: string, markers: Marker[]) {
  let next = 0, end = 0, offset = 0;
  if (!markers.length) return;
  for (const character of characters(line)) {
    end += character.length;
    if (character !== " ") {
      while (next < markers.length && markers[next].at < end) {
        if (offset) markers[next].position.graphemeOffset = offset;
        next++;
      }
      if (next === markers.length) return;
    }
    offset++;
  }
  if (offset > 1) {
    for (; next < markers.length; next++) markers[next].position.graphemeOffset = offset - 1;
  }
}

function readChapter(path: string, source: string, title: string, chapter: number) {
  const paragraphs: string[] = [], ids = new Map<string, EpubPosition>();
  const links: Link[] = [], images: ImageRef[] = [];
  let text = "", head = "", heading = "", hidden = 0, body = false, inTitle = false, inHeading = false;
  let link: Link | undefined;
  let markers: Marker[] = [], space = false;
  const append = (value: string) => {
    // Normalize across adjacent SAX events without trimming the space before
    // an inline link. Captured indices already match the eventual paragraph.
    const normalized = value.replace(/\s+/gu, " ");
    const part = !text || space ? normalized.trimStart() : normalized;
    if (!part) return;
    text += part;
    space = part.endsWith(" ");
  };
  const mark = (position: EpubPosition) => {
    if (text.length) markers.push({ at: text.length, position });
  };
  const flush = () => {
    const line = text.trimEnd(), pending = markers;
    markers = [];
    text = "";
    space = false;
    if (!line) return;
    if (!heading && inHeading) {
      heading = line.slice(0, 300);
      if (!paragraphs.length && line === (title || heading)) return;
    }
    setOffsets(line, pending);
    paragraphs.push(line);
    if (paragraphs.length > 200_000) throw new EpubError(tooLong);
  };
  scan(source, {
    open(name, a) {
      if (hidden || ignore.test(name) || "hidden" in a || a["aria-hidden"] === "true") {
        hidden++;
        return;
      }
      if (name === "title") inTitle = true;
      if (name === "body") body = true;
      if (!body) return;
      if (block.test(name) || name === "img") flush();
      if (name === "td" || name === "th") append(" ");
      if (/^h[1-6]$/.test(name)) inHeading = true;
      const id = a.id || a["xml:id"] || (name === "a" && a.name);
      if (id && !ids.has(id)) {
        const position = { chapter, paragraph: paragraphs.length };
        ids.set(id, position);
        mark(position);
      }
      if (name === "a") {
        const ref = resolve(path, a.href);
        if (ref) {
          link = { chapter, paragraph: paragraphs.length, label: "", ref };
          mark(link);
        }
      }
      if (name === "img") {
        const ref = resolve(path, a.src);
        const alt = clean(a.alt || "").slice(0, 300) || "插图";
        if (ref) images.push({ chapter, paragraph: paragraphs.length, alt, path: ref.path });
        paragraphs.push(alt);
      }
      if (ids.size + images.length + links.length > 50_000) throw new EpubError(tooLong);
    },
    text(value) {
      if (hidden) return;
      if (inTitle) head = (head + value).slice(0, 300);
      if (!body) return;
      append(value);
      if (link) link.label = (link.label + value).slice(0, 160);
    },
    close(name) {
      if (hidden) { hidden--; return; }
      if (name === "title") inTitle = false;
      if (name === "a" && link) {
        link.label = clean(link.label);
        if (link.label) links.push(link);
        link = undefined;
      }
      if (block.test(name) || name === "body") flush();
      if (/^h[1-6]$/.test(name)) inHeading = false;
      if (name === "body") body = false;
    },
  });
  return { title: title || heading || clean(head) || `第 ${chapter + 1} 章`, paragraphs, ids, images, links, heading };
}

async function collect(archive: Archive) {
  const { paths, pictures, nav, ncx } = await readPackage(archive);
  const entries = nav || ncx ? navigation(nav || ncx, await archive.xml(nav || ncx), !nav) : [];
  const titles = new Map<string, string>();
  for (const { ref, title } of entries) {
    if (ref && (!titles.has(ref.path) || !ref.id)) titles.set(ref.path, title);
  }

  const doc: EpubDocument = { chapters: [], links: [], toc: [], images: [] };
  const anchors = new Map<string, { chapter: number, ids: Map<string, EpubPosition> }>();
  const pending: Link[] = [], images: ImageRef[] = [];
  let units = 0, lines = 0, markers = 0;
  for (const path of paths) {
    const chapter = doc.chapters.length;
    const part = readChapter(path, await archive.xml(path), titles.get(path) || "", chapter);
    const { title, paragraphs, ids } = part;
    if (!paragraphs.length && !part.heading) continue;
    units += paragraphs.reduce((sum, p) => sum + p.length, title.length);
    lines += paragraphs.length;
    markers += ids.size + part.images.length + part.links.length;
    if (units > 5 * MiB || lines > 200_000 || markers > 100_000) throw new EpubError(tooLong);
    doc.chapters.push({ title, paragraphs });
    if (!anchors.has(path)) anchors.set(path, { chapter, ids });
    for (const link of part.links) pending.push(link);
    for (const image of part.images) images.push(image);
  }
  if (!doc.chapters.length) throw new EpubError("EPUB 中没有可阅读的正文。");
  function locate(ref?: Reference) {
    if (!ref) return;
    const file = anchors.get(ref.path);
    if (!file) return;
    if (!ref.id) return { chapter: file.chapter, paragraph: 0 };
    const position = file.ids.get(ref.id);
    if (!position) return;
    const last = Math.max(0, doc.chapters[file.chapter].paragraphs.length - 1);
    return position.paragraph > last ? { chapter: file.chapter, paragraph: last } : position;
  }
  for (const { ref, title } of entries) {
    const position = locate(ref);
    if (position) doc.toc.push({ title, ...position });
  }
  for (const { ref, ...link } of pending) {
    const target = locate(ref);
    if (target) doc.links.push({ ...link, target });
  }
  doc.images = await readImages(archive, pictures, images);
  return doc;
}

export async function readEpub(file: File, signal?: AbortSignal): Promise<EpubDocument> {
  try {
    signal?.throwIfAborted();
    const book = await collect(await openArchive(file, signal));
    signal?.throwIfAborted();
    return book;
  } catch (error) {
    signal?.throwIfAborted();
    // Decoder, SAX and browser errors may include file paths or source text.
    throw error instanceof EpubError ? error : new EpubError();
  }
}
