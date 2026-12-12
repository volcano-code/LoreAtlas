import { EpubError, MiB } from "./epub-archive.ts";

export type EpubPosition = { chapter: number, paragraph: number, graphemeOffset?: number };
export type EpubDocument = {
  chapters: { title: string, paragraphs: string[] }[];
  images: (EpubPosition & { alt: string, blob: Blob })[];
  links: (EpubPosition & { label: string, target: EpubPosition })[];
  toc: (EpubPosition & { title: string })[];
};

export async function parseEpub(file: File, signal?: AbortSignal): Promise<EpubDocument> {
  signal?.throwIfAborted();
  if (!/\.epub$/i.test(file.name)) throw new EpubError("请选择扩展名为 .epub 的文件。");
  if (file.size > 30 * MiB) throw new EpubError("EPUB 文件超过 30 MiB，请分卷后再打开。");
  if (typeof window === "undefined") {
    const { readEpub } = await import("./epub-content.ts");
    return readEpub(file, signal);
  }

  // A single-use, same-origin worker keeps decompression and XML parsing
  // cancellable. Terminate it even on malformed input and worker load errors.
  const failed = "无法启动 EPUB 解析，请刷新页面或使用支持本地解析的浏览器。";
  let worker: Worker;
  try {
    worker = new Worker(new URL("./epub-worker.ts", import.meta.url), { type: "module" });
  } catch {
    throw new EpubError(failed);
  }
  let cancel: () => void;
  return new Promise<EpubDocument>((resolve, reject) => {
    cancel = () => reject(new DOMException("已取消", "AbortError"));
    signal?.addEventListener("abort", cancel, { once: true });
    worker.onerror = worker.onmessageerror = () => reject(new EpubError(failed));
    worker.onmessage = ({ data }) => data.error ? reject(new EpubError(data.error)) : resolve(data.book);
    worker.postMessage(file);
  }).finally(() => {
    signal?.removeEventListener("abort", cancel);
    worker.terminate();
  });
}
