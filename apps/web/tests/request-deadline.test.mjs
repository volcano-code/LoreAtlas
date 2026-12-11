import test from "node:test";
import assert from "node:assert/strict";
import { withRequestDeadline, RequestTimeoutError } from "../src/lib/request-deadline.ts";

test("a stalled auth response releases the caller even if transport ignores abort", async () => {
  const parent = new AbortController();
  let requestSignal;
  let release;
  let busy = true;
  const response = new Promise(resolve => { release = resolve; });
  const operation = withRequestDeadline(signal => {
    requestSignal = signal;
    return response;
  }, parent.signal, 10, "账户服务响应超时，请重试。").finally(() => { busy = false; });
  await assert.rejects(operation, error => error instanceof RequestTimeoutError && error.message === "账户服务响应超时，请重试。");
  assert.equal(busy, false);
  assert.equal(requestSignal.aborted, true);
  assert.equal(parent.signal.aborted, false);
  release("late response must not turn a timeout into success");
  await Promise.resolve();
  await assert.rejects(operation, RequestTimeoutError);
});

test("component cleanup is cancellation, not a retryable timeout", async () => {
  const parent = new AbortController();
  let requestSignal;
  const operation = withRequestDeadline(signal => {
    requestSignal = signal;
    return new Promise(() => {});
  }, parent.signal, 1_000, "timeout");
  await Promise.resolve();
  parent.abort();
  await assert.rejects(operation, error => error instanceof DOMException && error.name === "AbortError" && !(error instanceof RequestTimeoutError));
  assert.equal(requestSignal.aborted, true);
});

test("a completed response removes its deadline and parent abort listener", async () => {
  const parent = new AbortController();
  let requestSignal;
  const value = await withRequestDeadline(async signal => {
    requestSignal = signal;
    return { user: null, csrfToken: null, expiresAt: null };
  }, parent.signal, 5, "timeout");
  assert.equal(value.user, null);
  parent.abort();
  await new Promise(resolve => setTimeout(resolve, 15));
  assert.equal(requestSignal.aborted, false);
});

test("an already cancelled owner never dispatches an auth request", async () => {
  const parent = new AbortController();
  parent.abort();
  let calls = 0;
  await assert.rejects(withRequestDeadline(async () => {
    ++calls;
  }, parent.signal, 10, "timeout"), error => error.name === "AbortError");
  assert.equal(calls, 0);
});
