import { RequestTimeoutError, withRequestDeadline } from "./request-deadline";

export const jobsPath = "/api/v1/me/translations";
export const personalPath = "/api/v1/me/glossaries";
export const standard = "warhammer-1";
export const scopeLabels={selection:"选段",chapter:"本章",book:"整书"};
export const stateLabels={
  queued:"排队中",running:"翻译中",paused:"已暂停",cancelled:"已取消",failed:"翻译失败",
  succeeded:"已完成",interrupted:"意外中断",review_required:"待核对",
};
export type Plan={
  revisionId:string; scope:keyof typeof scopeLabels; chapter?:number; fromBlock?:number; toBlock?:number;
  glossaryVersion:string; parentJobId?:string; ordinals?:number[];
};
export type Capabilities={enabled:boolean;canTranslate:boolean;canExport:boolean;model:string;provider:string};
export type Quote={
  quoteId:string; model:string; provider:string; glossaryVersion:string; tariffVersion:string;
  currency:string; maxCost:string; estimatedTokens:number; segments:number; expiresAt:string;
};
export type Job={
  jobId:string; revisionId:string; scope:Plan["scope"]; provider:string; model:string;
  glossaryVersion:string; createdAt:string; status:keyof typeof stateLabels; version:number;
  completed:number; total:number; cacheHits:number; pendingAttemptId?:string|null; failedOrdinal:number|null; reason:string|null;
  parentJobId:string|null; canExport:boolean;
  usage:{inputTokens:number;outputTokens:number;cachedTokens:number;estimatedTokens:number;
    maxCost:string;cost:string;currency:string};
};
export type Finding={code:string; severity:"error"|"warning"; message:string; reason:string|null};
export type Segment={
  ordinal:number; chapter:number; block:number; source:string|null; target:string|null; termIds:string[];
  editVersion:number; locked:boolean; reviewed:boolean; note:string|null; candidate:string|null;
  findings:Finding[]; alignmentVersion:number; sourceIds:number[]; targetIds:number[];
};
export type Revision={
  version:number; action:string; text:string; note:string|null; locked:boolean;
  reviewed:boolean; createdAt:string|null; glossaryVersion:string;
};
export type Page<T>={items:T[]; total:number};
export const jobPath=(id:string)=>jobsPath+"/"+encodeURIComponent(id);
export const stamp=(iso:string)=>new Date(iso).toLocaleString("zh-CN",{dateStyle:"medium",timeStyle:"short"});
export const active=(job:Job)=>job.status==="queued"||job.status==="running";

export class DeskError extends Error {}
export const hint=(e:unknown) => e instanceof DeskError || e instanceof RequestTimeoutError
  ? e.message : "连接中断，请重新核对最新记录。";

const reasons:Record<string,string>={
  NO_TEXT:"范围内没有可译文字。请检查 PDF 是否包含原生文字层。",
  TERM_CONFLICT:"术语有歧义，请核对词表偏好。",
  TERMS_LIMIT:"术语过多，请缩小范围或简化词表。",
  INVALID_TRANSLATION:"模型结果未通过段落或内容校验。",
  SERVICE_UNAVAILABLE:"本机模型暂时不可用。",
  UNCONFIRMED:"请求结果尚未确认。",
  BACKUP_RESTORED:"已从备份恢复，任务已中断。请核对进度后再继续。",
  LEASE_EXPIRED:"处理超时。",
  PRICE_CHANGED:"计价或模型已变更，请重新预估。",
  ACCESS_REVOKED:"文件授权已失效。",
  NOT_SENT:"请求尚未发出。",
  RECEIPT_ONLY:"用量已结算，但译文未保存。重试会产生新的用量。",
  SEGMENT_LOCKED:"段落已锁定，请刷新并重新选择。",
  DOCUMENT_INSPECTOR_BUSY:"原件处理服务繁忙，请稍后再试。",
  SEGMENT_TOO_LONG:"原文段落过长。",
  JOB_LIMIT:"进行中的任务已达上限，请完成或取消后再试。",
  QUOTE_LIMIT:"未使用的预估太多，请等待旧预估过期。",
};
export const reason=(code:string|null)=>code && Object.hasOwn(reasons,code)?reasons[code]:null;

function failure(status:number) {
  if (status===401 || status===403) return "账户或授权已变更，请重新确认权限。";
  if (status===404) return "记录不存在或已失去访问权限。";
  if (status===409) return "记录或授权已变更。请先保留草稿，再刷新核对版本。";
  if (status===429) return "已达到用量或并发上限，请稍后重试。";
  if (status===413) return "内容过长，请缩小范围。";
  if (status>=500) return "服务暂不可用，请稍后重试。";
  return "提交未通过，请核对范围、版本与内容格式。";
}

export async function desk<T>(path:string,token:string,signal:AbortSignal,body?:object):Promise<T> {
  return withRequestDeadline(async current=>{
    const headers=new Headers({"X-CSRF-Token":token});
    if (body) headers.set("Content-Type","application/json");
    const response=await fetch(path,{
      signal:current,headers,method:body?"POST":"GET",body:body?JSON.stringify(body):undefined,
      cache:"no-store",credentials:"same-origin",mode:"same-origin",redirect:"error",
    });
    if (!response.ok) {
      const info=await response.json().catch(()=>null);
      throw new DeskError(reason(info?.error?.code??info?.code)??failure(response.status));
    }
    return response.json();
  },signal,30_000,"等待超时，请在重试前查看最新记录。");
}
