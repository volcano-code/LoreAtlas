"""Read-only HTTP catalogue fixture backed by the *same* hydrated seed snapshot.

This models the Java catalogue's public read contract, not recommendation logic.
Legacy /works keeps its literal, whole-query substring search and AND filters.
It deliberately does not reuse BM25, tokenization, RRF or a production ranker.
"""

from __future__ import annotations

import copy
import hashlib
import json
import unicodedata
from typing import Any

import httpx


def normalize(value: str) -> str:
    return unicodedata.normalize("NFKC", value).lower()


def hydrated_snapshot(dataset: dict[str, Any]) -> dict[str, Any]:
    """Match the public Work DTO's ordered arrays and hydrated entity relations."""
    entities = sorted(copy.deepcopy(dataset["entities"]), key=lambda item: item["id"])
    by_entity = {entity["id"]: entity for entity in entities}
    for entity in entities:
        entity["aliases"] = sorted(entity["aliases"])
        entity["categories"] = sorted(entity["categories"])
    works = sorted(copy.deepcopy(dataset["works"]), key=lambda item: item["id"])
    for work in works:
        work["aliases"] = sorted(work["aliases"])
        work["sourceIds"] = sorted(work["sourceIds"])
        work["entities"].sort(key=lambda item: item["entityId"])
        for relation in work["entities"]:
            entity = by_entity[relation["entityId"]]
            relation.update({key: entity[key] for key in ("name", "englishName", "type")})
            relation["evidenceIds"] = sorted(relation["evidenceIds"])
        work["editions"].sort(key=lambda item: (item["language"], item["id"]))
        for edition in work["editions"]:
            edition["sourceIds"] = sorted(edition["sourceIds"])
    content = {
        "datasetVersion": dataset["datasetVersion"],
        "complete": True,
        "total": len(works),
        "works": works,
        "entities": entities,
        "sources": sorted(copy.deepcopy(dataset["sources"]), key=lambda item: item["id"]),
    }
    # Offline revision is a canonical content hash, not a claim to reproduce the
    # Java serializer's bytes. Every strategy sees this exact same revision/data.
    encoded = json.dumps(content, ensure_ascii=False, sort_keys=True,
                         separators=(",", ":")).encode("utf-8")
    return {"revision": hashlib.sha256(encoded).hexdigest(), **content}


class CatalogueFixture:
    def __init__(self, snapshot: dict[str, Any]):
        self.snapshot = copy.deepcopy(snapshot)
        self.requests: list[dict[str, Any]] = []
        self.entities = {entity["id"]: entity for entity in self.snapshot["entities"]}

    def _entity_matches(self, entity: dict[str, Any], query: str) -> bool:
        return (query in entity["name"].lower()
                or query in entity["englishName"].lower()
                or any(query in normalize(alias) for alias in entity["aliases"]))

    def _work_matches(self, work: dict[str, Any], query: str) -> bool:
        # Java intentionally does not search intro in the legacy /works query.
        if any(query in (work.get(field) or "").lower()
               for field in ("title", "chineseTitle", "author", "series")):
            return True
        if any(query in normalize(alias) for alias in work["aliases"]):
            return True
        return any(self._entity_matches(self.entities[rel["entityId"]], query)
                   for rel in work["entities"])

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.requests.append({"method": request.method, "path": request.url.path,
                              "params": dict(request.url.params)})
        if request.method != "GET" or request.url.host != "evaluation.catalogue":
            raise AssertionError("The offline evaluator allows catalogue GET reads only")
        path = request.url.path
        params = request.url.params
        headers = {"Cache-Control": "no-store", "X-Request-ID": "offline-fixture"}
        if path == "/api/v1/catalog/snapshot":
            return httpx.Response(200, json=self.snapshot, headers=headers)
        if path == "/api/v1/entities":
            query = normalize(params.get("q", "").strip())
            category = params.get("category")
            items = [entity for entity in self.entities.values()
                     if (not category or category in entity["categories"])
                     and (not query or self._entity_matches(entity, query))]
            items.sort(key=lambda item: (item["name"], item["id"]))
            return httpx.Response(200, json={"items": items[:500]}, headers=headers)
        if path == "/api/v1/works":
            query = normalize(params.get("q", "").strip())
            category, entity_id = params.get("category"), params.get("entity")
            chinese_only = params.get("chineseOnly", "false").lower() == "true"
            limit, offset = int(params.get("limit", 20)), int(params.get("offset", 0))
            if not 1 <= limit <= 100 or not 0 <= offset <= 100_000:
                raise AssertionError("The workflow sent invalid legacy pagination")
            items = [work for work in self.snapshot["works"]
                     if (not category or work["category"] == category)
                     and (not entity_id or any(rel["entityId"] == entity_id
                                               for rel in work["entities"]))
                     and (not chinese_only or work["verifiedChinese"])
                     and (not query or self._work_matches(work, query))]
            items.sort(key=lambda item: (item["category"], item["title"], item["id"]))
            return httpx.Response(200, json={"items": items[offset:offset + limit],
                                            "total": len(items), "limit": limit,
                                            "offset": offset}, headers=headers)
        raise AssertionError(f"Undocumented catalogue path requested: {path}")
