import type { RequestScope } from "./account-state";
import type { ShelfEntry } from "./shelf-store";
import type { CategoryId, Source, Work } from "./types";

export type OrderBasis = "publisher_series" | "publisher_collection" | "editorial";
export type RouteSummary = {
  id: string; title: string; category: CategoryId; entityIds: string[]; summary: string;
  orderBasis: OrderBasis; orderExplanation: string; stepCount: number;
  available: boolean; unavailableReason: string | null; revision: string | null;
};
export type RouteStep = { position: number; work: Work; reason: string; evidenceIds: string[] };
export type RouteDetail = RouteSummary & { steps: RouteStep[]; sources: Source[] };
export type PlanStepState = "read" | "next" | "pending" | "unavailable_zh";
export type PlanPreview = {
  routeId: string; routeTitle: string; category: CategoryId;
  orderBasis: OrderBasis; orderExplanation: string; revision: string;
  targetWorkId: string; chineseOnly: boolean; status: "ready" | "blocked" | "completed";
  steps: (RouteStep & { state: PlanStepState })[]; sources: Source[];
  nextWorkId: string | null; completedCount: number; totalSteps: number;
  blockers: { workId: string; code: string; message: string }[]; warnings: string[];
};
export type SavedPlan = { id: string; createdAt: string; stale: boolean; plan: PlanPreview };
export type SavePlanResult = { created: boolean; plan: SavedPlan };
export type PlanRequest = { url: string; method: "POST" | "DELETE"; headers: Record<string, string>; body?: unknown };

export const ORDER_LABELS: Record<OrderBasis, string> = {
  publisher_series: "出版社系列顺序", publisher_collection: "出版社合集顺序", editorial: "编辑整理顺序",
};
export const STEP_LABELS: Record<PlanStepState, string> = {
  read: "已读", next: "下一步", pending: "待阅读", unavailable_zh: "中文译本待核",
};
export const PLAN_LABELS = { ready: "可以开始", blocked: "尚有版本缺口", completed: "目标已读完" } as const;

export function completedShelfIds(entries: ShelfEntry[]): string[] {
  return [...new Set(entries.filter(entry => entry.status === "read").map(entry => entry.id))].sort();
}

export function planSelectionKey(input: {
  routeId: string; targetWorkId: string; chineseOnly: boolean; completedIds: string[];
}): string {
  return JSON.stringify([input.routeId, input.targetWorkId, input.chineseOnly, [...new Set(input.completedIds)].sort()]);
}

/** Check at render time too: effect cleanup alone can briefly expose a prior account's plan. */
export function isPlanStateCurrent(
  state: { key: string; ticket: number } | null, key: string, scope: Pick<RequestScope, "isCurrent">,
): boolean {
  return state !== null && state.key === key && scope.isCurrent(state.ticket);
}

export function previewRequest(input: {
  routeId: string; targetWorkId: string; chineseOnly: boolean;
  account: boolean; csrfToken: string | null; guestEntries: ShelfEntry[];
}): PlanRequest {
  if (input.account && !input.csrfToken) throw new Error("请重新确认登录状态后再预览。");
  return {
    url: input.account ? "/api/v1/me/reading-plans/preview" : "/api/v1/reading-plans/preview",
    method: "POST",
    headers: { "Content-Type": "application/json", ...(input.account ? { "X-CSRF-Token": input.csrfToken! } : {}) },
    body: {
      routeId: input.routeId, ...(input.targetWorkId ? { targetWorkId: input.targetWorkId } : {}),
      chineseOnly: input.chineseOnly,
      ...(!input.account ? { completedWorkIds: completedShelfIds(input.guestEntries) } : {}),
    },
  };
}

/** Save exactly the preview the reader saw; do not silently substitute a new revision. */
export function savePlanRequest(plan: PlanPreview, csrfToken: string | null): PlanRequest {
  if (!csrfToken) throw new Error("登录后才能保存阅读计划。");
  if (plan.status === "blocked") throw new Error("请先处理路线中的版本缺口，再保存计划。");
  if (!/^[a-f0-9]{64}$/.test(plan.revision)) throw new Error("无法确认路线版本，请重新预览。");
  return {
    url: "/api/v1/me/reading-plans", method: "POST",
    headers: { "Content-Type": "application/json", "X-CSRF-Token": csrfToken },
    body: { routeId: plan.routeId, targetWorkId: plan.targetWorkId, chineseOnly: plan.chineseOnly, expectedRevision: plan.revision },
  };
}

export function routePreviewHref(plan: Pick<PlanPreview, "routeId" | "targetWorkId" | "chineseOnly">): string {
  const query = new URLSearchParams({ target: plan.targetWorkId });
  if (plan.chineseOnly) query.set("chineseOnly", "true");
  return `/routes/${encodeURIComponent(plan.routeId)}?${query}`;
}

/** Reject contradictory progress instead of enabling a save button on malformed data. */
export function validatePlanPreview(value: PlanPreview): PlanPreview {
  const invalid = () => { throw new Error("路线结果暂时无法核对，请重新预览。"); };
  if (!value || !/^[a-f0-9]{64}$/.test(value.revision) || !value.routeId || !value.routeTitle ||
      !Object.hasOwn(ORDER_LABELS, value.orderBasis) || !Object.hasOwn(PLAN_LABELS, value.status) ||
      typeof value.chineseOnly !== "boolean" || !Array.isArray(value.steps) || !value.steps.length ||
      value.steps.length > 12 || value.totalSteps !== value.steps.length || !Array.isArray(value.sources) ||
      !Array.isArray(value.blockers) || !Array.isArray(value.warnings) || !value.warnings.every(item => typeof item === "string")) invalid();
  const sourceIds = new Set(value.sources.map(source => source.id));
  const seen = new Set<string>();
  for (const [index, step] of value.steps.entries()) {
    if (!step.work || !step.work.id || !step.work.title || typeof step.work.verifiedChinese !== "boolean" || step.work.category !== value.category || seen.has(step.work.id) ||
        step.position !== index + 1 || !Object.hasOwn(STEP_LABELS, step.state) ||
        !Array.isArray(step.evidenceIds) || !step.evidenceIds.length || !Array.isArray(step.work.sourceIds) ||
        step.evidenceIds.some(id => !sourceIds.has(id) || !step.work.sourceIds.includes(id))) invalid();
    seen.add(step.work.id);
  }
  const unread = value.steps.filter(step => step.state !== "read");
  const next = value.steps.filter(step => step.state === "next");
  const unavailable = unread.filter(step => step.state === "unavailable_zh");
  if ((!value.chineseOnly && unavailable.length) || (value.chineseOnly && unread.some(step => (step.state === "unavailable_zh") !== !step.work.verifiedChinese))) invalid();
  if (value.targetWorkId !== value.steps.at(-1)?.work.id || value.completedCount !== value.steps.length - unread.length) invalid();
  if (value.status === "completed" && (unread.length || value.nextWorkId !== null || value.blockers.length)) invalid();
  if (value.status === "ready" && (!unread.length || next.length !== 1 || unavailable.length || value.blockers.length || value.nextWorkId !== unread[0].work.id || next[0].work.id !== value.nextWorkId)) invalid();
  if (value.status === "blocked" && (!value.chineseOnly || !unavailable.length || next.length || value.nextWorkId !== null || value.blockers.length !== unavailable.length ||
      value.blockers.some(item => !unavailable.some(step => step.work.id === item.workId)))) invalid();
  return value;
}
