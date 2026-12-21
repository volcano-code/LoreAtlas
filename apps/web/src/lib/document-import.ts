import { withRequestDeadline } from "./request-deadline.ts";

export type Access = { csrfToken: string } | { token: string } | { workId: string };
export class DocumentSessionChanged extends Error {}
type Publish = { title: string; consent: boolean; workId?: string; editionId?: string;
  evidenceRef?: string; expiresAt?: string; allowExport?: boolean; allowTranslate?: boolean };
const limits = { txt: 5, epub: 30, pdf: 100 };
const unit = 1024 * 1024;
type Format = keyof typeof limits;
export type DocumentItem = {
  uploadId: string; title: string; byteLength: number; format: Format; sha256: string;
  available: boolean; workId: string | null; editionId: string | null;
  grantExpiresAt: string | null; evidenceRef: string | null;
  received: number[]; partSize: number; revisionId: string | null; expiresAt: string | null;
};
type Progress = (message: string) => void;
const invalid = "文件校验失败，请刷新后再试。";
const messages: Record<string, string> = {
  DOCUMENT_INSPECTOR_UNAVAILABLE: "暂时无法检查文件，请稍后重试。",
  DOCUMENT_INSPECTOR_BUSY: "正在检查其他文件，请稍后续传。",
  DOCUMENT_STORAGE_DISABLED: "站点尚未配置书库密钥。你仍可使用本机阅读。",
  DOCUMENT_STORAGE_UNAVAILABLE: "暂时无法解密书库，请联系站点维护者。",
  DOCUMENT_LIMIT_EXCEEDED: "文件超出格式或处理容量限制，请分卷后再试。",
  UPLOAD_QUOTA_EXCEEDED: "书库已达配额，请删除不再需要的文件或未完成的上传。",
  UPLOAD_CONFLICT: "同一份文件已有不同的导入设置，请核对现有记录。",
  EDITION_CHANGED: "版次已更新，请重新核对授权。",
  INVALID_DOCUMENT: "文件未通过校验，请检查格式、编码、加密状态和文件完整性。",
  UPLOAD_INCOMPLETE: "仍有分片未传完，请重选原文件继续。",
  DIGEST_MISMATCH: invalid,
  INVALID_REQUEST: "请检查书名、作品和版次编号及授权信息。",
  ADMIN_DISABLED: "站点尚未启用管理员功能。",
};
const root = "/api/v1/imports";
const validId = (value: string) => typeof value === "string" && /^[\w-]{1,128}$/.test(value);
const partCount = (item: DocumentItem) => Math.ceil(item.byteLength / unit);

function checked(row: DocumentItem): DocumentItem {
  if (!row || !validId(row.uploadId) || typeof row.available !== "boolean" ||
      (row.available && !row.revisionId) || !Object.hasOwn(limits, row.format) ||
      typeof row.title !== "string" || !row.title.trim() || !/^[a-f0-9]{64}$/.test(row.sha256) ||
      row.partSize !== unit || !Number.isSafeInteger(row.byteLength) ||
      row.byteLength <= 0 || row.byteLength > limits[row.format] * unit ||
      !Array.isArray(row.received) || new Set(row.received).size !== row.received.length ||
      row.received.some(n => !Number.isInteger(n) || n < 0 || n >= partCount(row)) ||
      (row.revisionId === null ? !row.expiresAt || !Number.isFinite(Date.parse(row.expiresAt))
        : !validId(row.revisionId) || partCount(row) !== row.received.length)) throw new Error(invalid);
  return row;
}

async function request<T>(access: Access, path: string, signal: AbortSignal, read: (r: Response) => Promise<T>,
                          init: RequestInit = {}): Promise<T> {
  const headers = new Headers(init.headers);
  if ("token" in access) headers.set("X-Admin-Token", access.token);
  else if ("csrfToken" in access && access.csrfToken) headers.set("X-CSRF-Token", access.csrfToken);
  else if (init.method) throw new Error("没有修改权限。");
  return withRequestDeadline(async current => {
    const response = await fetch(root + path, { ...init, headers, signal: current, redirect: "error",
      credentials: "csrfToken" in access ? "same-origin" : "omit", cache: "no-store" })
      .catch(() => { throw new Error("连接中断，请刷新列表后重试。已上传的分片可以续传。"); });
    if (!response.ok) {
      if ("csrfToken" in access && (response.status === 401 || response.status === 403))
        throw new DocumentSessionChanged("会话已更新，请重新确认账户。");
      const body = await response.json().catch(() => null);
      const code = body?.error?.code ?? body?.code;
      throw new Error(messages[code] || (response.status === 404 ? "文件不可用或授权已失效。"
        : [401, 403].includes(response.status) ? "请核对当前登录状态或管理员凭据。" : "操作失败，请刷新列表后重试。"));
    }
    return read(response);
  }, signal, 90_000, "服务响应超时，请刷新列表确认进度。");
}

const item = async (response: Response) => checked(await response.json());
export function listDocuments(access: Access, signal: AbortSignal): Promise<DocumentItem[]> {
  const path = "workId" in access ? "?workId=" + encodeURIComponent(access.workId) : "";
  return request(access, path, signal, async r => {
    const data = await r.json();
    if (!Array.isArray(data?.items)) throw new Error(invalid);
    return data.items.map(checked);
  });
}

async function hash(bytes: ArrayBuffer) {
  if (!globalThis.crypto?.subtle) throw new Error("请使用 HTTPS 或本机地址校验文件。");
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, "0")).join("");
}

export async function importFile(access: Access, file: File, form: Publish, signal: AbortSignal,
                                 progress: Progress, resume?: DocumentItem): Promise<DocumentItem> {
  if (!form.consent) throw new Error("请先确认并同意上传。");
  const format = /\.(txt|epub|pdf)$/i.exec(file.name)?.[1].toLowerCase() as Format;
  if (!format || !file.size) throw new Error("请选择非空的 TXT、EPUB 或 PDF 文件。");
  if (file.size > limits[format] * unit) throw new Error(`文件超过 ${limits[format]} MiB。`);
  if (format === "pdf") {
    progress("正在检查 PDF 页数…");
    const { pdfPageCount } = await import("./pdf-reader.ts");
    await pdfPageCount(file, signal);
  }
  progress("正在校验原文件…");
  signal.throwIfAborted();
  const sha256 = await hash(await file.arrayBuffer());
  if (resume && (sha256 !== resume.sha256 || resume.format !== format || resume.byteLength !== file.size))
    throw new Error("所选文件与原文件不同，请重新选择。");
  const row = resume ? (await listDocuments(access, signal)).find(item => item.uploadId === resume.uploadId)
    : await request(access, "", signal, item, {
    method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ...form, format, sha256, byteLength: file.size }),
  });
  if (!row || (row.revisionId && !row.available)) throw new Error("文件不可用，请刷新列表。");
  if (row.sha256 !== sha256 || row.format !== format || row.byteLength !== file.size) throw new Error(invalid);
  if (row.revisionId) return row;
  const received = new Set(row.received);
  const path = "/" + row.uploadId;
  for (let n = 0; n < partCount(row); n++) {
    signal.throwIfAborted();
    if (received.has(n)) continue;
    progress(`已上传 ${received.size} / ${partCount(row)} 片`);
    const body = await file.slice(n * unit, (n + 1) * unit).arrayBuffer();
    const result = await request(access, path + "/parts/" + n, signal, item, {
      method: "PUT", body, headers: { "Content-Type": "application/octet-stream", "X-Part-SHA256": await hash(body) },
    });
    if (result.uploadId !== row.uploadId || !result.received.includes(n)) throw new Error(invalid);
    received.add(n);
  }
  progress("已传完，正在校验文件结构…");
  const published = await request(access, path + "/complete", signal, item, { method: "POST" });
  if (!published.revisionId || published.uploadId !== row.uploadId || published.sha256 !== sha256) throw new Error(invalid);
  return published;
}

export async function readDocument(access: Access, row: DocumentItem, signal: AbortSignal, progress: Progress) {
  if (!checked(row).revisionId) throw new Error("文件尚未完成导入。");
  if (!row.available) throw new Error("文件不可用或授权已失效。");
  const reader = "token" in access ? { workId: row.workId ?? "" } : access;
  const bytes = new Uint8Array(row.byteLength);
  for (let n = 0; n < partCount(row); n++) {
    progress(`正在读取 ${n + 1} / ${partCount(row)} 片`);
    const chunk = await request(reader, `/${row.uploadId}/parts/${n}`, signal, async r => {
      const part = await r.arrayBuffer();
      if (part.byteLength !== Math.min(unit, row.byteLength - unit * n) ||
          await hash(part) !== r.headers.get("X-Part-SHA256")) throw new Error(invalid);
      return part;
    });
    bytes.set(new Uint8Array(chunk), n * unit);
  }
  if (await hash(bytes.buffer) !== row.sha256) throw new Error(invalid);
  signal.throwIfAborted();
  return new File([bytes], row.title + "." + row.format);
}

export async function removeDocument(access: Access, row: DocumentItem, signal: AbortSignal) {
  await request(access, "/" + checked(row).uploadId, signal, async () => {}, { method: "DELETE" });
}
