from typing import Annotated, Any, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator

Category = Literal["fantasy", "aos", "30k", "40k"]
Strategy = Literal["baseline", "bm25", "hybrid", "rerank", "agent"]


class ErrorDetail(BaseModel):
    code: str
    message: str


class ErrorEnvelope(BaseModel):
    error: ErrorDetail
    requestId: str


class HealthResponse(BaseModel):
    status: Literal["ok"]
    version: str
    mode: Literal["catalogue_workflow"]
    llmEnabled: bool
    generationEnabled: Literal[False]


class ReadinessChecks(BaseModel):
    catalogue: Literal["up", "down", "busy"]


class ReadinessResponse(BaseModel):
    status: Literal["ok", "unavailable"]
    service: Literal["agent"] = "agent"
    version: str
    checks: ReadinessChecks


class CapabilitiesResponse(BaseModel):
    version: str
    defaultStrategy: Literal["baseline"] = "baseline"
    strategies: list[Strategy]
    planner: Literal["policy", "llm"]
    llmConfigured: bool
    denseRetrieval: Literal[False] = False
    reranker: Literal["feature"] = "feature"
    metadataOnly: Literal[True] = True
    maxToolCalls: Literal[8] = 8
    maxModelCalls: Literal[3] = 3


class RecommendationRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    query: str = Field(min_length=1, max_length=500)
    category: Category | None = None
    entityId: str | None = Field(default=None, pattern=r"^[a-z0-9][a-z0-9-]{0,119}$")
    chineseOnly: bool = False
    excludeWorkIds: list[str] = Field(default_factory=list, max_length=500)
    limit: int = Field(default=3, ge=1, le=5)
    strategy: Strategy = "baseline"

    @field_validator("query")
    @classmethod
    def strip_query(cls, value: str) -> str:
        result = value.strip()
        if not result:
            raise ValueError("查询不能为空")
        return result

    @field_validator("excludeWorkIds")
    @classmethod
    def validate_exclusions(cls, value: list[str]) -> list[str]:
        import re

        if any(not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,119}", item) for item in value):
            raise ValueError("作品 ID 格式错误")
        return list(dict.fromkeys(value))


class Step(BaseModel):
    name: str
    status: Literal["completed", "skipped"]


class RetrievalScores(BaseModel):
    channels: list[str] = Field(max_length=8)
    bm25Score: float = Field(ge=0, allow_inf_nan=False)
    rrfScore: float = Field(ge=0, allow_inf_nan=False)
    featureScore: float = Field(ge=0, allow_inf_nan=False)


class Execution(BaseModel):
    planner: Literal["fixed", "policy", "llm"] = "fixed"
    modelCalls: int = Field(default=0, ge=0, le=3)
    retrievals: list[str] = Field(default_factory=list, max_length=8)
    stopReason: Literal["completed", "no_match", "clarification", "budget", "provider_error"] = (
        "completed"
    )
    corpusRevision: str | None = Field(default=None, pattern=r"^[a-f0-9]{64}$")
    candidateCount: int = Field(default=0, ge=0, le=500)
    vectorUsed: Literal[False] = False
    reranker: Literal["none", "feature"] = "none"


class TraceEvent(BaseModel):
    sequence: int = Field(ge=1, le=32)
    action: str = Field(min_length=1, max_length=64)
    status: Literal["completed", "skipped", "blocked"]
    detail: str = Field(min_length=1, max_length=1000)
    elapsedMs: int = Field(ge=0, le=60000)


class RecommendationItem(BaseModel):
    work: dict[str, Any]
    reason: str
    evidenceIds: list[str]
    retrieval: RetrievalScores | None = None


class RecommendationResponse(BaseModel):
    runId: str
    mode: Literal["catalogue_workflow", "hybrid_retrieval", "adaptive_catalogue"] = (
        "catalogue_workflow"
    )
    query: str
    constraints: dict[str, Any]
    items: list[RecommendationItem]
    steps: list[Step]
    warnings: list[str]
    elapsedMs: int
    toolCalls: int
    strategy: Strategy = "baseline"
    execution: Execution = Field(default_factory=Execution)
    trace: list[TraceEvent] = Field(default_factory=list, max_length=32)


class StreamTraceFrame(BaseModel):
    """One completed real graph node, without internal state or model text."""

    model_config = ConfigDict(extra="forbid")
    type: Literal["trace"] = "trace"
    trace: TraceEvent


class StreamResultFrame(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["result"] = "result"
    result: RecommendationResponse


class StreamErrorDetail(BaseModel):
    model_config = ConfigDict(extra="forbid")
    code: Literal[
        "CATALOGUE_UNAVAILABLE",
        "WORKFLOW_TIMEOUT",
        "TOOL_BUDGET_EXCEEDED",
        "WORKFLOW_FAILED",
        "RESULT_TOO_LARGE",
    ]
    message: str = Field(min_length=1, max_length=200)


class StreamErrorFrame(BaseModel):
    model_config = ConfigDict(extra="forbid")
    type: Literal["error"] = "error"
    error: StreamErrorDetail


RecommendationStreamFrame = Annotated[
    StreamTraceFrame | StreamResultFrame | StreamErrorFrame, Field(discriminator="type")
]
