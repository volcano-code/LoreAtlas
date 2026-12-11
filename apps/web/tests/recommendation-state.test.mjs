import test from "node:test";
import assert from "node:assert/strict";
import { recommendationPresentation, capabilityDescription, currentRecommendation, displayRankingScores } from "../src/lib/recommendation-state.ts";
import { recommendationRequest, RequestScope } from "../src/lib/account-state.ts";
import { withRequestDeadline, RequestTimeoutError } from "../src/lib/request-deadline.ts";

test("legacy catalogue responses never infer an LLM or the form's selected strategy", () => {
  const legacy = recommendationPresentation({ mode: "catalogue_workflow" });
  assert.equal(legacy.strategy, "基础目录匹配（旧版响应）");
  assert.equal(legacy.planner, "服务未报告规划方式");
  assert.equal(legacy.stopReason, null);
  const unknown = recommendationPresentation({ mode: "future_mode" });
  assert.equal(unknown.strategy, "服务未报告策略");
});

test("already displayed recommendations hide before logout effects while current guest results remain visible", () => {
  const scope = new RequestScope(), result = { runId: "completed-private-run", items: [] };
  const account = { owner: "account-a", ticket: scope.capture(), result };
  assert.equal(currentRecommendation(account, "account-a", scope), result);
  assert.equal(currentRecommendation(account, "account-b", scope), null);
  assert.equal(currentRecommendation(account, null, scope), null);
  scope.invalidate();
  assert.equal(currentRecommendation(account, "account-a", scope), null);
  const guest = { owner: null, ticket: scope.capture(), result: { runId: "guest-run", items: [] } };
  assert.equal(currentRecommendation(guest, null, scope), guest.result);
  assert.equal(currentRecommendation(guest, "account-b", scope), null);
  scope.invalidate();
  assert.equal(currentRecommendation(guest, null, scope), null);
  assert.equal(currentRecommendation(null, null, scope), null);
});

test("reported policy, model and provider-error executions retain their actual meaning", () => {
  const response = { mode: "adaptive_catalogue", strategy: "agent", execution: { planner: "policy", stopReason: "completed" } };
  assert.equal(recommendationPresentation(response).planner, "条件规则规划器");
  const failed = recommendationPresentation({ ...response, execution: { planner: "llm", stopReason: "provider_error" } });
  assert.equal(failed.planner, "模型规划器");
  assert.equal(failed.stopReason, "模型服务错误");
  assert.equal(recommendationPresentation({ strategy: "rerank", execution: { planner: "fixed" } }).planner, "固定检索流程");
});

test("capability configuration cannot masquerade as a successful live model run", () => {
  const capability = { metadataOnly: true, denseRetrieval: false, reranker: "feature", planner: "policy", llmConfigured: false };
  assert.match(capabilityDescription(capability), /尚未配置模型/);
  assert.match(capabilityDescription({ ...capability, planner: "llm", llmConfigured: true }), /实际调用次数与异常/);
  for (const invalid of [null, {}, { ...capability, llmConfigured: true }, { ...capability, denseRetrieval: true }]) {
    assert.equal(capabilityDescription(invalid), null);
  }
});

test("ranking scores preserve numeric scale and never format non-finite values as confidence", () => {
  const scores = { channels: ["bm25", "entity"], bm25Score: 12.3456, rrfScore: 0.0327868, featureScore: 4.2 };
  assert.deepEqual(displayRankingScores(scores), { bm25: "12.346", rrf: "0.0328", feature: "4.200" });
  for (const invalid of [undefined, null, { ...scores, bm25Score: Infinity }, { ...scores, featureScore: -1 }, { ...scores, rrfScore: "0.03" }, { ...scores, featureScore: NaN }]) {
    assert.equal(displayRankingScores(invalid), null);
  }
});

test("recommendation deadline covers the response body and cancellation keeps account scope intact", async () => {
  const payload = recommendationRequest({ query: "荷鲁斯", chineseOnly: false, limit: 3, excludeRead: true,
    account: true, csrfToken: "test-only-memory-value", guestEntries: [], strategy: "agent" });
  const owner = new AbortController();
  let responseSignal;
  let startedBody = false;
  await assert.rejects(withRequestDeadline(async signal => {
    responseSignal = signal;
    assert.equal(payload.url, "/api/v1/me/recommendations");
    const headersReceived = { json: () => { startedBody = true; return new Promise(() => {}); } };
    return headersReceived.json();
  }, owner.signal, 10, "推荐服务响应超时"), RequestTimeoutError);
  assert.equal(startedBody, true);
  assert.equal(responseSignal.aborted, true);
  assert.equal(owner.signal.aborted, false);
});
