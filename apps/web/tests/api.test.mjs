import test from "node:test";
import assert from "node:assert/strict";
import { ApiError, apiFetch } from "../src/lib/api.ts";

test("204 logout and delete responses succeed without JSON and preserve cookie and CSRF semantics", async () => {
  const original = globalThis.fetch;
  let received;
  globalThis.fetch = async (url, options) => {
    received = { url, options };
    return new Response(null, { status: 204 });
  };
  try {
    const result = await apiFetch("/api/v1/auth/logout", {
      method: "POST", headers: new Headers({ "X-CSRF-Token": "memory-only" }),
    });
    assert.equal(result, undefined);
    assert.equal(received.options.credentials, "same-origin");
    assert.equal(received.options.cache, "no-store");
    assert.equal(received.options.headers.get("X-CSRF-Token"), "memory-only");
    assert.equal(received.options.headers.get("Accept"), "application/json");
  } finally { globalThis.fetch = original; }
});

test("conflict status and error code survive the HTTP boundary for safe refresh handling", async () => {
  const original = globalThis.fetch;
  globalThis.fetch = async () => new Response(JSON.stringify({ error: { code: "VERSION_CONFLICT", message: "版本已更新" }, requestId: "conflict-test" }), { status: 409 });
  try {
    await assert.rejects(apiFetch("/api/v1/me/shelf/horus-rising"), error => {
      assert.ok(error instanceof ApiError);
      assert.equal(error.status, 409);
      assert.equal(error.code, "VERSION_CONFLICT");
      assert.equal(error.requestId, "conflict-test");
      return true;
    });
  } finally { globalThis.fetch = original; }
});

test("network failures and malformed successful responses remain explicit failures", async () => {
  const original = globalThis.fetch;
  try {
    globalThis.fetch = async () => { throw new TypeError("network offline"); };
    await assert.rejects(apiFetch("/api/v1/me/shelf"), error => error instanceof ApiError && error.status === 0);
    globalThis.fetch = async () => new Response("not-json", { status: 200 });
    await assert.rejects(apiFetch("/api/v1/auth/session"), /无法识别/);
    const abort = new DOMException("cancelled", "AbortError");
    globalThis.fetch = async () => { throw abort; };
    await assert.rejects(apiFetch("/api/v1/me/shelf"), error => error === abort);
  } finally { globalThis.fetch = original; }
});

test("account errors use stable Chinese messages without exposing protocol terminology", async () => {
  const original = globalThis.fetch;
  try {
    globalThis.fetch = async () => new Response(JSON.stringify({ error: { code: "CSRF_INVALID", message: "CSRF mismatch" } }), { status: 403 });
    await assert.rejects(apiFetch("/api/v1/me/shelf/horus-rising"), error => {
      assert.equal(error.message, "登录状态已更新，请重新确认当前账户后继续。");
      assert.equal(error.code, "CSRF_INVALID");
      assert.doesNotMatch(error.message, /CSRF/);
      return true;
    });
  } finally { globalThis.fetch = original; }
});
