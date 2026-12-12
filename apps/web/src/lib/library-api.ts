import { withRequestDeadline } from "./request-deadline.ts";

export type ReadingMode = "local" | "positionOnly" | "privateCopy" | "hosted";
type Access = { workId:string; editionId:string; revisionId:string; uses:string[] };
export type ReaderSession = {
  workId:string; editionId?:string; mode:ReadingMode; revisionId?:string; href?:string;
};
type Permit = { expiresAt:string; privateCopy:boolean };
export type Chapter = Permit & {
  revisionId:string; index:number; total:number; format:"txt"|"epub"|"pdf";
  title:string; paragraphs:string[]; image:string|null;
};
const slug = /^[a-z0-9][a-z0-9-]{0,119}$/;
const uuid = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
export class PermissionLost extends Error {
  constructor() { super("文件不可用或会话已更新，请刷新后再试。"); }
}

async function request<T>(path:string,token:string|null,signal:AbortSignal,method="GET"):Promise<T> {
  return withRequestDeadline(async stop => {
    const r=await fetch("/api/v1/"+path,{method,signal:stop,cache:"no-store",redirect:"error",
      credentials:token ? "same-origin":"omit",headers:token ? {"X-CSRF-Token":token}:{}});
    if ([401,403,404].includes(r.status)) throw new PermissionLost();
    if (!r.ok) throw new Error("书库暂时无法响应，请重试。");
    const data=await r.json();
    stop.throwIfAborted();
    return data;
  },signal,30000,"书库响应超时。");
}

export async function readableEditions(workId:string,token:string|null,signal:AbortSignal) {
  if (!slug.test(workId)) throw new PermissionLost();
  const access=await request<Access[]>("works/"+workId+"/access",token,signal);
  return access.filter(a=>a.workId===workId && slug.test(a.editionId) && uuid.test(a.revisionId)
    && a.uses.includes("host") && a.uses.includes("read"));
}

// The selection only establishes a reading mode. Every hosted request checks the grant again.
export function openEdition(workId:string,editionId:string|undefined,mode:ReadingMode,revision?:Access):ReaderSession {
  if (!slug.test(workId) || (editionId!==undefined && !slug.test(editionId))) throw new PermissionLost();
  const result={workId,editionId,mode};
  if (mode==="privateCopy") return {...result,href:editionId
    ? "/library?"+new URLSearchParams({workId,editionId}) : "/library"};
  if (mode==="hosted") {
    if (!revision || !uuid.test(revision.revisionId) || revision.workId!==workId || revision.editionId!==editionId
        || !revision.uses.includes("host") || !revision.uses.includes("read")) throw new PermissionLost();
    return {...result,revisionId:revision.revisionId};
  }
  return result;
}

export async function readChapter(id:string,index:number,token:string|null,signal:AbortSignal) {
  if (!uuid.test(id) || !Number.isInteger(index) || index<0) throw new PermissionLost();
  const page=await request<Chapter>("documents/"+id+"/chapters/"+index,token,signal);
  if (page.revisionId!==id || page.index!==index || !Number.isInteger(page.total) || page.total<=index ||
      page.total>2000 || !(Date.parse(page.expiresAt)>Date.now()) || (page.privateCopy && !token) ||
      !Array.isArray(page.paragraphs) || page.paragraphs.some(p=>typeof p!=="string")) throw new PermissionLost();
  return page;
}

export async function checkPermit(id:string,token:string|null,signal:AbortSignal) {
  if (!uuid.test(id)) throw new PermissionLost();
  const permit=await request<Permit>("documents/"+id+"/permit",token,signal);
  if (!(Date.parse(permit.expiresAt)>Date.now()) || (permit.privateCopy && !token)) throw new PermissionLost();
  return permit;
}

export async function discardRevision(id:string,token:string,signal:AbortSignal) {
  if (!uuid.test(id) || !token) throw new PermissionLost();
  const result=await request<{purgeId:string}>("me/documents/"+id,token,signal,"DELETE");
  if (!uuid.test(result.purgeId)) throw new Error("清理请求未确认。");
  return result.purgeId;
}
