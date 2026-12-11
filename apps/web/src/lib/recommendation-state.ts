import type { AgentCapabilities, Recommendation, RecommendationStrategy, RetrievalScores } from "./types";
import type { RequestScope } from "./account-state";

export type RecommendationSnapshot = { result: Recommendation; owner: string | null; ticket: number };

/** Hide an already displayed result before account-transition effects can run. */
export function currentRecommendation(snapshot: RecommendationSnapshot | null, owner: string | null, scope: Pick<RequestScope, "isCurrent">): Recommendation | null {
  return snapshot && snapshot.owner === owner && scope.isCurrent(snapshot.ticket) ? snapshot.result : null;
}

export const RECOMMENDATION_STRATEGIES: { value: RecommendationStrategy; label: string; description: string }[] = [
  { value: "baseline", label: "基础目录匹配", description: "按目录、人物关系与筛选条件执行固定查询，适合对照检索结果。" },
  { value: "bm25", label: "BM25 词项检索", description: "根据书名、别名与书目简介中的词项匹配排序。" },
  { value: "hybrid", label: "多路融合检索", description: "融合词项匹配、人物关系与世界背景线索，使用 RRF 合并排名。" },
  { value: "rerank", label: "特征重排（推荐）", description: "在融合候选上，按书名匹配、人物角色等明确特征重新排序。" },
  { value: "agent", label: "自适应检索", description: "根据检索结果选择后续动作。规划方式与实际模型调用会在结果中说明。" },
];

export const STOP_REASONS: Record<string, string> = {
  completed: "检索完成", no_match: "没有符合条件的候选", clarification: "需要补充信息",
  budget: "达到运行预算", provider_error: "模型服务错误",
};
export const TRACE_STATUSES: Record<string, string> = { completed: "已完成", skipped: "已跳过", blocked: "已阻止" };
export const TRACE_ACTIONS: Record<string, string> = {
  parse_query: "识别查询条件", resolve_constraints: "核对查询条件", resolve_entities: "识别人物与派系",
  parse_constraints: "识别筛选条件", resolve_entity: "核对人物与派系", catalogue_search: "查询目录", verify: "核验来源与约束",
  load_snapshot: "读取目录快照", snapshot: "读取目录快照", search_bm25: "BM25 词项检索",
  search_hybrid: "融合检索", rerank: "特征重排", finish: "结束检索", clarify: "请求补充信息",
  plan_action: "选择后续动作", planner: "检查规划结果", planner_budget: "检查模型调用预算",
};

export function recommendationPresentation(result: Recommendation) {
  const strategy = RECOMMENDATION_STRATEGIES.find(item => item.value === result.strategy);
  const legacy = !result.execution && !result.strategy && result.mode === "catalogue_workflow";
  return {
    strategy: legacy ? "基础目录匹配（旧版响应）" : strategy?.label.replace("（推荐）", "") ?? "服务未报告策略",
    planner: result.execution?.planner === "fixed" ? "固定检索流程"
      : result.execution?.planner === "policy" ? "条件规则规划器"
      : result.execution?.planner === "llm" ? "模型规划器" : "服务未报告规划方式",
    stopReason: result.execution ? STOP_REASONS[result.execution.stopReason] ?? "服务未报告终止原因" : null,
    legacy,
  };
}

/** Configuration is not proof of a successful model call; executions report that separately. */
export function capabilityDescription(capabilities: AgentCapabilities | null): string | null {
  if (!capabilities || capabilities.denseRetrieval !== false || capabilities.metadataOnly !== true ||
    capabilities.reranker !== "feature" || typeof capabilities.llmConfigured !== "boolean") return null;
  if (capabilities.planner === "policy" && !capabilities.llmConfigured)
    return "自适应模式使用条件规则规划器，尚未配置模型服务。";
  if (capabilities.planner === "llm" && capabilities.llmConfigured)
    return "自适应模式已配置模型规划器；每次实际调用次数与异常见执行结果。";
  return null;
}

export function displayRankingScores(scores: RetrievalScores | null | undefined) {
  if (!scores || !Array.isArray(scores.channels) ||
    ![scores.bm25Score, scores.rrfScore, scores.featureScore].every(value => typeof value === "number" && Number.isFinite(value) && value >= 0)) return null;
  return {
    bm25: scores.bm25Score.toFixed(3),
    rrf: scores.rrfScore.toFixed(4),
    feature: scores.featureScore.toFixed(3),
  };
}
