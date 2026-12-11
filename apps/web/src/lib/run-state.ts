import type { RequestScope } from "./account-state";
import type { Recommendation, RecommendationStrategy, RecommendationTrace } from "./types";

export type RunStatus = "queued" | "running" | "succeeded" | "failed" | "cancelled" | "interrupted";
export type RunError = { code: string; message: string };
export type RunSummary = {
  id: string; status: RunStatus; query: string; strategy: RecommendationStrategy;
  createdAt: string; startedAt: string | null; finishedAt: string | null;
  lastSequence: number; error: RunError | null;
};
export type RunRequest = {
  query: string; category?: string | null; entityId?: string | null;
  chineseOnly: boolean; limit: number; excludeWorkIds: string[]; excludeRead: boolean;
  strategy: RecommendationStrategy;
};
export type RunDetail = RunSummary & { request: RunRequest; effectiveExcludeWorkIds: string[]; result: Recommendation | null };
export type RunEvent = { sequence: number; createdAt: string } & (
  { type: "accepted"; data: { status: "queued" } } |
  { type: "started"; data: { status: "running" } } |
  { type: "trace"; data: RecommendationTrace } |
  { type: "terminal"; data: { status: RunStatus; error: RunError | null } }
);
export type RunPage = { items: RunSummary[]; total: number; limit: number; offset: number };
export type RunEventPage = { runId: string; items: RunEvent[]; lastSequence: number; status: RunStatus };
export type CreatedRun = { run: RunDetail; created: boolean };

export const RUN_STATUS_LABELS: Record<RunStatus, string> = {
  queued: "等待执行", running: "正在执行", succeeded: "执行完成", failed: "执行失败",
  cancelled: "已取消", interrupted: "执行中断",
};
export const MAX_RUN_EVENTS = 40;
const STRATEGIES = new Set(["baseline", "bm25", "hybrid", "rerank", "agent"]);
function invalid(): never { throw new Error("运行记录暂时无法核对，请重新读取。"); }
const record = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === "object" && !Array.isArray(value);
const timestamp = (value: unknown): value is string => typeof value === "string" && Number.isFinite(Date.parse(value));
const nullableTimestamp = (value: unknown) => value === null || timestamp(value);
const boundedString = (value: unknown, size: number) => typeof value === "string" && value.length <= size;
const runStatus = (value: unknown): value is RunStatus => typeof value === "string" && Object.hasOwn(RUN_STATUS_LABELS, value);
const runError = (value: unknown) => value === null || (record(value) && boundedString(value.code, 100) && boundedString(value.message, 1000));

export function isRunTerminal(status: RunStatus): boolean { return status !== "queued" && status !== "running"; }

export function runErrorMessage(error: RunError): string {
  const messages: Record<string, string> = {
    AGENT_TIMEOUT: "推荐服务超过本次等待期限，已记录的进度仍然保留。",
    AGENT_UNAVAILABLE: "推荐服务暂时不可用，可以稍后重新发起一次推荐。",
    AGENT_RESPONSE_INVALID: "推荐服务返回的数据未通过核对，本次没有保存为成功结果。",
    RUN_INTERRUPTED: "本次执行已中断，系统没有自动重新执行。",
  };
  return messages[error.code] ?? error.message;
}

/** Effects and network callbacks cannot substitute for this render-time owner check. */
export function isRunStateCurrent(state: { key: string; ticket: number } | null, key: string, scope: Pick<RequestScope, "isCurrent">): boolean {
  return state !== null && state.key === key && scope.isCurrent(state.ticket);
}

export function validateRunSummary(value: RunSummary): RunSummary {
  if (!record(value) || typeof value.id !== "string" || !/^[A-Za-z0-9-]{1,80}$/.test(value.id) ||
      !runStatus(value.status) || !boundedString(value.query, 500) || !STRATEGIES.has(value.strategy) ||
      !timestamp(value.createdAt) || !nullableTimestamp(value.startedAt) || !nullableTimestamp(value.finishedAt) ||
      !Number.isSafeInteger(value.lastSequence) || value.lastSequence < 1 || value.lastSequence > MAX_RUN_EVENTS || !runError(value.error) ||
      (isRunTerminal(value.status) !== (value.finishedAt !== null))) invalid();
  return value;
}

export function validateRunDetail(value: RunDetail): RunDetail {
  validateRunSummary(value);
  if (!record(value.request) || value.request.query !== value.query || !Array.isArray(value.effectiveExcludeWorkIds) ||
      value.effectiveExcludeWorkIds.length > 500 || value.effectiveExcludeWorkIds.some(id => typeof id !== "string") ||
      !Number.isInteger(value.request.limit) || value.request.limit < 1 || value.request.limit > 5 ||
      typeof value.request.chineseOnly !== "boolean" || typeof value.request.excludeRead !== "boolean" ||
      (value.status === "succeeded") !== (value.result !== null)) invalid();
  if (value.result) {
    const result = value.result;
    if (!record(result) || typeof result.runId !== "string" || !Array.isArray(result.items) || result.items.length > 5 ||
        !Array.isArray(result.steps) || !Array.isArray(result.warnings) || !result.warnings.every(item => typeof item === "string") ||
        !Number.isFinite(result.elapsedMs) || result.elapsedMs < 0 ||
        result.items.some(item => !item?.work?.id || !item.work.title || !Array.isArray(item.evidenceIds)) ||
        (result.trace !== undefined && (!Array.isArray(result.trace) || result.trace.length > 32))) invalid();
  }
  return value;
}

export function validateRunPage(value: RunPage): RunPage {
  if (!record(value) || !Array.isArray(value.items) || value.items.length > 50 || !Number.isSafeInteger(value.total) ||
      value.total < 0 || value.total > 100 || !Number.isInteger(value.limit) || value.limit < 1 || value.limit > 50 ||
      !Number.isInteger(value.offset) || value.offset < 0 || value.offset > 100 || value.items.length > value.limit) invalid();
  value.items.forEach(validateRunSummary);
  if (new Set(value.items.map(item => item.id)).size !== value.items.length) invalid();
  return value;
}

export function validateRunEvent(value: unknown): RunEvent {
  if (!record(value) || !Number.isSafeInteger(value.sequence) || Number(value.sequence) < 1 || Number(value.sequence) > MAX_RUN_EVENTS ||
      !timestamp(value.createdAt) || !record(value.data)) invalid();
  const data = value.data;
  if (value.type === "accepted") { if (data.status !== "queued") invalid(); }
  else if (value.type === "started") { if (data.status !== "running") invalid(); }
  else if (value.type === "terminal") {
    if (!runStatus(data.status) || !isRunTerminal(data.status) || !runError(data.error)) invalid();
  } else if (value.type === "trace") {
    if (!Number.isSafeInteger(data.sequence) || Number(data.sequence) < 1 || Number(data.sequence) > 32 ||
        !boundedString(data.action, 100) || !boundedString(data.detail, 2000) ||
        !["completed", "skipped", "blocked"].includes(String(data.status)) ||
        typeof data.elapsedMs !== "number" || !Number.isFinite(data.elapsedMs) || data.elapsedMs < 0) invalid();
  } else invalid();
  return value as RunEvent;
}

/** A skipped cursor is a protocol error, never permission to hide a missing event. */
export function appendRunEvent(events: RunEvent[], value: RunEvent): RunEvent[] {
  const event = validateRunEvent(value), last = events.at(-1);
  if (events.length >= MAX_RUN_EVENTS || event.sequence !== (last?.sequence ?? 0) + 1 || last?.type === "terminal") invalid();
  if ((!last && event.type !== "accepted") || (event.type === "accepted" && last) ||
      (event.type === "started" && events.some(item => item.type === "started")) ||
      (event.type === "trace" && !events.some(item => item.type === "started"))) invalid();
  if (event.type === "trace") {
    const traces = events.filter(item => item.type === "trace");
    if (event.data.sequence !== traces.length + 1) invalid();
  }
  return [...events, event];
}

export function validateRunEventPage(value: RunEventPage, runId: string): RunEventPage {
  if (!record(value) || value.runId !== runId || !Array.isArray(value.items) || value.items.length > MAX_RUN_EVENTS ||
      !Number.isSafeInteger(value.lastSequence) || !runStatus(value.status)) invalid();
  let events: RunEvent[] = [];
  for (const event of value.items) events = appendRunEvent(events, event);
  if (value.lastSequence !== events.length || (isRunTerminal(value.status) !== (events.at(-1)?.type === "terminal"))) invalid();
  if (events.at(-1)?.type === "terminal" && (events.at(-1) as Extract<RunEvent, { type: "terminal" }>).data.status !== value.status) invalid();
  return value;
}

/** Only the small committed event contract crosses this parser; result bodies use JSON GET. */
export class RunEventParser {
  private buffer = "";
  private eventName = "";
  private id = "";
  private data: string[] = [];
  private frameSize = 0;
  private count = 0;

  feed(chunk: string, final = false): RunEvent[] {
    this.buffer += chunk;
    const result: RunEvent[] = [];
    for (;;) {
      const at = this.buffer.search(/[\r\n]/);
      if (at < 0 || (this.buffer[at] === "\r" && at === this.buffer.length - 1 && !final)) break;
      const line = this.buffer.slice(0, at);
      const delimiter = this.buffer[at] === "\r" && this.buffer[at + 1] === "\n" ? 2 : 1;
      this.buffer = this.buffer.slice(at + delimiter);
      this.frameSize += line.length + delimiter;
      if (this.frameSize > 32_768) invalid();
      if (!line) {
        if (this.data.length) {
          if (this.eventName !== "run" || !/^[1-9]\d?$/.test(this.id) || ++this.count > MAX_RUN_EVENTS) invalid();
          let parsed: unknown;
          try { parsed = JSON.parse(this.data.join("\n")); } catch { invalid(); }
          const event = validateRunEvent(parsed);
          if (event.sequence !== Number(this.id)) invalid();
          result.push(event);
        }
        this.eventName = ""; this.id = ""; this.data = []; this.frameSize = 0;
        continue;
      }
      if (line.startsWith(":")) continue;
      const colon = line.indexOf(":"), field = colon < 0 ? line : line.slice(0, colon);
      let value = colon < 0 ? "" : line.slice(colon + 1);
      if (value.startsWith(" ")) value = value.slice(1);
      if (field === "event") this.eventName = value;
      else if (field === "id") this.id = value;
      else if (field === "data") this.data.push(value);
      // Server retry values cannot extend the browser's bounded reconnect policy.
    }
    if (this.buffer.length + this.frameSize > 32_768) invalid();
    if (final && (this.buffer.length || this.data.length || this.eventName || this.id)) invalid();
    return result;
  }
}

export class RunStreamError extends Error {
  readonly status: number;
  constructor(message: string, status = 0) { super(message); this.name = "RunStreamError"; this.status = status; }
}

/** Fetch avoids EventSource's indefinite automatic reconnects and keeps cancellation explicit. */
export async function readRunStream(url: string, after: number, signal: AbortSignal, receive: (event: RunEvent) => void): Promise<void> {
  if (!Number.isSafeInteger(after) || after < 0 || after > MAX_RUN_EVENTS) throw new RunStreamError("无法确认上次进度位置，请重新读取运行记录。");
  const response = await fetch(`${url}?after=${after}`, {
    credentials: "same-origin", cache: "no-store", signal,
    headers: { Accept: "text/event-stream", ...(after ? { "Last-Event-ID": String(after) } : {}) },
  });
  if (!response.ok) {
    await response.body?.cancel().catch(() => {});
    throw new RunStreamError(response.status === 401 || response.status === 403
      ? "登录状态已变化，请重新确认账户。" : "实时连接暂时不可用，请重新读取运行记录。", response.status);
  }
  if (!response.headers.get("Content-Type")?.toLowerCase().startsWith("text/event-stream") || !response.body) {
    await response.body?.cancel().catch(() => {});
    throw new RunStreamError("服务返回了无法读取的进度，请重新读取运行记录。");
  }
  const reader = response.body.getReader(), decoder = new TextDecoder("utf-8", { fatal: true }), parser = new RunEventParser();
  let bytes = 0, cursor = after;
  const cancel = () => { void reader.cancel().catch(() => {}); };
  signal.addEventListener("abort", cancel, { once: true });
  const deliver = (event: RunEvent) => {
    if (signal.aborted) throw new DOMException("Request cancelled", "AbortError");
    if (event.sequence !== cursor + 1) throw new RunStreamError("运行进度出现缺项，请重新读取完整记录。");
    cursor = event.sequence;
    receive(event);
  };
  try {
    for (;;) {
      if (signal.aborted) throw new DOMException("Request cancelled", "AbortError");
      const { done, value } = await reader.read();
      if (signal.aborted) throw new DOMException("Request cancelled", "AbortError");
      if (done) { for (const event of parser.feed(decoder.decode(), true)) deliver(event); return; }
      bytes += value.byteLength;
      if (bytes > 256 * 1024) throw new RunStreamError("进度数据超出本次连接容量，请重新读取。");
      for (const event of parser.feed(decoder.decode(value, { stream: true }))) deliver(event);
    }
  } finally { signal.removeEventListener("abort", cancel); await reader.cancel().catch(() => {}); reader.releaseLock(); }
}
