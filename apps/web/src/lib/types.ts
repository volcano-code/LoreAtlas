export type CategoryId = "fantasy" | "aos" | "30k" | "40k";
export type Source = {
  id: string; title: string; url: string; sourceType: string; checkedAt: string;
  permissions: { metadata: boolean; embedding: boolean; llmContext: boolean; fullText: boolean }; notes: string;
};
export type Entity = { id: string; name: string; englishName: string; type: "character" | "faction"; aliases: string[]; categories: CategoryId[] };
export type Relation = { entityId: string; role: "protagonist" | "major_support" | "setting"; evidenceIds: string[]; reviewStatus: string; name?: string; englishName?: string; type?: string };
export type Edition = { id: string; language: string; title: string; publisher: string | null; translator: string | null; isbn: string | null; verification: string; sourceIds: string[]; access: string; url: string | null };
export type Work = {
  id: string; title: string; chineseTitle: string | null; chineseTitleStatus: "official" | "working" | "none";
  category: CategoryId; author: string; series: string | null; sequence: number | null; kind: string; year: number | null;
  intro: string; introStatus: string; aliases: string[]; verifiedChinese: boolean; siteReadable: boolean;
  sourceIds: string[]; entities: Relation[]; editions: Edition[]; sources?: Source[];
};
export type WorkPage = { items: Work[]; total: number; limit: number; offset: number };
export type Stats = { totalWorks: number; categoryCounts: Record<string, number>; verifiedChineseEditions: number; readableWorks: number; reviewedRelations: number; datasetVersion: string };
export type RecommendationStrategy = "baseline" | "bm25" | "hybrid" | "rerank" | "agent";
export type RetrievalScores = { channels: string[]; bm25Score: number; rrfScore: number; featureScore: number };
export type RecommendationExecution = {
  planner: "fixed" | "policy" | "llm"; modelCalls: number; retrievals: string[];
  stopReason: "completed" | "no_match" | "clarification" | "budget" | "provider_error";
  corpusRevision: string | null; candidateCount: number; vectorUsed: false; reranker: "none" | "feature";
};
export type RecommendationTrace = { sequence: number; action: string; status: "completed" | "skipped" | "blocked"; detail: string; elapsedMs: number };
export type AgentCapabilities = {
  version: string; defaultStrategy: "baseline"; strategies: RecommendationStrategy[];
  planner: "policy" | "llm"; llmConfigured: boolean; denseRetrieval: false;
  reranker: "feature"; metadataOnly: true; maxToolCalls: number; maxModelCalls: number;
};
export type Recommendation = {
  runId: string; mode: string; query: string; constraints: Record<string, unknown>;
  items: { work: Work; reason: string; evidenceIds: string[]; retrieval?: RetrievalScores | null }[];
  steps: { name: string; status: string }[]; warnings: string[]; elapsedMs: number; toolCalls?: number;
  strategy?: RecommendationStrategy; execution?: RecommendationExecution; trace?: RecommendationTrace[];
};
export type ImportJob = { jobId: string; status: string; created: number; updated: number; unchanged: number; datasetVersion: string; completedAt?: string; createdAt?: string };
