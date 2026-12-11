import asyncio
import re
import time
import unicodedata
from collections.abc import Awaitable, Callable
from contextlib import aclosing
from typing import Any, TypedDict
from uuid import uuid4

import httpx
from langgraph.graph import END, START, StateGraph

from .catalogue import CatalogueTools, CatalogueUnavailable
from .models import RecommendationRequest, RecommendationResponse, TraceEvent
from .planner import ACTIONS, ModelPlanner, PlannerUnavailable
from .retrieval import retrieve, validate_snapshot

CATEGORY_NAMES = {"fantasy": "中古战锤", "aos": "Age of Sigmar", "30k": "30K", "40k": "40K"}
CATEGORY_PATTERNS = {
    "fantasy": ("中古", "warhammer fantasy", "the old world"),
    "aos": ("aos", "age of sigmar", "西格玛时代", "西格玛纪元"),
    "30k": ("30k", "30 k", "horus heresy", "荷鲁斯之乱"),
    "40k": ("40k", "40 k", "warhammer 40000", "战锤40000"),
}


def normalized(value: str) -> str:
    return unicodedata.normalize("NFKC", value).casefold().strip()


def includes_name(query: str, alias: str) -> bool:
    alias = normalized(alias)
    if not alias:
        return False
    # Short Latin aliases are token matches: "aos" must not match "chaos".
    if re.fullmatch(r"[a-z0-9 ]+", alias):
        return re.search(r"(?<![a-z0-9])" + re.escape(alias) + r"(?![a-z0-9])", query) is not None
    return alias in query


class RunState(TypedDict, total=False):
    request: RecommendationRequest
    tools: CatalogueTools
    constraints: dict[str, Any]
    entity: dict[str, Any] | None
    keywords: str
    candidates: list[dict[str, Any]]
    items: list[dict[str, Any]]
    steps: list[dict[str, str]]
    warnings: list[str]
    stop: bool
    snapshot: dict[str, Any]
    trace: list[dict[str, Any]]
    retrieval_items: list[dict[str, Any]]
    actions: list[str]
    action: str
    model_calls: int
    candidate_count: int
    stop_reason: str


def add_step(state: RunState, name: str, status: str = "completed") -> list[dict[str, str]]:
    return [*state.get("steps", []), {"name": name, "status": status}]


async def parse_constraints(state: RunState) -> dict[str, Any]:
    request = state["request"]
    query = normalized(request.query)
    found = [
        key
        for key, names in CATEGORY_PATTERNS.items()
        if any(includes_name(query, x) for x in names)
    ]
    warnings = []
    stop = False
    category = request.category
    if len(found) > 1:
        warnings.append("检测到多个世界分类，请选择一个分类后再检索。")
        stop = True
    elif found:
        if category and category != found[0]:
            warnings.append("描述中的分类与筛选项冲突，请统一分类后重试。")
            stop = True
        else:
            category = found[0]
    chinese = request.chineseOnly or bool(
        re.search(
            r"(?:只要|只看|只推荐|仅看|必须有|需要|有).{0,5}(?:中文(?:版|版本|译本)?|中译本)", query
        )
    )
    if not request.chineseOnly and re.search(r"(?:不限|不要求|不需要).{0,4}中文", query):
        chinese = False
    limit = request.limit
    quantity = re.search(
        r"(?:最多|不超过|至多|只要|仅要|推荐|给我)\s*([一二两三四五六七八九十\d]+)\s*(?:本|部)",
        query,
    )
    if quantity:
        number = quantity[1]
        amount = (
            int(number)
            if number.isdigit()
            else {
                "一": 1,
                "二": 2,
                "两": 2,
                "三": 3,
                "四": 4,
                "五": 5,
                "六": 6,
                "七": 7,
                "八": 8,
                "九": 9,
                "十": 10,
            }.get(number)
        )
        if amount is None or amount < 1:
            warnings.append("请使用正整数指定阅读数量。")
            stop = True
        else:
            limit = min(limit, amount)
    # Unsupported negative constraints must not be discarded when an entity matches.
    negative_text = re.sub(r"(?:不要|别|不想).{0,4}剧透", "", query)
    if request.excludeWorkIds:
        negative_text = negative_text.replace("排除已读", "").replace("排除已经读过的", "")
    if re.search(
        r"不要|别推荐|不想看|不看|不读|排除|不包含|不包括|已经读过|已经看过|已读过", negative_text
    ):
        warnings.append(
            "描述含有排除或否定条件。当前版本请用已读作品排除功能，并明确一个希望了解的对象后重试。"
        )
        stop = True
    constraints = {
        "category": category,
        "entityId": request.entityId,
        "chineseOnly": chinese,
        "excludeWorkIds": request.excludeWorkIds,
        "limit": limit,
        "spoilerPolicy": "bibliographic_only",
    }
    if any(word in query for word in ("顺序", "路线", "前置", "时间线")):
        warnings.append("当前版本提供书目关联推荐；跨作品阅读依赖与完整路线尚未上线。")
    return {
        "constraints": constraints,
        "warnings": warnings,
        "stop": stop,
        "steps": add_step(state, "理解筛选条件"),
    }


async def resolve_entity(state: RunState) -> dict[str, Any]:
    if state.get("stop"):
        return {"entity": None, "steps": add_step(state, "核对人物与派系", "skipped")}
    constraints = dict(state["constraints"])
    params = {"category": constraints["category"]} if constraints["category"] else {}
    if "snapshot" in state:
        entities = [
            entity
            for entity in state["snapshot"]["entities"]
            if not constraints["category"] or constraints["category"] in entity["categories"]
        ]
    else:
        response = await state["tools"].get("/api/v1/entities", params)
        entities = response["items"]
    query = normalized(state["request"].query)
    if constraints["entityId"]:
        matches = [entity for entity in entities if entity.get("id") == constraints["entityId"]]
    else:
        matches = [
            entity
            for entity in entities
            if any(
                includes_name(query, str(alias))
                for alias in [
                    entity.get("name", ""),
                    entity.get("englishName", ""),
                    *entity.get("aliases", []),
                ]
            )
        ]
    warnings = list(state["warnings"])
    if not matches and constraints["entityId"]:
        warnings.append("指定人物或派系不在当前分类中，或尚未收录。")
        return {
            "entity": None,
            "stop": True,
            "warnings": warnings,
            "steps": add_step(state, "核对人物与派系"),
        }
    if len(matches) > 1:
        names = "、".join(str(entity.get("name", entity.get("id"))) for entity in matches)
        warnings.append(f"识别到多个对象（{names}），请通过人物／派系筛选明确本次目标。")
        return {
            "entity": None,
            "stop": True,
            "warnings": warnings,
            "steps": add_step(state, "核对人物与派系"),
        }
    entity = matches[0] if matches else None
    if entity:
        constraints["entityId"] = entity["id"]
    if (
        "snapshot" in state
        and not entity
        and not constraints["category"]
        and not search_keywords(state["request"].query)
    ):
        return {
            "entity": None,
            "constraints": constraints,
            "stop": True,
            "warnings": [*warnings, "请指定分类、人物／派系或作品名称。"],
            "steps": add_step(state, "核对人物与派系"),
        }
    return {
        "entity": entity,
        "constraints": constraints,
        "steps": add_step(state, "核对人物与派系"),
    }


def search_keywords(query: str) -> str:
    text = normalized(query)
    for names in CATEGORY_PATTERNS.values():
        for name in sorted(names, key=len, reverse=True):
            if re.fullmatch(r"[a-z0-9 ]+", name):
                text = re.sub(r"(?<![a-z0-9])" + re.escape(name) + r"(?![a-z0-9])", " ", text)
            else:
                text = text.replace(name, " ")
    for phrase in (
        "已核实的中文版本",
        "已核实中文版",
        "有中文版",
        "只要中文版",
        "中文译本",
        "不剧透",
        "不要剧透",
        "相关的小说",
        "相关小说",
        "相关作品",
        "想了解",
        "我想看",
        "请推荐",
        "帮我推荐",
        "推荐",
        "小说",
        "作品",
        "故事",
        "最多三本",
        "最多3本",
    ):
        text = text.replace(phrase, " ")
    text = re.sub(r"[，。！？,!?;；：:]+", " ", text)
    return " ".join(text.split()).strip(" 的")[:200]


async def search_catalogue(state: RunState) -> dict[str, Any]:
    if state.get("stop"):
        return {"candidates": [], "steps": add_step(state, "检索作品与译本", "skipped")}
    constraints = state["constraints"]
    keywords = "" if state.get("entity") else search_keywords(state["request"].query)
    params: dict[str, Any] = {
        "limit": 100,
        "offset": 0,
        "chineseOnly": str(constraints["chineseOnly"]).lower(),
    }
    for name, value in (
        ("category", constraints["category"]),
        ("entity", constraints["entityId"]),
        ("q", keywords),
    ):
        if value:
            params[name] = value
    # Empty, unrecognised natural language must never turn into an unrestricted list.
    if not keywords and not constraints["category"] and not constraints["entityId"]:
        return {
            "candidates": [],
            "stop": True,
            "warnings": [*state["warnings"], "请指定分类、人物／派系或作品名称。"],
            "steps": add_step(state, "检索作品与译本", "skipped"),
        }
    result = await state["tools"].get("/api/v1/works", params)
    warnings = list(state["warnings"])
    if result.get("total", len(result["items"])) > 100:
        warnings.append("候选超过当前检索上限，请补充人物、派系或书名以缩小范围。")
    return {
        "candidates": result["items"],
        "warnings": warnings,
        "keywords": keywords,
        "steps": add_step(state, "检索作品与译本"),
    }


async def rank_and_verify(state: RunState) -> dict[str, Any]:
    constraints = state["constraints"]
    excluded = set(constraints["excludeWorkIds"])
    entity_id = constraints["entityId"]
    role_weight = {"protagonist": 3, "major_support": 2, "setting": 1}
    seen: set[str] = set()
    ranked = []
    discarded = 0
    for work in state.get("candidates", []):
        if not isinstance(work, dict):
            discarded += 1
            continue
        work_id = work.get("id")
        source_ids = work.get("sourceIds", [])
        if not isinstance(work_id, str) or not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,119}", work_id):
            discarded += 1
            continue
        if work_id in excluded or work_id in seen:
            continue
        if not source_ids or not work.get("title"):
            discarded += 1
            continue
        if constraints["category"] and work.get("category") != constraints["category"]:
            discarded += 1
            continue
        has_chinese = bool(work.get("verifiedChinese")) and any(
            edition.get("language") == "zh-CN"
            and edition.get("verification") == "verified"
            and bool(set(edition.get("sourceIds", [])) & set(source_ids))
            for edition in work.get("editions", [])
            if isinstance(edition, dict)
        )
        if constraints["chineseOnly"] and not has_chinese:
            discarded += 1
            continue
        relations = [
            relation
            for relation in work.get("entities", [])
            if relation.get("entityId") == entity_id
            and relation.get("reviewStatus") == "source_checked"
            and set(relation.get("evidenceIds", [])) & set(source_ids)
        ]
        if entity_id and not relations:
            discarded += 1
            continue
        score = max((role_weight.get(rel.get("role"), 0) for rel in relations), default=0)
        if normalized(work.get("title", "")) == normalized(state["request"].query):
            score += 10
        evidence = sorted(
            set(
                source_ids
                if not relations
                else [sid for rel in relations for sid in rel["evidenceIds"] if sid in source_ids]
            )
        )
        reasons = []
        if state.get("entity"):
            role = max(relations, key=lambda rel: role_weight.get(rel.get("role"), 0))["role"]
            label = {
                "protagonist": "主角关联",
                "major_support": "重要角色关联",
                "setting": "背景关联",
            }[role]
            reasons.append(f"{state['entity']['name']}：{label}，有书目来源支持")
        else:
            reasons.append("符合当前书名或分类检索条件")
        if has_chinese:
            reasons.append("存在已核实中文译本；站内全文尚未开放")
        seen.add(work_id)
        ranked.append(
            (score, work_id, {"work": work, "reason": "；".join(reasons), "evidenceIds": evidence})
        )
    ranked.sort(key=lambda row: (-row[0], row[1]))
    items = [row[2] for row in ranked[: constraints["limit"]]]
    warnings = list(state["warnings"])
    if discarded:
        warnings.append("部分候选未通过约束或来源检查，已从结果中排除。")
    if not items and not state.get("stop"):
        warnings.append("当前书目中没有同时满足这些条件的作品；未自动放宽筛选。")
    if 0 < len(items) < constraints["limit"]:
        warnings.append(f"当前仅找到 {len(items)} 部符合条件的作品。")
    return {"items": items, "warnings": warnings, "steps": add_step(state, "核验来源与约束")}


def trace_event(
    state: RunState, action: str, detail: str, started: float, status: str = "completed"
) -> list[dict[str, Any]]:
    trace = state.get("trace", [])
    return [
        *trace,
        {
            "sequence": len(trace) + 1,
            "action": action,
            "status": status,
            "detail": detail,
            "elapsedMs": min(60000, int((time.monotonic() - started) * 1000)),
        },
    ]


def traced_node(action: str, node):
    async def wrapped(state: RunState):
        started = time.monotonic()
        result = await node(state)
        steps = result.get("steps", [])
        status = steps[-1]["status"] if steps else "completed"
        details = {
            "parse_constraints": "已解析用户筛选条件。",
            "resolve_entity": "已核对目录中的人物与派系。",
            "catalogue_search": f"目录返回 {len(result.get('candidates', []))} 个候选。",
            "verify": f"最终 {len(result.get('items', []))} 部作品通过来源与约束核验。",
            "load_snapshot": "已读取并验证本次检索的完整书目快照。",
        }
        detail = "前置条件要求澄清，本步骤已跳过。" if status == "skipped" else details[action]
        result["trace"] = trace_event(state, action, detail, started, status)
        return result

    return wrapped


def build_graph():
    graph = StateGraph(RunState)
    graph.add_node("parse", traced_node("parse_constraints", parse_constraints))
    graph.add_node("resolve", traced_node("resolve_entity", resolve_entity))
    graph.add_node("search", traced_node("catalogue_search", search_catalogue))
    graph.add_node("verify", traced_node("verify", rank_and_verify))
    graph.add_edge(START, "parse")
    graph.add_edge("parse", "resolve")
    graph.add_edge("resolve", "search")
    graph.add_edge("search", "verify")
    graph.add_edge("verify", END)
    return graph.compile()


async def verify_retrieval(state: RunState) -> dict[str, Any]:
    # Reapply evidence/constraint verification independently of scoring and the planner.
    # Preserve the retrieval ordering; the legacy baseline scorer must not reorder it.
    proposed = state.get("retrieval_items", []) if not state.get("stop") else []
    catalogue = {work["id"]: work for work in state.get("snapshot", {}).get("works", [])}
    items = [
        item
        for item in proposed
        if item.get("work", {}).get("id") in catalogue
        and item["work"] == catalogue[item["work"]["id"]]
    ]
    check_state = {
        **state,
        "candidates": [item["work"] for item in items],
        "constraints": {**state["constraints"], "limit": max(1, len(items))},
    }
    checked = await rank_and_verify(check_state)
    valid = {item["work"]["id"]: item for item in checked["items"]}
    verified = []
    seen = set()
    for item in items:
        work_id = item["work"]["id"]
        if work_id in valid and work_id not in seen:
            seen.add(work_id)
            verified.append({**item, "evidenceIds": valid[work_id]["evidenceIds"]})
    verified = verified[: state["constraints"]["limit"]]
    warnings = list(state["warnings"])
    if len(valid) != len(proposed):
        warnings.append("部分候选未通过约束或来源检查，已从结果中排除。")
    if not verified and not state.get("stop"):
        warnings.append("当前书目中没有同时满足这些条件的作品；未自动放宽筛选。")
    if 0 < len(verified) < state["constraints"]["limit"]:
        warnings.append(f"当前仅找到 {len(verified)} 部符合条件的作品。")
    return {"items": verified, "warnings": warnings, "steps": add_step(state, "核验来源与约束")}


def policy_action(state: RunState) -> str:
    """An explicit conditional rule policy, not a model-driven planner."""
    actions = state.get("actions", [])
    count = state.get("candidate_count", 0)
    if not actions:
        return "search_bm25"
    if count < state["constraints"]["limit"] and "search_hybrid" not in actions:
        return "search_hybrid"
    if count > 1 and "rerank" not in actions:
        return "rerank"
    return "finish"


def build_retrieval_graph(planner: ModelPlanner | None, run_cpu):
    async def load_snapshot(state: RunState) -> dict[str, Any]:
        snapshot = await state["tools"].get("/api/v1/catalog/snapshot")
        await run_cpu(validate_snapshot, snapshot)
        return {"snapshot": snapshot, "steps": add_step(state, "读取完整书目快照")}

    async def decide(state: RunState) -> dict[str, Any]:
        started = time.monotonic()
        calls = state.get("model_calls", 0)
        if planner is not None and calls >= 3:
            return {
                "action": "finish",
                "stop_reason": "budget",
                "warnings": [*state["warnings"], "已达到 3 次模型调用预算，返回已核验的当前结果。"],
                "trace": trace_event(
                    state, "planner_budget", "模型调用预算已用完。", started, "blocked"
                ),
            }
        try:
            if planner is None:
                action = policy_action(state)
            else:
                calls += 1
                action = await planner.choose(
                    state["request"].query,
                    {
                        "candidateCount": state.get("candidate_count", 0),
                        "desiredCount": state["constraints"]["limit"],
                        "actions": state.get("actions", []),
                        "lastAction": state.get("actions", [])[-1]
                        if state.get("actions")
                        else None,
                    },
                )
            prior = state.get("actions", [])
            illegal = (
                action not in ACTIONS
                or action in prior
                or action in {"rerank", "finish"}
                and not prior
                or action == "search_bm25"
                and bool(prior)
                or action == "search_hybrid"
                and "rerank" in prior
            )
            if illegal:
                raise PlannerUnavailable("Invalid planner action")
        except PlannerUnavailable:
            return {
                "action": "finish",
                "stop": True,
                "stop_reason": "provider_error",
                "model_calls": calls,
                "retrieval_items": [],
                "warnings": [
                    *state["warnings"],
                    "模型规划未能返回有效动作，本次推荐已停止；可选择固定检索策略重试。",
                ],
                "trace": trace_event(
                    state, "planner", "规划响应不可用或动作不符合执行规则。", started, "blocked"
                ),
            }
        update: dict[str, Any] = {
            "action": action,
            "model_calls": calls,
            "trace": trace_event(
                state,
                "plan_action",
                f"{'规则策略' if planner is None else '模型规划'}选择动作：{action}。",
                started,
            ),
        }
        if action == "clarify":
            update.update(
                stop=True,
                stop_reason="clarification",
                retrieval_items=[],
                warnings=[*state["warnings"], "请补充一个明确的分类、人物／派系或书名后重试。"],
            )
        return update

    async def search(state: RunState) -> dict[str, Any]:
        started = time.monotonic()
        strategy = state["request"].strategy
        action = (
            state["action"]
            if strategy == "agent"
            else {
                "bm25": "search_bm25",
                "hybrid": "search_hybrid",
                "rerank": "rerank",
            }[strategy]
        )
        method = {"search_bm25": "bm25", "search_hybrid": "hybrid", "rerank": "rerank"}[action]
        items = await run_cpu(
            retrieve, state["snapshot"], state["request"].query, state["constraints"], method
        )
        return {
            "retrieval_items": items,
            "candidate_count": len(items),
            "actions": [*state.get("actions", []), action],
            "steps": add_step(
                state,
                {"bm25": "词法检索", "hybrid": "融合关系与词法检索", "rerank": "特征重排"}[method],
            ),
            "trace": trace_event(
                state,
                action,
                f"本地书目检索得到 {len(items)} 个满足硬约束的候选；未调用向量或生成模型。",
                started,
            ),
        }

    graph = StateGraph(RunState)
    graph.add_node("parse", traced_node("parse_constraints", parse_constraints))
    graph.add_node("snapshot", traced_node("load_snapshot", load_snapshot))
    graph.add_node("resolve", traced_node("resolve_entity", resolve_entity))
    graph.add_node("decide", decide)
    graph.add_node("search", search)
    graph.add_node("verify", traced_node("verify", verify_retrieval))
    graph.add_edge(START, "parse")
    graph.add_conditional_edges(
        "parse", lambda state: "verify" if state.get("stop") else "snapshot"
    )
    graph.add_edge("snapshot", "resolve")
    graph.add_conditional_edges(
        "resolve",
        lambda state: (
            "verify"
            if state.get("stop")
            else ("decide" if state["request"].strategy == "agent" else "search")
        ),
    )
    graph.add_conditional_edges(
        "decide", lambda state: "verify" if state["action"] in {"finish", "clarify"} else "search"
    )
    graph.add_conditional_edges(
        "search", lambda state: "decide" if state["request"].strategy == "agent" else "verify"
    )
    graph.add_edge("verify", END)
    return graph.compile()


class RecommendationWorkflow:
    def __init__(
        self,
        client: httpx.AsyncClient,
        timeout_seconds: float = 12,
        planner: ModelPlanner | None = None,
    ):
        self.client = client
        self.timeout_seconds = timeout_seconds
        self.planner = planner
        self._cpu_slots = asyncio.Semaphore(2)
        self._cpu_tasks: set[asyncio.Task] = set()
        self.graph = build_graph()
        self.retrieval_graph = build_retrieval_graph(planner, self._run_cpu)

    async def _run_cpu(self, function, *args):
        # Never block the HTTP event loop on catalogue scoring. A timed-out caller
        # stops waiting, but a running worker retains its slot until it really exits.
        # This bounds outstanding work even if clients repeatedly cancel/retry.
        await self._cpu_slots.acquire()
        try:
            task = asyncio.create_task(asyncio.to_thread(function, *args))
        except BaseException:
            self._cpu_slots.release()
            raise
        self._cpu_tasks.add(task)

        def finished(completed):
            self._cpu_tasks.discard(completed)
            self._cpu_slots.release()
            if not completed.cancelled():
                completed.exception()  # Consume failures after an abandoned request.

        task.add_done_callback(finished)
        return await asyncio.shield(task)

    async def run(
        self,
        request: RecommendationRequest,
        *,
        on_trace: Callable[[TraceEvent], Awaitable[None]] | None = None,
    ) -> RecommendationResponse:
        started = time.monotonic()
        tools = CatalogueTools(self.client, max_calls=8)
        async with asyncio.timeout(self.timeout_seconds):
            graph = self.graph if request.strategy == "baseline" else self.retrieval_graph
            initial = {
                "request": request,
                "tools": tools,
                "steps": [],
                "warnings": [],
                "trace": [],
                "actions": [],
                "model_calls": 0,
            }
            if on_trace is None:
                result = await graph.ainvoke(initial, config={"recursion_limit": 24})
            else:
                # Values arrive after each actual node has committed its state.
                # Never run a second graph or reconstruct progress from the final
                # result. Backpressure and observation are within this same budget.
                emitted: list[TraceEvent] = []
                result = initial
                async with aclosing(
                    graph.astream(initial, config={"recursion_limit": 24}, stream_mode="values")
                ) as updates:
                    async for result in updates:
                        trace = [TraceEvent.model_validate(item) for item in result["trace"]]
                        if len(trace) > 32 or trace[: len(emitted)] != emitted:
                            raise ValueError("Invalid execution trace")
                        for event in trace[len(emitted) :]:
                            if event.sequence != len(emitted) + 1:
                                raise ValueError("Non-contiguous execution trace")
                            await on_trace(event)
                            emitted.append(event)
        if time.monotonic() - started >= self.timeout_seconds:
            raise TimeoutError("Workflow deadline exceeded")
        baseline = request.strategy == "baseline"
        candidate_count = (
            len(result.get("candidates", [])) if baseline else result.get("candidate_count", 0)
        )
        if candidate_count > 500:
            raise CatalogueUnavailable("Catalogue candidate limit exceeded")
        actions = result.get("actions", [])
        if baseline and any(
            event["action"] == "catalogue_search" and event["status"] == "completed"
            for event in result["trace"]
        ):
            actions = ["catalogue_search"]
        stop_reason = result.get("stop_reason") or (
            "clarification"
            if result.get("stop")
            else "completed"
            if result["items"]
            else "no_match"
        )
        return RecommendationResponse(
            runId=str(uuid4()),
            query=request.query,
            constraints=result["constraints"],
            items=result["items"],
            steps=result["steps"],
            warnings=result["warnings"],
            elapsedMs=int((time.monotonic() - started) * 1000),
            toolCalls=tools.calls,
            strategy=request.strategy,
            mode="catalogue_workflow"
            if baseline
            else ("adaptive_catalogue" if request.strategy == "agent" else "hybrid_retrieval"),
            execution={
                "planner": ("llm" if self.planner is not None else "policy")
                if request.strategy == "agent"
                else "fixed",
                "modelCalls": result.get("model_calls", 0),
                "retrievals": actions,
                "stopReason": stop_reason,
                "corpusRevision": result.get("snapshot", {}).get("revision"),
                "candidateCount": candidate_count,
                "vectorUsed": False,
                "reranker": "feature" if "rerank" in actions else "none",
            },
            trace=result["trace"],
        )
