// EPUB only needs single-disk ZIP32 with stored/deflated UTF-8 entries. No
// files are extracted to disk. Decompress only referenced resources, on demand.
export const MiB = 1024 * 1024;
const maxTotal = 120 * MiB;
const utf8 = new TextDecoder("utf-8", { fatal: true });

export class EpubError extends Error {
  constructor(message = "EPUB 文件损坏或格式不受支持，请选择可重排的 EPUB 2/3 文件。") {
    super(message);
  }
}
const encrypted = "不支持加密或受保护的 EPUB，请选择未加密的版本。";
const unsafe = "EPUB 内有重复或不安全的路径，请检查文件。";
const tooLarge = "EPUB 解压后超过 120 MiB，请分卷后再打开。";

function unsafePath(name: string) {
  return !name || name.startsWith("/") || /[:\\\x00-\x1f\x7f]/.test(name);
}

function checkName(name: string) {
  // ZIP entry names are literal. Also reject encoded traversal aliases.
  const unescaped = name.replace(/%2e/ig, ".").replace(/%2f/ig, "/").replace(/%5c/ig, "\\");
  if (unsafePath(unescaped) || unescaped.replace(/\/$/, "").split("/").some(p => !p || p === ".." || p === ".")) {
    throw new EpubError(unsafe);
  }
}

export type Reference = { path: string, id: string };

// Document references may use "../" within the book. Never turn them into
// navigable URLs or pass resource identifiers to a browser loader.
export function resolve(base: string, href = ""): Reference | undefined {
  const raw = href.trim();
  if (!raw || /^(?:[a-z][\w+.-]*:|\/\/)/i.test(raw)) return;
  if (raw.length > 2048) throw new EpubError(unsafe);
  const [file, fragment = ""] = raw.split("#", 2);
  const path = decodeURIComponent(file.split("?", 1)[0]);
  const id = decodeURIComponent(fragment);
  if (!path) return { path: base, id };
  if (unsafePath(path)) throw new EpubError(unsafe);
  const parts = base.split("/").slice(0, -1);
  for (const part of path.split("/")) {
    if (part === "..") {
      if (!parts.pop()) throw new EpubError(unsafe);
    } else if (part !== "." && part) parts.push(part);
  }
  return { path: parts.join("/"), id };
}

const crcTable = Uint32Array.from({ length: 256 }, (_, i) => {
  for (let bit = 0; bit < 8; bit++) i = (i >>> 1) ^ (i & 1 ? 0xedb88320 : 0);
  return i;
});

type Bytes = Uint8Array<ArrayBuffer>;
type Entry = { data: Bytes, size: number, crc: number, method: number };

async function inflate(data: Bytes, size: number, signal?: AbortSignal) {
  // Feed small chunks to bound intermediate output even with a forged size.
  let offset = 0;
  const source = new ReadableStream<Bytes>({
    pull(controller) {
      if (offset >= data.length) return controller.close();
      controller.enqueue(data.subarray(offset, offset + 4096));
      offset += 4096;
    },
  });
  const stream = source.pipeThrough(new DecompressionStream("deflate-raw")).getReader();
  const out = new Uint8Array(size);
  let written = 0;
  try {
    for (;;) {
      signal?.throwIfAborted();
      const { done, value } = await stream.read();
      if (done) break;
      if (written + value.length > size) throw new EpubError("EPUB 解压数据超过声明大小。");
      out.set(value, written);
      written += value.length;
    }
    if (written !== size) throw new EpubError();
    return out;
  } finally {
    await stream.cancel().catch(() => {});
  }
}

export async function openArchive(file: File, signal?: AbortSignal) {
  const buffer = await file.arrayBuffer();
  signal?.throwIfAborted();
  const view = new DataView(buffer);
  const u16 = (i: number) => view.getUint16(i, true);
  const u32 = (i: number) => view.getUint32(i, true);
  const nameAt = (i: number, n: number) => utf8.decode(new Uint8Array(buffer, i, n));
  // The final record may be followed by a ZIP comment of at most 65535 bytes.
  let end = buffer.byteLength - 22;
  const low = Math.max(0, end - 65535);
  while (end >= low && (u32(end) !== 0x06054b50 || end + 22 + u16(end + 20) !== buffer.byteLength)) end--;
  if (end < low || u32(end + 4) || u16(end + 8) !== u16(end + 10)) throw new EpubError();
  const count = u16(end + 10), start = u32(end + 16);
  if (count > 4096) throw new EpubError("EPUB 条目超过 4096 个，请分卷后再打开。");
  if (start + u32(end + 12) !== end) throw new EpubError();

  const entries = new Map<string, Entry>();
  const ranges: { begin: number, end: number }[] = [];
  let cursor = start, total = 0;
  for (let n = 0; n < count; n++) {
    if (u32(cursor) !== 0x02014b50 || u16(cursor + 34)) throw new EpubError();
    const local = u32(cursor + 42), nameLength = u16(cursor + 28);
    const flags = u16(cursor + 8), method = u16(cursor + 10);
    const crc = u32(cursor + 16), size = u32(cursor + 24), compressed = u32(cursor + 20);
    if ((flags | u16(local + 6)) & 0x2041) throw new EpubError(encrypted);
    if ((total += size) > maxTotal) throw new EpubError(tooLarge);
    if (nameLength > 1024) throw new EpubError(unsafe);
    const name = nameAt(cursor + 46, nameLength);
    checkName(name);
    if (name.toLowerCase() === "meta-inf/encryption.xml") throw new EpubError(encrypted);
    if (entries.has(name) || nameLength !== u16(local + 26) || nameAt(local + 30, nameLength) !== name) {
      throw new EpubError(unsafe);
    }
    const at = local + 30 + nameLength + u16(local + 28);
    if (u32(local) !== 0x04034b50 || flags !== u16(local + 6) || method !== u16(local + 8)
        || (method !== 0 && method !== 8) || (method === 0 && size !== compressed) || at + compressed > start
        || (!(flags & 8) && (crc !== u32(local + 14) || compressed !== u32(local + 18) || size !== u32(local + 22)))) {
      throw new EpubError();
    }
    ranges.push({ begin: local, end: at + compressed });
    entries.set(name, { size, crc, method, data: new Uint8Array(buffer, at, compressed) });
    cursor += 46 + nameLength + u16(cursor + 30) + u16(cursor + 32);
  }
  if (cursor !== end) throw new EpubError();

  ranges.sort((a, b) => a.begin - b.begin);
  if (ranges.some((range, i) => i > 0 && range.begin < ranges[i - 1].end)) throw new EpubError();

  let readTotal = 0, packedTotal = 0;
  async function read(path: string, limit: number) {
    signal?.throwIfAborted();
    const entry = entries.get(path);
    if (!entry) throw new EpubError();
    const { size, data, method } = entry;
    if (size > limit) throw new EpubError("EPUB 单个资源过大，请拆分章节或缩小图片。");
    readTotal += size;
    packedTotal += data.length;
    if (readTotal > maxTotal || packedTotal > maxTotal) throw new EpubError(tooLarge);
    const bytes = method === 0 ? data : await inflate(data, size, signal);
    let crc = 0xffffffff;
    for (const b of bytes) crc = (crc >>> 8) ^ crcTable[(crc ^ b) & 255];
    if ((~crc >>> 0) !== entry.crc) throw new EpubError();
    return bytes;
  }
  if (utf8.decode(await read("mimetype", 64)) !== "application/epub+zip") throw new EpubError();
  return {
    read,
    size: (path: string) => entries.get(path)?.size,
    xml: async (path: string) => utf8.decode(await read(path, 8 * MiB)),
  };
}

export type Archive = Awaited<ReturnType<typeof openArchive>>;
