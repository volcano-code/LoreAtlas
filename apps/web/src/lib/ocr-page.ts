import type { Line, Page } from "tesseract.js";
import { fingerprint } from "./local-text.ts";
import type { PdfBox } from "./pdf-text";

export type Language = "eng" | "chi_sim";
export type OcrBlock = { text: string; box: PdfBox; confidence: number; review: boolean; language: Language; engine: string };
const hashes = {
  worker: "576b7df7e3393e137e51849357c9adb53fe7ac1bb69bfa06cf3d61520f182c6d",
  core: "eef5f8b2f8e20e150680b20adaec4a60babafee3adbe8a94583c81fee46e8680",
  eng: "45b4cb346724ac1774f1c36f42f182b887bcdb28ebe63e6fff90ac41f3fcff91",
  chi_sim: "59388039851e4d1293d729c183fd8c1fa9bbbb959eed996e945024671e68c1d6",
};
const cacheName = "loreatlas-ocr-7.0.0-v2";
export async function readAsset(name: keyof typeof hashes, signal: AbortSignal, cache?: Cache) {
  const key = "/ocr/7/" + name;
  const stored = await cache?.match(key);
  const response = stored ?? await fetch(key, { signal, credentials: "omit", redirect: "error" });
  const bytes = await response.arrayBuffer();
  if (!response.ok || await fingerprint(bytes) !== hashes[name]) {
    await cache?.delete(key);
    throw new Error("识别资源校验失败，请联网重试。");
  }
  if (!stored) await cache?.put(key, new Response(bytes)).catch(() => {});
  signal.throwIfAborted();
  return new Uint8Array(bytes);
}

export function normalizeLines(lines: Pick<Line,"text"|"bbox"|"confidence">[], width: number, height: number, language: Language): OcrBlock[] {
  if (lines.length > 1000) throw new Error("本页行数超过限制。");
  return lines.filter(line => line.text.trim()).map(({text,bbox,confidence}) => {
    const { x0,y0,x1,y1 } = bbox;
    if (!(x0>=0 && y0>=0 && x1>x0 && y1>y0 && x1<=width && y1<=height) || !Number.isFinite(confidence)) throw new Error("无法定位识别结果。");
    const clean = language === "chi_sim" ? text.replace(/(\p{Script=Han})[ \t]+(?=\p{Script=Han})/gu,"$1") : text;
    return {text:clean.trim(), confidence, review:confidence < 80, language, engine:"Tesseract.js 7.0.0",
      box:{x:x0/width,y:y0/height,width:(x1-x0)/width,height:(y1-y0)/height}};
  });
}

export function corrected(blocks: OcrBlock[], lines: string[]) {
  if (!blocks.length || lines.length !== blocks.length || lines.some(l => !l.trim() || l.length > 4096))
    throw new Error("请逐行检查文字，校正行不能为空。");
  return blocks.map((block,i) => ({...block, text:lines[i].trim(), review:false}));
}

export async function revisionId(source: string, page: number, blocks: OcrBlock[]) {
  const digest = await fingerprint(new TextEncoder().encode(JSON.stringify({ source,page,blocks })).buffer);
  if (!digest) throw new Error("请在 HTTPS 或本机地址保存修订。");
  return digest;
}

// Own the pinned worker directly so even language initialization can be stopped.
// No document data, OCR output or image is ever passed to a URL or Cache API.
type ScanPage = { hasText: boolean; render: () => Promise<HTMLCanvasElement> };
export async function recognize(page: ScanPage, language: Language, signal: AbortSignal) {
  signal.throwIfAborted();
  if (page.hasText) return [];
  const canvas = await page.render();
  let worker: Worker | undefined;
  const urls: string[] = [];
  function script(bytes: Uint8Array<ArrayBuffer>) {
    const url = URL.createObjectURL(new Blob([bytes], {type:"text/javascript"}));
    urls.push(url);
    return url;
  }
  try {
    signal.throwIfAborted();
    const stop = AbortSignal.any([signal, AbortSignal.timeout(90000)]);
    const cache = await globalThis.caches?.open(cacheName).catch(() => undefined);
    const [runtime,core,data] = await Promise.all([readAsset("worker", stop,cache),readAsset("core",stop,cache),readAsset(language,stop,cache)]);
    const png = await new Promise<Blob>((resolve,reject) => canvas.toBlob(b => b ? resolve(b) : reject()));
    const image = new Uint8Array(await png.arrayBuffer());
    stop.throwIfAborted();
    worker = new Worker(script(runtime));
    const engine = worker;
    const command = <T>(action:string, payload:object) => new Promise<T>((resolve,reject) => {
      stop.throwIfAborted();
      const cancel = () => reject(stop.reason);
      stop.addEventListener("abort",cancel,{once:true});
      engine.onerror = () => reject(new Error("识别引擎启动失败。"));
      engine.onmessage = ({data}) => {
        if (data.action !== action || data.status === "progress") return;
        stop.removeEventListener("abort",cancel);
        if (data.status === "resolve") resolve(data.data);
        else reject(new Error("无法识别这一页。"));
      };
      engine.postMessage({workerId:"local",jobId:action,action,payload});
    });
    await command("load",{options:{lstmOnly:true,corePath:script(core)+"#core.js"}});
    await command("loadLanguage",{langs:[{code:language,data}],options:{cacheMethod:"none",lstmOnly:true}});
    await command("initialize",{langs:language,oem:1,config:{}});
    const result = await command<Page>("recognize",{image,options:{},output:{blocks:true}});
    stop.throwIfAborted();
    const lines = result.blocks?.flatMap(b=>b.paragraphs.flatMap(p=>p.lines)) ?? [];
    return normalizeLines(lines,canvas.width,canvas.height,language);
  } finally {
    worker?.terminate();
    urls.forEach(url=>URL.revokeObjectURL(url));
    canvas.width = canvas.height = 0;
  }
}
