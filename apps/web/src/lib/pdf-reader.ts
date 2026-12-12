import type { PDFDocumentLoadingTask, PDFPageProxy } from "pdfjs-dist";
import { fingerprint } from "./local-text.ts";
import { extract, type PdfPage } from "./pdf-text.ts";
export { selectPdfBlocks, type PdfBox, type PdfPage } from "./pdf-text.ts";

class PdfError extends Error {}
const protectedFile = "暂不支持加密或受保护的 PDF，请选择未加密的版本。";
const invalid = "无法打开 PDF，请检查文件是否完整，并使用支持本地解析的浏览器。";

function viewport(page: PDFPageProxy) {
  const view = page.getViewport({ scale: 1 });
  const { width, height } = view;
  if (!(width > 0 && height > 0 && width <= 20_000 && height <= 20_000
      && Math.max(width, height) <= Math.min(width, height) * 30)) {
    throw new PdfError("PDF 页面尺寸超限，请缩小页面或换用其他版本。");
  }
  return view;
}

export async function openPdf(file: File, signal?: AbortSignal, identify = false) {
  signal?.throwIfAborted();
  if (!/\.pdf$/i.test(file.name)) throw new PdfError("请选择扩展名为 .pdf 的文件。");
  if (file.size > 100 * 1024 * 1024) throw new PdfError("PDF 文件超过 100 MiB，请分卷后再打开。");
  let task: PDFDocumentLoadingTask | undefined;
  const life = new AbortController();
  function destroy() {
    signal?.removeEventListener("abort", destroy);
    life.abort();
    return task?.destroy().catch(() => {});
  }
  try {
    const bytes = await file.arrayBuffer();
    signal?.throwIfAborted();
    if (!new TextDecoder().decode(new Uint8Array(bytes, 0, Math.min(1024, bytes.byteLength))).includes("%PDF-")) {
      throw new PdfError(invalid);
    }
    // PDF.js transfers these bytes to the worker. Hash only on explicit opt-in,
    // before transfer. No file URL, file name, annotation viewer or scripting.
    const digest = identify ? await fingerprint(bytes) : null;
    const pdf = await import("pdfjs-dist/legacy/build/pdf.mjs");
    signal?.throwIfAborted();
    const assets = typeof window === "undefined" ? null : new URL(`/pdfjs/${pdf.version}/`, window.location.origin).href;
    if (assets) pdf.GlobalWorkerOptions.workerSrc = assets + "pdf.worker.min.mjs";
    task = pdf.getDocument({
      data: new Uint8Array(bytes), verbosity: 0, enableXfa: false, disableWorkerRendering: true,
      maxImageSize: 16_000_000, canvasMaxAreaInBytes: 32_000_000,
      ...(assets && {
        cMapUrl: assets + "cmaps/", standardFontDataUrl: assets + "standard_fonts/",
        wasmUrl: assets + "wasm/", iccUrl: assets + "iccs/", useWorkerFetch: true,
      }),
    });
    signal?.addEventListener("abort", destroy, { once: true });
    const doc = await task.promise;
    const count = doc.numPages;
    if (!Number.isInteger(count) || count < 1) throw new PdfError(invalid);
    if (count > 1000) throw new PdfError("PDF 超过 1000 页，请分卷后再打开。");
    if (await doc.getPermissions() !== null) throw new PdfError(protectedFile);
    life.signal.throwIfAborted();

    async function withPage<T>(number: number, request: AbortSignal | undefined,
      work: (page: PDFPageProxy, stop: AbortSignal) => Promise<T>, failure: string) {
      const stop = request ? AbortSignal.any([request, life.signal]) : life.signal;
      stop.throwIfAborted();
      if (!Number.isInteger(number) || number < 1 || number > count) throw new PdfError("PDF 页码超出范围。");
      let page: PDFPageProxy | undefined;
      try {
        page = await doc.getPage(number);
        stop.throwIfAborted();
        return await work(page, stop);
      } catch (error) {
        stop.throwIfAborted();
        throw error instanceof PdfError ? error : new PdfError(failure);
      } finally { page?.cleanup(); }
    }

    function read(number: number, request?: AbortSignal) {
      return withPage(number, request, (page, stop) => extract(page, viewport(page), stop),
        "本页文字过多或文本层无法读取，请查看原页。");
    }
    function render(number: number, canvas: HTMLCanvasElement, request?: AbortSignal, purpose?: "chi_sim" | "eng") {
      return withPage(number, request, async (page, stop) => {
        const { width, height } = viewport(page);
        // Only one active page. Cap both dimensions and total pixel memory,
        // independently of zoom or screen density.
        // Oversized Chinese glyphs increase substitution errors on scanned covers.
        const scale = Math.min((purpose === "chi_sim" ? 1200 : 2048) / width, 4096 / height, Math.sqrt(8_000_000 / (width * height)));
        const view = page.getViewport({ scale });
        canvas.width = Math.max(1, Math.floor(view.width));
        canvas.height = Math.max(1, Math.floor(view.height));
        const render = page.render({ canvas, viewport: view, annotationMode: pdf.AnnotationMode.DISABLE });
        const cancel = () => render.cancel();
        stop.addEventListener("abort", cancel, { once: true });
        try { await render.promise; }
        finally { stop.removeEventListener("abort", cancel); }
      }, "无法显示本页，请尝试文本重排或其他页面。");
    }
    return { count, read, render, digest, destroy };
  } catch (error) {
    // Never display parser errors, which can contain private document data.
    if (!life.signal.aborted) void destroy();
    signal?.throwIfAborted();
    if (error instanceof PdfError) throw error;
    throw new PdfError(error instanceof Error && error.name === "PasswordException" ? protectedFile : invalid);
  }
}

export type PdfSession = Awaited<ReturnType<typeof openPdf>>;
export async function pdfPageCount(file: File, signal?: AbortSignal) {
  const pdf = await openPdf(file, signal);
  try { return pdf.count; }
  finally { await pdf.destroy(); }
}

export async function readPdfPage(file: File, pageNo: number, signal?: AbortSignal): Promise<PdfPage> {
  const pdf = await openPdf(file, signal);
  try { return await pdf.read(pageNo, signal); }
  finally { await pdf.destroy(); }
}

export type PdfHit = { page: number, block: number, text: string };
export async function searchPdf(pdf: PdfSession, query: string, signal?: AbortSignal, progress?: (page: number) => void,
    corrections: Readonly<Record<number,PdfPage>> = {}) {
  const hits: PdfHit[] = [];
  const needle = query.trim().normalize("NFKC").toLowerCase();
  if (!needle || needle.length > 200) throw new PdfError("请输入 1 至 200 个字符。");
  let skipped = 0;
  for (let page = 1; page <= pdf.count; page++) {
    signal?.throwIfAborted();
    try {
      const original = await pdf.read(page, signal);
      const result = original.needsOcr ? corrections[page] ?? original : original;
      if (!result.blocks.length) skipped++;
      for (const [block, text] of result.blocks.entries()) {
        const start = text.normalize("NFKC").toLowerCase().indexOf(needle);
        if (start < 0) continue;
        if (hits.length === 200) return { hits, skipped, truncated: true };
        hits.push({ page, block, text: text.slice(Math.max(0, start - 12), start + 36) });
      }
    } catch (error) {
      if (!(error instanceof PdfError)) throw error;
      skipped++;
    }
    progress?.(page);
    signal?.throwIfAborted();
  }
  return { hits, skipped, truncated: false };
}
