"""Local bibliographic retrieval; no embedding, source fetch or model execution.

BM25 uses k1=1.2, b=0.75 and one occurrence of each distinct query token.
RRF uses 1/(60 + rank), with one-based ranks and equal channel weights.
Feature reranking uses 10*exact_title_or_alias + 2*entity_role + token_coverage.
Role values are protagonist=3, major_support=2 and setting=1. These fixed,
interpretable features are not probabilities and are not a learned reranker.
All ties end in stable work-ID ordering; candidates are capped at 100.
"""

from __future__ import annotations

import json
import math
import re
import unicodedata
from collections import Counter
from datetime import date
from typing import Any, NamedTuple
from urllib.parse import urlsplit

from .catalogue import CatalogueUnavailable

BM25_K1 = 1.2
BM25_B = 0.75
RRF_CONSTANT = 60
MAX_CANDIDATES = 100
MAX_SNAPSHOT_BYTES = 4 * 1024 * 1024
CATEGORIES = frozenset({"fantasy", "aos", "30k", "40k"})
ROLE_WEIGHTS = {"protagonist": 3, "major_support": 2, "setting": 1}
_ID = re.compile(r"[a-z0-9][a-z0-9-]{0,119}\Z")
_TOKENS = re.compile(r"[a-z0-9]+|[\u3400-\u4dbf\u4e00-\u9fff]+")
_LATIN_STOP = frozenset({"a", "an", "and", "the", "of", "in", "on", "to", "for", "with"})
_CATEGORY_NAMES = (
    "warhammer fantasy",
    "warhammer 40000",
    "age of sigmar",
    "the old world",
    "horus heresy",
    "西格玛时代",
    "西格玛纪元",
    "中古战锤",
    "战锤40000",
    "荷鲁斯之乱",
    "30 k",
    "40 k",
    "30k",
    "40k",
    "aos",
    "中古",
)
_QUERY_PHRASES = (
    "已核实的中文版本",
    "已核实中文译本",
    "已核实中文版",
    "已核实中文版本",
    "不需要中文版",
    "不要求中文版",
    "不需要中文",
    "不要求中文",
    "不限中文",
    "只要中文版本",
    "只要中文译本",
    "只要中文版",
    "只看中文版",
    "仅看中文版",
    "必须有中文版",
    "需要中文版",
    "有中文版",
    "只要中文",
    "只看中文",
    "仅看中文",
    "必须有中文",
    "需要中文",
    "有中文",
    "中文译本",
    "中译本",
    "排除已经读过的",
    "排除已读",
    "不要剧透",
    "不想被剧透",
    "不剧透",
    "我想从",
    "开始读起",
    "请帮我推荐",
    "帮我推荐",
    "请推荐",
    "想了解",
    "我想看",
    "相关的小说",
    "相关小说",
    "相关作品",
    "有关",
    "关于",
    "相关",
    "推荐",
    "小说",
    "作品",
    "故事",
    "阅读",
    "入门",
    "看看",
    "读起",
    "我想",
    "给我",
)
_WORK_FIELDS = frozenset(
    {
        "id",
        "title",
        "chineseTitle",
        "chineseTitleStatus",
        "category",
        "author",
        "series",
        "sequence",
        "kind",
        "year",
        "intro",
        "introStatus",
        "aliases",
        "verifiedChinese",
        "siteReadable",
        "sourceIds",
        "entities",
        "editions",
    }
)


def _require(condition: bool) -> None:
    if not condition:
        raise CatalogueUnavailable("Invalid catalogue snapshot")


def _text(value: Any, maximum: int, *, nullable: bool = False, blank: bool = False) -> bool:
    return (nullable and value is None) or (
        isinstance(value, str) and len(value) <= maximum and (blank or bool(value.strip()))
    )


def _identifier(value: Any) -> bool:
    return isinstance(value, str) and _ID.fullmatch(value) is not None


def _strings(value: Any, maximum: int, length: int, *, minimum: int = 0) -> bool:
    return (
        isinstance(value, list)
        and minimum <= len(value) <= maximum
        and all(_text(item, length) for item in value)
        and len(set(value)) == len(value)
    )


def _refs(value: Any, allowed: set[str], maximum: int = 100) -> bool:
    return _strings(value, maximum, 120, minimum=1) and set(value) <= allowed


def _https(value: Any) -> bool:
    if not _text(value, 2048):
        return False
    try:
        url = urlsplit(value)
        return (
            url.scheme == "https"
            and bool(url.hostname)
            and url.username is None
            and url.password is None
            and url.port in (None, 443)
        )
    except (ValueError, TypeError):
        return False


def _unique(items: Any, maximum: int) -> dict[str, dict]:
    _require(isinstance(items, list) and len(items) <= maximum)
    result = {}
    for item in items:
        _require(isinstance(item, dict) and _identifier(item.get("id")))
        _require(item["id"] not in result)
        result[item["id"]] = item
    return result


def validate_snapshot(snapshot: dict) -> None:
    """Fail closed on incomplete, untrusted or internally inconsistent metadata.

    Validation does not infer permission from a source ID. Each work's sources
    must explicitly permit metadata processing. Other permission flags are
    validated as booleans but never used to enable embedding or generation.
    """
    try:
        _validate_snapshot(snapshot)
    except CatalogueUnavailable:
        raise
    except (KeyError, TypeError, ValueError, OverflowError, RecursionError):
        # Never include upstream strings or a document's contents in errors.
        raise CatalogueUnavailable("Invalid catalogue snapshot") from None


def _validate_snapshot(snapshot: dict) -> None:
    _require(isinstance(snapshot, dict))
    _require(snapshot.get("complete") is True)
    _require(
        isinstance(snapshot.get("revision"), str)
        and re.fullmatch(r"[a-f0-9]{64}", snapshot["revision"]) is not None
    )
    _require(_text(snapshot.get("datasetVersion"), 100))
    _require(type(snapshot.get("total")) is int and 0 <= snapshot["total"] <= 500)
    # Bound synthetic/direct callers too; the network client independently bounds raw bytes.
    serialized = json.dumps(snapshot, ensure_ascii=False, allow_nan=False, separators=(",", ":"))
    _require(len(serialized.encode("utf-8")) <= MAX_SNAPSHOT_BYTES)
    works = _unique(snapshot.get("works"), 500)
    entities = _unique(snapshot.get("entities"), 500)
    sources = _unique(snapshot.get("sources"), 2000)
    _require(snapshot["total"] == len(works))

    for source in sources.values():
        _require(_text(source.get("title"), 500) and _https(source.get("url")))
        _require(source.get("sourceType") in {"publisher", "official", "authorized_retailer"})
        checked = source.get("checkedAt")
        _require(
            isinstance(checked, str) and re.fullmatch(r"\d{4}-\d{2}-\d{2}", checked) is not None
        )
        date.fromisoformat(checked)
        permissions = source.get("permissions")
        _require(
            isinstance(permissions, dict)
            and set(permissions) == {"metadata", "embedding", "llmContext", "fullText"}
        )
        _require(all(type(flag) is bool for flag in permissions.values()))
        _require(_text(source.get("notes"), 2000, nullable=True, blank=True))

    for entity in entities.values():
        _require(_text(entity.get("name"), 200) and _text(entity.get("englishName"), 200))
        _require(entity.get("type") in {"character", "faction"})
        _require(_strings(entity.get("aliases"), 50, 200))
        _require(
            _strings(entity.get("categories"), 4, 16, minimum=1)
            and set(entity["categories"]) <= CATEGORIES
        )

    edition_ids: set[str] = set()
    for work in works.values():
        _require(set(work) == _WORK_FIELDS)
        _require(_text(work.get("title"), 300) and _text(work.get("author"), 300))
        _require(_text(work.get("chineseTitle"), 300, nullable=True, blank=True))
        title_status = work.get("chineseTitleStatus")
        _require(title_status in {"official", "working", "none"})
        _require(
            work["chineseTitle"] is None
            if title_status == "none"
            else _text(work["chineseTitle"], 300)
        )
        _require(work.get("category") in CATEGORIES)
        _require(_text(work.get("series"), 300, nullable=True, blank=True))
        sequence = work.get("sequence")
        _require(
            sequence is None
            or type(sequence) in (int, float)
            and math.isfinite(sequence)
            and sequence >= 0
        )
        _require(work.get("kind") in {"novel", "novella", "anthology", "omnibus"})
        year = work.get("year")
        _require(year is None or type(year) is int and 1900 <= year <= 2100)
        _require(_text(work.get("intro"), 1200) and work.get("introStatus") == "bibliographic")
        _require(_strings(work.get("aliases"), 50, 300))
        _require(type(work.get("verifiedChinese")) is bool and work.get("siteReadable") is False)
        _require(_refs(work.get("sourceIds"), set(sources)))
        source_ids = set(work["sourceIds"])
        _require(all(sources[sid]["permissions"]["metadata"] is True for sid in source_ids))
        relations = work.get("entities")
        _require(isinstance(relations, list) and len(relations) <= 50)
        related = set()
        for relation in relations:
            _require(isinstance(relation, dict))
            eid = relation.get("entityId")
            _require(_identifier(eid) and eid in entities and eid not in related)
            related.add(eid)
            _require(work["category"] in entities[eid]["categories"])
            _require(
                relation.get("role") in ROLE_WEIGHTS
                and relation.get("reviewStatus") == "source_checked"
            )
            _require(_refs(relation.get("evidenceIds"), source_ids))
            _require(
                set(relation)
                <= {
                    "entityId",
                    "role",
                    "reviewStatus",
                    "evidenceIds",
                    "name",
                    "englishName",
                    "type",
                }
            )
            for display in ("name", "englishName", "type"):
                _require(display not in relation or relation[display] == entities[eid][display])

        editions = work.get("editions")
        _require(isinstance(editions, list) and len(editions) <= 30)
        verified_chinese = False
        for edition in editions:
            _require(isinstance(edition, dict) and _identifier(edition.get("id")))
            _require(edition["id"] not in edition_ids)
            edition_ids.add(edition["id"])
            _require(_text(edition.get("title"), 500))
            _require(edition.get("language") in {"en", "zh-CN"})
            _require(edition.get("verification") in {"verified", "unverified"})
            _require(edition.get("access") in {"external", "unavailable"})
            for field in ("publisher", "translator"):
                _require(_text(edition.get(field), 300, nullable=True, blank=True))
            _require(_text(edition.get("isbn"), 30, nullable=True, blank=True))
            _require(edition.get("url") is None or _https(edition["url"]))
            _require(edition["access"] != "external" or edition.get("url") is not None)
            _require(_refs(edition.get("sourceIds"), source_ids))
            verified_chinese |= (
                edition["language"] == "zh-CN" and edition["verification"] == "verified"
            )
        _require(work["verifiedChinese"] == verified_chinese)
        _require(title_status != "official" or verified_chinese)


def normalized(value: str) -> str:
    return unicodedata.normalize("NFKC", value).casefold().strip()


def tokenize(value: str) -> list[str]:
    """Latin words and overlapping CJK bigrams; single-character CJK stays literal.

    This is lexical tokenization, not semantic encoding. Chinese bigrams avoid
    depending on a downloaded tokenizer/model or learned corpus vocabulary.
    """
    result = []
    for piece in _TOKENS.findall(normalized(value)):
        if re.fullmatch(r"[a-z0-9]+", piece):
            if piece not in _LATIN_STOP:
                result.append(piece)
        elif len(piece) == 1:
            result.append(piece)
        else:
            result.extend(piece[index : index + 2] for index in range(len(piece) - 1))
    return result


def _content_query(query: str) -> str:
    text = normalized(query)
    for name in _CATEGORY_NAMES:
        if re.fullmatch(r"[a-z0-9 ]+", name):
            text = re.sub(r"(?<![a-z0-9])" + re.escape(name) + r"(?![a-z0-9])", " ", text)
        else:
            text = text.replace(name, " ")
    text = re.sub(
        r"(?:最多|不超过|至多|只要|仅要|推荐|给我)\s*[一二两三四五六七八九十\d]+\s*(?:本|部)",
        " ",
        text,
    )
    for phrase in _QUERY_PHRASES:
        text = text.replace(phrase, " ")
    text = re.sub(
        r"\b(?:please|recommend|books?|novels?|stories|about|want|read|me|i)\b", " ", text
    )
    text = re.sub(r"[，。！？,!?;；：:、]+", " ", text)
    return " ".join(text.split()).strip(" 的")


class _DocumentStats(NamedTuple):
    frequencies: Counter[str]
    length: int


def _metadata_stats(fields: list[str], query_tokens: set[str]) -> _DocumentStats:
    """Retain exact query frequencies and the complete lexical document length.

    BM25 and query coverage require no frequencies for other terms. Projecting
    once avoids copying a shared entity's full vocabulary into every work.
    """
    frequencies: Counter[str] = Counter()
    length = 0
    for value in fields:
        tokens = tokenize(value)
        length += len(tokens)
        frequencies.update(token for token in tokens if token in query_tokens)
    return _DocumentStats(frequencies, length)


def _document(
    work: dict, entities: dict[str, _DocumentStats], query_tokens: set[str]
) -> _DocumentStats:
    fields = [
        work["title"],
        work["chineseTitle"] or "",
        *work["aliases"],
        work["author"],
        work["series"] or "",
        work["intro"],
    ]
    # Boundaries are preserved; a CJK bigram cannot cross unrelated metadata fields.
    frequencies, length = _metadata_stats(fields, query_tokens)
    for relation in work["entities"]:
        entity = entities[relation["entityId"]]
        frequencies.update(entity.frequencies)
        length += entity.length
    return _DocumentStats(frequencies, length)


def _bm25_scores(
    documents: dict[str, Counter], query_tokens: set[str], *, lengths: dict[str, int] | None = None
) -> dict[str, float]:
    if not documents or not query_tokens:
        return {}
    if lengths is None:
        lengths = {wid: sum(tokens.values()) for wid, tokens in documents.items()}
    average = sum(lengths.values()) / len(lengths)
    if average == 0:
        return {}
    frequencies = {token: sum(token in doc for doc in documents.values()) for token in query_tokens}
    scores = {}
    for wid, doc in documents.items():
        score = 0.0
        for token in sorted(query_tokens):
            frequency = doc.get(token, 0)
            if not frequency:
                continue
            inverse = math.log(
                1 + (len(documents) - frequencies[token] + 0.5) / (frequencies[token] + 0.5)
            )
            norm = frequency + BM25_K1 * (1 - BM25_B + BM25_B * lengths[wid] / average)
            score += inverse * frequency * (BM25_K1 + 1) / norm
        if score > 0:
            scores[wid] = score
    return scores


def _constraint_scope(snapshot: dict, constraints: dict) -> list[dict]:
    category, entity_id = constraints.get("category"), constraints.get("entityId")
    if category is not None and (not isinstance(category, str) or category not in CATEGORIES):
        return []
    if entity_id is not None and not _identifier(entity_id):
        return []
    excluded = constraints.get("excludeWorkIds", [])
    if (
        not isinstance(excluded, list)
        or len(excluded) > 500
        or not all(_identifier(value) for value in excluded)
    ):
        return []
    if type(constraints.get("chineseOnly", False)) is not bool:
        return []
    excluded = set(excluded)
    return [
        work
        for work in snapshot["works"]
        if work["id"] not in excluded
        and (category is None or work["category"] == category)
        and (not constraints.get("chineseOnly") or work["verifiedChinese"])
        and (entity_id is None or any(rel["entityId"] == entity_id for rel in work["entities"]))
    ]


def retrieve(snapshot: dict, query: str, constraints: dict, strategy: str) -> list[dict]:
    """Return up to 100 verified candidates; the caller applies its requested limit.

    All hard filters run before scoring and fusion. The category channel is used
    only when recognized request syntax leaves no content terms. A contentful
    query with no explicit entity must have every non-stopword token supported
    somewhere in the hard-filtered corpus. This closed-vocabulary boundary does
    not claim semantic understanding or require all terms in the same work.
    """
    if strategy not in {"bm25", "hybrid", "rerank"}:
        raise ValueError("Unknown retrieval strategy")
    if (
        not isinstance(query, str)
        or not query.strip()
        or len(query) > 500
        or not isinstance(constraints, dict)
    ):
        raise ValueError("Invalid retrieval input")
    validate_snapshot(snapshot)
    eligible = _constraint_scope(snapshot, constraints)
    by_id = {work["id"]: work for work in eligible}
    entities = {entity["id"]: entity for entity in snapshot["entities"]}
    entity_id = constraints.get("entityId")
    content = _content_query(query)
    terms = set(tokenize(content))
    used_entities = {rel["entityId"] for work in eligible for rel in work["entities"]}
    entity_stats = {
        eid: _metadata_stats(
            [entities[eid]["name"], entities[eid]["englishName"], *entities[eid]["aliases"]],
            terms,
        )
        for eid in sorted(used_entities)
    }
    statistics = {work["id"]: _document(work, entity_stats, terms) for work in eligible}
    documents = {wid: stats.frequencies for wid, stats in statistics.items()}
    lengths = {wid: stats.length for wid, stats in statistics.items()}
    # Query projection preserves this membership test exactly: a query term is
    # present in the projected corpus iff it occurs in the full scoped corpus.
    # Never discard unsupported query terms to turn a partial match into a hit.
    supported = {token for document in documents.values() for token in document}
    if entity_id is None and not terms <= supported:
        return []
    lexical = _bm25_scores(documents, terms, lengths=lengths)
    role_scores = {
        work["id"]: max(
            (ROLE_WEIGHTS[rel["role"]] for rel in work["entities"] if rel["entityId"] == entity_id),
            default=0,
        )
        for work in eligible
    }
    channels = {"lexical": sorted(lexical, key=lambda wid: (-lexical[wid], wid))}
    if strategy != "bm25":
        if entity_id:
            channels["entity"] = sorted(by_id, key=lambda wid: (-role_scores[wid], wid))
        elif constraints.get("category") and not terms:
            channels["category"] = sorted(by_id)
    fused: dict[str, float] = {}
    memberships: dict[str, list[str]] = {}
    for channel, ranking in channels.items():
        for rank, wid in enumerate(ranking, 1):
            fused[wid] = fused.get(wid, 0.0) + 1.0 / (RRF_CONSTANT + rank)
            memberships.setdefault(wid, []).append(channel)
    if strategy == "bm25":
        ranking = channels["lexical"][:MAX_CANDIDATES]
    else:
        ranking = sorted(fused, key=lambda wid: (-fused[wid], wid))[:MAX_CANDIDATES]
    feature = {}
    if strategy == "rerank":
        queries = {normalized(query), normalized(content)} - {""}
        for wid in ranking:
            work = by_id[wid]
            names = {
                normalized(name)
                for name in [work["title"], work["chineseTitle"] or "", *work["aliases"]]
                if name
            }
            exact = bool(names & queries)
            coverage = len(terms & documents[wid].keys()) / len(terms) if terms else 0.0
            feature[wid] = 10.0 * exact + 2.0 * role_scores[wid] + coverage
        ranking.sort(key=lambda wid: (-feature[wid], -fused[wid], -lexical.get(wid, 0.0), wid))

    results = []
    for wid in ranking:
        work = by_id[wid]
        relations = [rel for rel in work["entities"] if rel["entityId"] == entity_id]
        evidence = (
            sorted({sid for rel in relations for sid in rel["evidenceIds"]})
            if entity_id
            else sorted(work["sourceIds"])
        )
        explanations = []
        if "lexical" in memberships[wid]:
            explanations.append("书目关键词命中（BM25）")
        if entity_id:
            role = max(relations, key=lambda rel: ROLE_WEIGHTS[rel["role"]])["role"]
            label = {
                "protagonist": "主角关联",
                "major_support": "重要角色关联",
                "setting": "背景关联",
            }[role]
            explanations.append(f"{entities[entity_id]['name']}：{label}，有书目来源支持")
        if "category" in memberships[wid]:
            explanations.append("符合指定分类的书目浏览条件")
        if strategy == "rerank":
            explanations.append("按书名／别名、角色关联和词项覆盖重排")
        if work["verifiedChinese"]:
            explanations.append("存在已核实中文译本；站内全文尚未开放")
        results.append(
            {
                "work": work,
                "reason": "；".join(explanations),
                "evidenceIds": evidence,
                "retrieval": {
                    "channels": memberships[wid],
                    "bm25Score": round(lexical.get(wid, 0.0), 8),
                    "rrfScore": round(fused[wid], 8) if strategy != "bm25" else 0.0,
                    "featureScore": round(feature.get(wid, 0.0), 8),
                },
            }
        )
    return results
