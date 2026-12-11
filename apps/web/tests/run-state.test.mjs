import test from "node:test";
import assert from "node:assert/strict";
import {
  appendRunEvent, isRunStateCurrent, isRunTerminal, readRunStream, runErrorMessage, RunEventParser, RunStreamError,
  validateRunDetail, validateRunEventPage, validateRunPage,
} from "../src/lib/run-state.ts";
import { RequestScope } from "../src/lib/account-state.ts";
import { submissionIdentity } from "../src/lib/review-state.ts";

const when = "2026-10-22T12:00:00Z";
const accepted = { sequence: 1, type: "accepted", createdAt: when, data: { status: "queued" } };
const started = { sequence: 2, type: "started", createdAt: when, data: { status: "running" } };
const trace = { sequence: 3, type: "trace", createdAt: when, data: { sequence: 1, action: "load_snapshot", status: "completed", detail: "已读取中文书目", elapsedMs: 2 } };
const terminal = { sequence: 4, type: "terminal", createdAt: when, data: { status: "succeeded", error: null } };
const summary = { id: "00000000-0000-0000-0000-000000000001", status: "queued", query: "荷鲁斯", strategy: "agent", createdAt: when, startedAt: null, finishedAt: null, lastSequence: 1, error: null };
const detail = { ...summary, request: { query: summary.query, category: "30k", chineseOnly: false, excludeRead: true, limit: 3, excludeWorkIds: [], strategy: "agent" }, effectiveExcludeWorkIds: ["horus-rising"], result: null };
const frame = (event, delimiter = "\n") => [`id: ${event.sequence}`, "event: run", `data: ${JSON.stringify(event)}`, "", ""].join(delimiter);

test("run events parse across every character boundary, CRLF and CR while comments cannot become progress", () => {
  for (const delimiter of ["\n", "\r\n", "\r"]) {
    const parser = new RunEventParser(), received = [];
    for (const char of `: heartbeat${delimiter}retry: 9999999${delimiter}${delimiter}${frame(accepted, delimiter)}${frame(started, delimiter)}`)
      received.push(...parser.feed(char));
    received.push(...parser.feed("", true));
    assert.deepEqual(received, [accepted, started]);
  }
});

test("multiline JSON data is supported without executing arbitrary event names or accepting a changed sequence", () => {
  const parser = new RunEventParser();
  const json = JSON.stringify(accepted, null, 2).split("\n").map(line => `data: ${line}`).join("\n");
  assert.deepEqual(parser.feed(`id: 1\nevent: run\n${json}\n\n`), [accepted]);
  for (const invalid of [frame(accepted).replace("event: run", "event: secret"), frame(accepted).replace("id: 1", "id: 2"), "id: 1\nevent: run\ndata: {broken}\n\n"])
    assert.throws(() => new RunEventParser().feed(invalid), /无法核对/);
});

test("frame memory, event count, truncated payloads and unknown data are bounded", () => {
  assert.throws(() => new RunEventParser().feed(`: ${"x".repeat(32768)}`), /无法核对/);
  assert.throws(() => new RunEventParser().feed(frame(accepted).repeat(41)), /无法核对/);
  const parser = new RunEventParser();
  parser.feed("id: 1\nevent: run\ndata: {\"sequence\":1}");
  assert.throws(() => parser.feed("", true), /无法核对/);
  assert.throws(() => new RunEventParser().feed(frame({ ...accepted, type: "private" })), /无法核对/);
  assert.throws(() => new RunEventParser().feed(frame({ ...trace, data: { ...trace.data, elapsedMs: -1 } })), /无法核对/);
});

test("event history cannot skip, duplicate, reorder terminal completion or invent a trace", () => {
  let events = [];
  for (const item of [accepted, started, trace, terminal]) events = appendRunEvent(events, item);
  assert.equal(events.length, 4);
  for (const [base, next] of [
    [[], started], [[accepted], accepted], [[accepted], trace],
    [[accepted, started], { ...trace, data: { ...trace.data, sequence: 2 } }],
    [events, { ...trace, sequence: 5 }], [[accepted, started], { ...started, sequence: 3 }],
  ]) assert.throws(() => appendRunEvent(base, next), /无法核对/);
  const cancelled = { ...terminal, sequence: 2, data: { status: "cancelled", error: null } };
  assert.deepEqual(appendRunEvent([accepted], cancelled), [accepted, cancelled]);
});

test("complete replay checks the owner-selected run, cursor and terminal status together", () => {
  const page = { runId: detail.id, items: [accepted, started, trace, terminal], lastSequence: 4, status: "succeeded" };
  assert.equal(validateRunEventPage(page, detail.id), page);
  assert.throws(() => validateRunEventPage(page, "different-run"), /无法核对/);
  assert.throws(() => validateRunEventPage({ ...page, lastSequence: 5 }, detail.id), /无法核对/);
  assert.throws(() => validateRunEventPage({ ...page, status: "cancelled" }, detail.id), /无法核对/);
  assert.throws(() => validateRunEventPage({ ...page, items: [accepted], lastSequence: 1 }, detail.id), /无法核对/);
});

test("run details distinguish a successful empty response from a failure with no result", () => {
  assert.equal(validateRunDetail(detail), detail);
  const result = { runId: "python-execution", items: [], steps: [], warnings: ["需要澄清"], elapsedMs: 1, trace: [] };
  const done = { ...detail, status: "succeeded", finishedAt: when, result };
  assert.equal(validateRunDetail(done), done);
  assert.equal(isRunTerminal("queued"), false);
  for (const status of ["failed", "cancelled", "interrupted", "succeeded"]) assert.equal(isRunTerminal(status), true);
  assert.match(runErrorMessage({ code: "RUN_INTERRUPTED", message: "Worker interrupted" }), /没有自动重新执行/);
  assert.match(runErrorMessage({ code: "AGENT_RESPONSE_INVALID", message: "Invalid response" }), /没有保存为成功/);
  for (const invalid of [
    { ...detail, status: "succeeded", finishedAt: when }, { ...done, status: "failed" },
    { ...detail, status: "failed" }, { ...detail, effectiveExcludeWorkIds: Array(501).fill("book") },
    { ...detail, request: { ...detail.request, query: "changed-query" } },
  ]) assert.throws(() => validateRunDetail(invalid), /无法核对/);
});

test("history pages enforce the visible quota and prevent duplicate identifiers", () => {
  const page = { items: [summary], total: 1, limit: 20, offset: 0 };
  assert.equal(validateRunPage(page), page);
  for (const invalid of [{ ...page, total: 101 }, { ...page, offset: 101 }, { ...page, items: [summary, summary] }, { ...page, items: [{ ...summary, status: "unknown" }] }])
    assert.throws(() => validateRunPage(invalid), /无法核对/);
});

test("account invalidation hides records synchronously even before request cleanup", () => {
  const scope = new RequestScope(), state = { key: "0:run:0", ticket: scope.capture() };
  assert.equal(isRunStateCurrent(state, state.key, scope), true);
  assert.equal(isRunStateCurrent(state, "0:another-run:0", scope), false);
  scope.invalidate();
  assert.equal(isRunStateCurrent(state, state.key, scope), false);
  assert.equal(isRunStateCurrent(null, state.key, scope), false);
});

test("uncertain background creation keeps one key for the same owner and normalized payload", () => {
  let keys = 0;
  const create = () => `memory-only-${++keys}`;
  const body = JSON.stringify(detail.request);
  const first = submissionIdentity(null, "owner-a", body, create);
  assert.equal(submissionIdentity(first, "owner-a", body, create), first);
  assert.notEqual(submissionIdentity(first, "owner-b", body, create).key, first.key);
  assert.notEqual(submissionIdentity(first, "owner-a", `${body} `, create).key, first.key);
  assert.equal(keys, 3);
});

test("stream delivers genuine frames before EOF and resumes with matching cursor headers", async () => {
  const original = globalThis.fetch;
  let control, sent, finished = false;
  const data = new ReadableStream({ start(controller) { control = controller; } });
  globalThis.fetch = async (url, options) => { sent = { url, options }; return new Response(data, { headers: { "Content-Type": "text/event-stream; charset=utf-8" } }); };
  try {
    const seen = [], owner = new AbortController();
    const run = readRunStream("/api/v1/me/recommendation-runs/test/stream", 2, owner.signal, event => seen.push(event)).then(() => { finished = true; });
    const bytes = new TextEncoder().encode(frame(trace));
    for (const byte of bytes) control.enqueue(Uint8Array.of(byte));
    await new Promise(resolve => setTimeout(resolve, 0));
    assert.deepEqual(seen, [trace]);
    assert.equal(finished, false);
    assert.equal(sent.options.credentials, "same-origin");
    assert.equal(sent.options.cache, "no-store");
    assert.equal(sent.options.headers["Last-Event-ID"], "2");
    assert.match(sent.url, /\?after=2$/);
    control.enqueue(new TextEncoder().encode(frame(terminal))); control.close();
    await run;
    assert.deepEqual(seen, [trace, terminal]);
  } finally { globalThis.fetch = original; }
});

test("aborting a subscription cancels its reader without issuing a run cancellation mutation", async () => {
  const original = globalThis.fetch;
  let cancelled = false, calls = 0;
  globalThis.fetch = async () => {
    calls++;
    return new Response(new ReadableStream({ cancel() { cancelled = true; } }), { headers: { "Content-Type": "text/event-stream" } });
  };
  try {
    const owner = new AbortController(), pending = readRunStream("/stream", 0, owner.signal, () => assert.fail("No private event may arrive"));
    await new Promise(resolve => setTimeout(resolve, 0));
    owner.abort();
    await assert.rejects(pending, error => error.name === "AbortError");
    assert.equal(cancelled, true);
    assert.equal(calls, 1);
  } finally { globalThis.fetch = original; }
});

test("stream rejects a gap, malformed UTF-8 and JSON pretending to be an event stream", async () => {
  const original = globalThis.fetch;
  const owner = new AbortController();
  try {
    globalThis.fetch = async () => new Response(frame(started), { headers: { "Content-Type": "text/event-stream" } });
    await assert.rejects(readRunStream("/stream", 0, owner.signal, () => {}), /缺项/);
    globalThis.fetch = async () => new Response(Uint8Array.of(0xff), { headers: { "Content-Type": "text/event-stream" } });
    await assert.rejects(readRunStream("/stream", 0, owner.signal, () => {}), TypeError);
    globalThis.fetch = async () => new Response("{}", { headers: { "Content-Type": "application/json" } });
    await assert.rejects(readRunStream("/stream", 0, owner.signal, () => {}), RunStreamError);
  } finally { globalThis.fetch = original; }
});

test("revoked sessions stay typed failures and oversized streams release their reader", async () => {
  const original = globalThis.fetch;
  const owner = new AbortController();
  try {
    globalThis.fetch = async () => new Response("private detail", { status: 401 });
    await assert.rejects(readRunStream("/stream", 0, owner.signal, () => {}), error => error instanceof RunStreamError && error.status === 401 && !error.message.includes("private detail"));
    let cancelled = false;
    globalThis.fetch = async () => new Response(new ReadableStream({ start(controller) { controller.enqueue(new Uint8Array(256 * 1024 + 1)); }, cancel() { cancelled = true; } }), { headers: { "Content-Type": "text/event-stream" } });
    await assert.rejects(readRunStream("/stream", 0, owner.signal, () => {}), /容量/);
    assert.equal(cancelled, true);
  } finally { globalThis.fetch = original; }
});
