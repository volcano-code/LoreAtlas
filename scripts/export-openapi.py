#!/usr/bin/env python3
"""Export reviewed Java contracts and the running Python application's schema.

No service or external network is needed. Run with apps/agent/.venv/bin/python.
check-contracts.py verifies endpoint coverage and committed snapshot freshness.
"""
from __future__ import annotations

import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def ref(name):
    return {"$ref": f"#/components/schemas/{name}"}


def obj(properties, required=None, **extra):
    return {"type": "object", "properties": properties,
            "required": list(properties) if required is None else required,
            "additionalProperties": False, **extra}


def string(maximum=None, minimum=None, **extra):
    return {"type": "string", **({"maxLength": maximum} if maximum is not None else {}),
            **({"minLength": minimum} if minimum is not None else {}), **extra}


def enum(*values):
    return {"type": "string", "enum": list(values)}


def nullable(schema):
    return {"anyOf": [schema, {"type": "null"}]}


def array(item, maximum=None, minimum=None, unique=False):
    return {"type": "array", "items": item,
            **({"maxItems": maximum} if maximum is not None else {}),
            **({"minItems": minimum} if minimum is not None else {}),
            **({"uniqueItems": True} if unique else {})}


def integer(minimum=0, maximum=None, **extra):
    return {"type": "integer", "minimum": minimum,
            **({"maximum": maximum} if maximum is not None else {}), **extra}


def document():
    slug = "[a-z0-9][a-z0-9-]{0,119}"
    identifier = string(120, 1, pattern=f"^{slug}$")
    uuid = string(format="uuid")
    timestamp = string(format="date-time")
    category = enum("fantasy", "aos", "30k", "40k")
    status = enum("want", "reading", "read")
    correction_status = enum("pending", "approved", "rejected")
    boolean = {"type": "boolean"}
    https_url = string(2048, 1, format="uri", pattern="^https://")
    schemas = {}
    schemas["Error"] = obj({"error": obj({"code": string(), "message": string()}), "requestId": string()})
    schemas["ServiceLiveness"] = obj({"status": enum("ok"), "service": enum("catalogue"),
        "version": string(100, 1), "checks": obj({"process": enum("up")})})
    schemas["ServiceReadiness"] = obj({"status": enum("ok", "unavailable"),
        "service": enum("catalogue"), "version": string(100, 1),
        "checks": obj({"startup": enum("ready", "starting"),
            "database": enum("up", "down", "not_checked"),
            "schema": enum("ready", "unavailable", "not_checked"),
            "backgroundWorker": enum("enabled", "disabled"),
            "agentStartup": enum("waiting", "passed", "disabled")})})
    schemas["Permissions"] = obj({"metadata": {"const": True}, "embedding": {"const": False},
                                   "llmContext": {"const": False}, "fullText": {"const": False}})
    schemas["Source"] = obj({"id": identifier, "title": string(500, 1), "url": https_url,
        "sourceType": enum("publisher", "official", "authorized_retailer"),
        "checkedAt": string(format="date"), "permissions": ref("Permissions"),
        "notes": nullable(string(2000))})
    schemas["Entity"] = obj({"id": identifier, "name": string(200, 1), "englishName": string(200, 1),
        "type": enum("character", "faction"), "aliases": array(string(200, 1), 50, unique=True),
        "categories": array(category, 4, 1, unique=True)})
    evidence = {"role": enum("protagonist", "major_support", "setting"),
        "evidenceIds": array(identifier, 100, 1, unique=True), "reviewStatus": {"const": "source_checked"}}
    schemas["Relation"] = obj({"entityId": identifier, **evidence})
    schemas["RelationView"] = obj({**schemas["Relation"]["properties"], "name": string(200, 1),
        "englishName": string(200, 1), "type": enum("character", "faction")})
    schemas["Edition"] = obj({"id": identifier, "language": enum("en", "zh-CN"),
        "title": string(500, 1), "publisher": nullable(string(300)), "translator": nullable(string(300)),
        "isbn": nullable(string(30)), "verification": enum("verified", "unverified"),
        "sourceIds": array(identifier, 100, 1, unique=True), "access": enum("external", "unavailable"),
        "url": nullable(https_url)})
    work = {"id": identifier, "title": string(300, 1), "chineseTitle": nullable(string(300)),
        "chineseTitleStatus": enum("official", "working", "none"), "category": category,
        "author": string(300, 1), "series": nullable(string(300)),
        "sequence": nullable({"type": "number", "minimum": 0}),
        "kind": enum("novel", "novella", "anthology", "omnibus"),
        "year": nullable(integer(1900, 2100)), "intro": string(1200, 1),
        "introStatus": {"const": "bibliographic"}, "aliases": array(string(300, 1), 50, unique=True),
        "verifiedChinese": boolean, "siteReadable": {"const": False},
        "sourceIds": array(identifier, 100, 1, unique=True), "entities": array(ref("Relation"), 50),
        "editions": array(ref("Edition"), 30)}
    schemas["WorkInput"] = obj(work)
    work_view = {**work, "entities": array(ref("RelationView"), 50)}
    schemas["Work"] = obj(work_view)
    schemas["WorkDetail"] = obj({**work_view, "sources": array(ref("Source"))})
    schemas["WorkPage"] = obj({"items": array(ref("Work"), 100), "total": integer(),
                                "limit": integer(1, 100), "offset": integer(0, 100000)})
    fingerprint = string(64, 64, pattern="^[a-f0-9]{64}$")
    schemas["CatalogueSnapshot"] = obj({"revision": fingerprint, "datasetVersion": string(),
        "complete": {"const": True}, "total": integer(0, 500), "works": array(ref("Work"), 500),
        "entities": array(ref("Entity"), 500), "sources": array(ref("Source"), 2000)})
    # Graph IDs are namespaced. Only recordId and rootEntityId are ordinary catalogue IDs.
    entity_node_id = string(pattern=f"^entity:{slug}$")
    work_node_id = string(pattern=f"^work:{slug}$")
    graph_depth = integer(1, 2)
    graph_limit = integer(1, 40)
    schemas["GraphNode"] = {"oneOf": [
        obj({"id": entity_node_id, "recordId": identifier, "kind": enum("character", "faction"),
            "name": string(200, 1), "englishName": string(200, 1),
            "category": {"type": "null"}, "categories": array(category, 4, 1, unique=True),
            "chineseTitleStatus": {"type": "null"}, "verifiedChinese": {"type": "null"}}),
        obj({"id": work_node_id, "recordId": identifier, "kind": {"const": "work"},
            "name": string(300, 1), "englishName": work["title"],
            "category": category, "categories": array(category, 1, 1),
            "chineseTitleStatus": work["chineseTitleStatus"], "verifiedChinese": boolean}),
    ]}
    schemas["GraphEdge"] = obj({"id": string(pattern=f"^relation:{slug}:{slug}$",
        description="relation:<workId>:<entityId>"), "source": entity_node_id,
        "target": work_node_id, **evidence})
    schemas["BibliographicGraph"] = obj({"schemaVersion": {"const": 1}, "kind": {"const": "bibliographic"},
        "rootEntityId": identifier, "category": nullable(category), "depth": graph_depth,
        "limit": graph_limit, "revision": fingerprint, "truncated": boolean,
        "counts": obj({"works": integer(0, 40), "entities": integer(1, 80), "relations": integer(0, 200)}),
        "limits": obj({"maxWorks": graph_limit, "maxEntities": {"const": 80}, "maxEdges": {"const": 200}}),
        "nodes": array(ref("GraphNode"), 120, 1), "edges": array(ref("GraphEdge"), 200),
        "sources": array(ref("Source"), 2000)})
    document_uses = enum("read", "host", "sync", "ocr", "translate", "sendExternal", "embed", "context", "export")
    schemas["DocumentAccess"] = obj({"workId": identifier, "editionId": identifier,
        "revisionId": string(format="uuid", pattern="^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$"),
        "uses": {**array(document_uses, 9, 1, unique=True), "contains": {"const": "read"}}})
    schemas["DocumentAccessList"] = array(ref("DocumentAccess"), 100, unique=True)
    schemas["Stats"] = obj({"totalWorks": integer(), "categoryCounts": obj({c: integer() for c in category["enum"]}),
        "verifiedChineseEditions": integer(), "readableWorks": integer(), "reviewedRelations": integer(),
        "datasetVersion": string()})
    schemas["Dataset"] = obj({"schemaVersion": {"const": 1}, "datasetVersion": string(100, 1),
        "sources": array(ref("Source"), 2000, 1), "entities": array(ref("Entity"), 2000),
        "works": array(ref("WorkInput"), 500, 1)})
    imports = {"jobId": uuid, "status": {"const": "completed"}, "created": integer(),
               "updated": integer(), "unchanged": integer(), "datasetVersion": string()}
    schemas["ImportResult"] = obj(imports)
    schemas["ImportJob"] = obj({**imports, "completedAt": timestamp})
    username = string(32, 3, pattern="^[A-Za-z0-9_]{3,32}$")
    password = string(128, 12, writeOnly=True, format="password")
    schemas["Registration"] = obj({"username": username, "password": password,
        "displayName": nullable(string(40, 1))}, ["username", "password"])
    schemas["Login"] = obj({"username": username, "password": password})
    schemas["User"] = obj({"id": uuid, "username": string(32, 3), "displayName": string(40, 1)})
    schemas["Session"] = obj({"user": nullable(ref("User")), "csrfToken": nullable(string()),
                               "expiresAt": nullable(timestamp)})
    schemas["ShelfChange"] = obj({"status": status, "expectedVersion": integer()})
    schemas["ShelfItem"] = obj({"work": ref("Work"), "status": status, "version": integer(1),
        "addedAt": timestamp, "updatedAt": timestamp})
    schemas["Shelf"] = obj({"items": array(ref("ShelfItem"), 500), "total": integer(0, 500)})
    schemas["ShelfImport"] = obj({"items": array(obj({"workId": identifier, "status": status}), 500)})
    schemas["ShelfImportResult"] = obj({"created": integer(), "preserved": integer(), "total": integer(0, 500)})
    strategy = enum("baseline", "bm25", "hybrid", "rerank", "agent")
    recommendation_request = {"query": string(500, 1), "category": nullable(category),
        "entityId": nullable(identifier), "chineseOnly": {**nullable(boolean), "default": False},
        "excludeWorkIds": nullable(array(identifier, 500)),
        "limit": {**nullable(integer(1, 5)), "default": 3},
        "excludeRead": {**nullable(boolean), "default": True},
        "strategy": {**nullable(strategy), "default": "baseline"}}
    schemas["AccountRecommendationRequest"] = obj(recommendation_request, ["query"])
    schemas["RetrievalScores"] = obj({"channels": array(string(64, 1), 8),
        "bm25Score": {"type": "number", "minimum": 0}, "rrfScore": {"type": "number", "minimum": 0},
        "featureScore": {"type": "number", "minimum": 0}})
    schemas["Execution"] = obj({"planner": enum("fixed", "policy", "llm"),
        "modelCalls": integer(0, 3), "retrievals": array(string(64, 1), 8),
        "stopReason": enum("completed", "no_match", "clarification", "budget", "provider_error"),
        "corpusRevision": nullable(fingerprint), "candidateCount": integer(0, 500),
        "vectorUsed": {"const": False}, "reranker": enum("none", "feature")})
    schemas["TraceEvent"] = obj({"sequence": integer(1, 32), "action": string(64, 1),
        "status": enum("completed", "skipped", "blocked"), "detail": string(1000, 1),
        "elapsedMs": integer(0, 60000)})
    schemas["RecommendationResponse"] = obj({"runId": uuid,
        "mode": enum("catalogue_workflow", "hybrid_retrieval", "adaptive_catalogue"),
        "query": string(), "constraints": {"type": "object"},
        "items": array(obj({"work": ref("Work"), "reason": string(), "evidenceIds": array(identifier),
                             "retrieval": nullable(ref("RetrievalScores"))}, ["work", "reason", "evidenceIds"]), 5),
        "steps": array(obj({"name": string(), "status": enum("completed", "skipped")})),
        "warnings": array(string()), "elapsedMs": integer(), "toolCalls": integer(0, 8),
        "strategy": strategy, "execution": ref("Execution"), "trace": array(ref("TraceEvent"), 32)})
    run_status = enum("queued", "running", "succeeded", "failed", "cancelled", "interrupted")
    terminal_status = enum("succeeded", "failed", "cancelled", "interrupted")
    schemas["RunError"] = obj({"code": string(80, 1), "message": string(1000, 1)})
    run_summary = {"id": uuid, "status": run_status, "query": string(500, 1),
        "strategy": strategy, "createdAt": timestamp, "startedAt": nullable(timestamp),
        "finishedAt": nullable(timestamp), "lastSequence": integer(1, 40),
        "error": nullable(ref("RunError"))}
    schemas["RunSummary"] = obj(run_summary)
    schemas["RunDetail"] = obj({**run_summary, "request": ref("AccountRecommendationRequest"),
        "effectiveExcludeWorkIds": array(identifier, 500, unique=True),
        "result": nullable(ref("RecommendationResponse"))})
    schemas["CreateRunResult"] = obj({"run": ref("RunDetail"), "created": boolean})
    schemas["RunPage"] = obj({"items": array(ref("RunSummary"), 50), "total": integer(0, 100),
        "limit": integer(1, 50), "offset": integer(0, 100)})
    event_base = {"sequence": integer(1, 40), "createdAt": timestamp}
    schemas["RunEvent"] = {"oneOf": [
        obj({**event_base, "type": {"const": "accepted"}, "data": obj({"status": {"const": "queued"}})}),
        obj({**event_base, "type": {"const": "started"}, "data": obj({"status": {"const": "running"}})}),
        obj({**event_base, "type": {"const": "trace"}, "data": ref("TraceEvent")}),
        obj({**event_base, "type": {"const": "terminal"}, "data": obj({"status": terminal_status,
            "error": nullable(ref("RunError"))})}),
    ]}
    schemas["RunEventPage"] = obj({"runId": uuid, "items": array(ref("RunEvent"), 40),
        "lastSequence": integer(1, 40), "status": run_status})
    order_basis = enum("publisher_series", "publisher_collection", "editorial")
    route_summary = {"id": identifier, "title": string(300, 1), "category": category,
        "entityIds": array(identifier, 500, unique=True), "summary": string(2000, 1),
        "orderBasis": order_basis, "orderExplanation": string(2000, 1),
        "stepCount": integer(2, 12), "available": boolean,
        "unavailableReason": nullable(string()), "revision": nullable(fingerprint)}
    schemas["ReadingRouteSummary"] = obj(route_summary)
    schemas["ReadingRoutePage"] = obj({"items": array(ref("ReadingRouteSummary"), 20), "total": integer(0, 20)})
    route_step = {"position": integer(1, 12), "work": ref("Work"), "reason": string(2000, 1),
        "evidenceIds": array(identifier, 100, 1, unique=True)}
    schemas["ReadingRouteStep"] = obj(route_step)
    schemas["ReadingRouteDetail"] = obj({**route_summary, "revision": fingerprint,
        "available": {"const": True}, "steps": array(ref("ReadingRouteStep"), 12, 2),
        "sources": array(ref("Source"), 2000)})
    plan_request = {"routeId": identifier, "targetWorkId": nullable(identifier),
        "chineseOnly": {**nullable(boolean), "default": False}}
    schemas["ReadingPlanRequest"] = obj(plan_request, ["routeId"])
    schemas["GuestReadingPlanRequest"] = obj({**plan_request,
        "completedWorkIds": nullable(array(identifier, 500))}, ["routeId"])
    schemas["SaveReadingPlanRequest"] = obj({**plan_request, "expectedRevision": fingerprint},
        ["routeId", "expectedRevision"])
    schemas["ReadingPlanStep"] = obj({**route_step, "state": enum("read", "next", "pending", "unavailable_zh")})
    schemas["ReadingPlanBlocker"] = obj({"workId": identifier,
        "code": {"const": "CHINESE_EDITION_UNVERIFIED"}, "message": string(1000, 1)})
    schemas["ReadingPlanPreview"] = obj({"routeId": identifier, "routeTitle": string(300, 1),
        "category": category, "orderBasis": order_basis, "orderExplanation": string(2000, 1),
        "revision": fingerprint, "targetWorkId": identifier, "chineseOnly": boolean,
        "status": enum("ready", "blocked", "completed"), "steps": array(ref("ReadingPlanStep"), 12, 1),
        "sources": array(ref("Source"), 2000), "nextWorkId": nullable(identifier),
        "completedCount": integer(0, 12), "totalSteps": integer(1, 12),
        "blockers": array(ref("ReadingPlanBlocker"), 12), "warnings": array(string(2000))})
    schemas["SavedReadingPlan"] = obj({"id": uuid, "createdAt": timestamp,
        "stale": boolean, "plan": ref("ReadingPlanPreview")})
    schemas["SavedReadingPlanPage"] = obj({"items": array(ref("SavedReadingPlan"), 20), "total": integer(0, 20)})
    schemas["SaveReadingPlanResult"] = obj({"created": boolean, "plan": ref("SavedReadingPlan")})
    editable = {key: work[key] for key in ("title", "author", "series", "year", "intro", "aliases")}
    schemas["EditableValues"] = obj(editable)
    schemas["Changes"] = obj(editable, [], minProperties=1)
    digest = string(64, 64, pattern="^[0-9a-f]{64}$")
    upload = {"title": string(200, 1), "format": enum("txt", "epub", "pdf"),
              "byteLength": integer(1, 104857600), "sha256": digest}
    binding = {"workId": identifier, "editionId": identifier}
    evidence = string(128, 1, pattern="^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
    start = {**upload, "consent": {"const": True}}
    schemas["DocumentImport"] = {"oneOf": [obj({**start, "allowTranslate": boolean}, list(start)),
        obj({**start, **binding, "allowTranslate": boolean}, [*start, *binding]),
        obj({**start, **binding, "evidenceRef": evidence, "expiresAt": timestamp, "allowExport": {"const": True}})]}
    schemas["DocumentUpload"] = obj({**upload, "uploadId": uuid, "partSize": {"const": 1048576},
        "received": array(integer(0, 99), 100, unique=True), "revisionId": nullable(uuid),
        "expiresAt": nullable(timestamp), "available": boolean, "workId": nullable(identifier),
        "editionId": nullable(identifier), "grantExpiresAt": nullable(timestamp), "evidenceRef": nullable(evidence)})
    permit = {"expiresAt": timestamp, "privateCopy": boolean}
    schemas["GlossaryTerm"] = obj({"id": identifier, "original": string(120, 1),
        "aliases": array(string(120, 1), 12, unique=True), "translation": string(120, 1),
        "universe": nullable(category), "faction": nullable(identifier), "workId": nullable(identifier),
        "sourceIds": array(identifier, 16, 1, unique=True), "status": enum("working", "reviewed")})
    release = {"version": identifier, "terms": array(ref("GlossaryTerm"), 256, 1)}
    schemas["GlossarySnapshot"] = obj({**release, "baseVersion": nullable(identifier),
        "preferredIds": array(identifier, 64, unique=True)})
    source_block = obj({"spineIndex": integer(0, 1999), "blockId": integer(0, 199999)})
    schemas["TermMatch"] = obj({"sourceId": source_block, "start": integer(), "end": integer(1),
        "translation": nullable(string(120, 1)), "status": enum("matched", "review_required"),
        "termIds": array(identifier, 32, 1, unique=True)})
    schemas["DocumentPermit"] = obj(permit)
    schemas["DocumentChapter"] = obj({**permit, "revisionId": uuid, "index": integer(0, 1999),
        "total": integer(1, 2000), "format": enum("txt", "epub", "pdf"), "title": string(),
        "paragraphs": array(string()), "image": nullable(string(contentEncoding="base64", contentMediaType="image/jpeg"))})
    schemas["ReaderAnchor"] = obj({"spineIndex": integer(0, 1999), "blockId": integer(0, 199999),
        "graphemeOffset": integer(0, 5242880)})
    anchor = ref("ReaderAnchor")
    mark = {"id": uuid, "anchor": anchor}
    schemas["ReadingState"] = obj({"version": integer(), "anchor": nullable(anchor),
        "annotations": array(obj({**mark, "kind": enum("bookmark", "note"), "text": nullable(string(2000))}), 500),
        "deleted": array(uuid, 4096, unique=True)})
    schemas["ReadingMutation"] = obj({"expectedVersion": integer(), "mutationId": uuid, "anchor": anchor,
        "changes": array({"oneOf": [obj({**mark, "kind": enum("bookmark")}),
            obj({**mark, "kind": enum("note"), "text": string(2000, 1)}),
            obj({"id": uuid, "kind": enum("delete")})]}, 128)})
    schemas["EvidenceInput"] = obj({"sourceId": identifier, "locator": string(300, 1), "note": string(1000, 1)})
    schemas["Evidence"] = obj({"source": ref("Source"), "locator": string(300, 1), "note": string(1000, 1)})
    fingerprint = string(64, 64, pattern="^[a-f0-9]{64}$")
    schemas["ReviewContext"] = obj({"workId": identifier, "baseRevision": fingerprint,
        "values": ref("EditableValues"), "sources": array(ref("Source"))})
    schemas["CorrectionSubmission"] = obj({"workId": identifier, "baseRevision": fingerprint,
        "changes": ref("Changes"), "reason": string(2000, 1), "evidence": array(ref("EvidenceInput"), 5, 1)})
    correction = {"id": uuid, "workId": identifier, "workTitle": string(), "baseRevision": fingerprint,
        "previousValues": ref("Changes"), "changes": ref("Changes"), "reason": string(2000, 1),
        "evidence": array(ref("Evidence"), 5, 1), "status": correction_status,
        "reviewNote": nullable(string(2000, 1)), "createdAt": timestamp, "reviewedAt": nullable(timestamp)}
    schemas["Correction"] = obj(correction)
    schemas["CorrectionPage"] = obj({"items": array(ref("Correction"), 50), "total": integer(),
        "limit": integer(1, 50), "offset": integer(0, 10000)})
    schemas["AdminCorrectionDetail"] = obj({"correction": ref("Correction"), "current": ref("ReviewContext"), "stale": boolean})
    schemas["ReviewDecision"] = obj({"decision": enum("approve", "reject"), "note": string(2000, 1)})
    schemas["PublicChange"] = obj({key: value for key, value in correction.items()
                                    if key in {"id", "workId", "previousValues", "changes", "evidence"}}
                                   | {"reviewedAt": timestamp})
    schemas["HistoryPage"] = obj({"items": array(ref("PublicChange"), 50), "total": integer(),
        "limit": integer(1, 50), "offset": integer(0, 10000)})

    doc = {"openapi": "3.1.0", "info": {"title": "LoreAtlas Catalogue and Accounts API",
        "version": json.loads((ROOT / "package.json").read_text())["version"],
        "description": "M1 catalogue, M2 accounts, M3 evidence-backed corrections, M4 atomic retrieval, M5 source-backed reading plans, M6 durable recommendation runs with committed SSE replay, M7 bounded dependency readiness, M8 bibliographic graph and scoped access summaries, M9 private and licensed file imports, M10 local translation and M11 private bilingual review (docs/translation.md). Cross-field rules are defined in docs/graph-contract.md, docs/run-contract.md, docs/reading-plan-contract.md, docs/retrieval-contract.md, docs/review-contract.md, docs/account-contract.md and docs/local-deployment.md."},
        "servers": [{"url": "http://localhost:18080", "description": "Local Java API"},
                    {"url": "http://localhost:3000", "description": "Same-origin frontend proxy"}],
        "security": [], "paths": {}, "components": {"schemas": schemas, "securitySchemes": {
            "SessionCookie": {"type": "apiKey", "in": "cookie", "name": "loreatlas_session",
                              "description": "HttpOnly, SameSite=Lax, Path=/api/v1; Secure is configurable. Seven-day persistent session."},
            "CsrfToken": {"type": "apiKey", "in": "header", "name": "X-CSRF-Token",
                          "description": "Get from /api/v1/auth/session; also send an exact allowed Origin for every account mutation."},
            "AdminToken": {"type": "apiKey", "in": "header", "name": "X-Admin-Token",
                           "description": "Separate administrator credential; disabled until configured. A reader account has no admin authority."}}}}
    error_descriptions = {400: "Malformed JSON, parameter types or invalid M1/M2 request.",
        401: "Missing/expired session or invalid administrator credential.", 403: "Origin or CSRF check failed.",
        404: "Resource not found; private records also use 404 for a different owner.",
        409: "Conflict: idempotency, stale content, already reviewed, account capacity or optimistic version.",
        413: "Actual request bytes exceed the endpoint body limit, or the complete catalogue snapshot exceeds its capacity.", 415: "Use application/json.",
        422: "Invalid M3 fields, bounds, references, no-op proposal, or combined exclusions exceed capacity.",
        429: "Authentication, run admission or streaming subscription limit exceeded.", 500: "Internal failure; use requestId for correlation.",
        502: "Upstream Agent response failed validation.", 503: "Administration disabled or required service unavailable.",
        504: "Recommendation service deadline exceeded."}
    session_security = [{"SessionCookie": []}]
    mutation_security = [{"SessionCookie": [], "CsrfToken": []}]
    admin_security = [{"AdminToken": []}]
    origin = {"name": "Origin", "in": "header", "required": True, "schema": string(format="uri"),
              "description": "Exact configured origin, without a trailing slash."}

    def param(name, schema, location="query", required=False, **other):
        return {"name": name, "in": location, "required": required, "schema": schema, **other}

    def pagination(maximum=50, offset=10000):
        return [param("limit", integer(1, maximum, default=20)), param("offset", integer(0, offset, default=0))]

    def operation(path, method, name, summary, response=None, *, code=200, body=None, security=None,
                  parameters=None, errors=(), description=None, body_limit=None):
        responses = {str(code): {"description": "No content" if code == 204 else "Successful result"}}
        response_headers = {"X-Request-Id": {"schema": string(), "description": "Server generated correlation ID"},
                            "Cache-Control": {"schema": {"const": "no-store"}}}
        responses[str(code)]["headers"] = response_headers
        if response is not None:
            responses[str(code)]["content"] = {"application/json": {"schema": response}}
        for error in sorted(set((400, 500, *errors))):
            responses[str(error)] = {"description": error_descriptions[error],
                "headers": response_headers, "content": {"application/json": {"schema": ref("Error")}}}
        op = {"operationId": name, "summary": summary, "responses": responses, "security": security or []}
        if description: op["description"] = description
        if parameters: op["parameters"] = parameters
        if body is not None:
            op["requestBody"] = {"required": True, "content": {"application/json": {"schema": body}}}
        if body_limit: op["x-max-body-bytes"] = body_limit
        if path.startswith("/api/v1/imports"):
            for status_code, message in {"413": "Body, file, processing or storage quota exceeded.",
                "415": "Expected binary part or JSON import metadata depending on the operation.",
                "422": "Digest or document validation failed."}.items():
                if status_code in responses:
                    responses[status_code]["description"] = message
        doc["paths"].setdefault(path, {})[method] = op

    base = "/api/v1"
    operation(base + "/health", "get", "health", "Check the database-backed service health",
              obj({"status": {"const": "ok"}, "profile": string()}))
    operation(base + "/health/live", "get", "serviceLiveness", "Check process liveness without database I/O",
              ref("ServiceLiveness"))
    operation(base + "/health/ready", "get", "serviceReadiness", "Check startup, database and core schema readiness",
              ref("ServiceReadiness"), description="Returns 503 until startup is complete or when the bounded database/schema probe fails. The Agent startup barrier and maintenance worker switch are observations, not API readiness dependencies; they never create a circular health dependency. Versions come from packaged Maven build metadata, with unknown when absent.")
    readiness = doc["paths"][base + "/health/ready"]["get"]["responses"]
    readiness["503"] = {**readiness["200"], "description": "Service startup or dependency is unavailable; sanitized health result."}
    operation(base + "/catalog/stats", "get", "catalogueStats", "Read current catalogue coverage", ref("Stats"))
    operation(base + "/catalog/snapshot", "get", "catalogueSnapshot", "Read one complete atomic catalogue revision",
        ref("CatalogueSnapshot"), errors=(413,),
        description="PostgreSQL REPEATABLE_READ transaction; SHA-256 over stable canonical returned data. At most 500 works, 500 entities, 2000 sources and 4 MiB. Oversize fails with SNAPSHOT_CAPACITY_EXCEEDED; no partial snapshots. H2 is a development profile and does not provide the same cross-table concurrency guarantee.")
    operation(base + "/graph", "get", "bibliographicGraph", "Read source-backed work and entity connections",
        ref("BibliographicGraph"), errors=(404, 409, 413),
        parameters=[param("entity", identifier, required=True),
            param("category", enum(*category["enum"], ""), description="Omit or leave empty for all root categories."),
            param("depth", {**graph_depth, "default": 2}),
            param("limit", {**graph_limit, "default": 20}, description="Maximum number of directly linked works.")],
        description="Depth 1 returns the root and its works. Depth 2 adds other entities on those works. "
            "Connections preserve catalogue evidence and imply no in-universe relationships. "
            "The complete snapshot determines revision. Truncation applies only to the graph projection.")
    graph_responses = doc["paths"][base + "/graph"]["get"]["responses"]
    graph_responses["400"]["description"] = "INVALID_REQUEST or ENTITY_CATEGORY_MISMATCH."
    graph_responses["404"]["description"] = "ENTITY_NOT_FOUND. The root entity does not exist."
    graph_responses["409"]["description"] = "GRAPH_UNAVAILABLE. Missing, unsafe or inconsistent evidence."
    graph_responses["413"]["description"] = "SNAPSHOT_CAPACITY_EXCEEDED. The complete catalogue exceeds capacity."
    operation(base + "/works", "get", "findWorks", "Search works with AND-combined filters", ref("WorkPage"),
        parameters=[param("q", string(200)), param("category", category), param("entity", identifier),
                    param("chineseOnly", {"type": "boolean", "default": False}), *pagination(100, 100000)])
    pinned_read = param("X-CSRF-Token", string(), "header",
        description="Optional session binding for private reads. A changed or missing session is rejected.")
    work_id = param("id", identifier, "path", True)
    operation(base + "/works/{id}", "get", "workDetail", "Read a work and linked sources", ref("WorkDetail"), parameters=[work_id], errors=(404,))
    operation(base + "/works/{id}/access", "get", "visibleDocumentAccess", "List readable document revisions",
        ref("DocumentAccessList"), parameters=[work_id, pinned_read], security=[{}, *session_security], errors=(401, 403, 404, 413),
        description="Empty for metadata-only works. Optional session cookie adds private and account grants. "
            "No credentials, evidence, files or destinations are disclosed. Every use needs reauthorization.")
    access_responses = doc["paths"][base + "/works/{id}/access"]["get"]["responses"]
    access_responses["404"]["description"] = "WORK_NOT_FOUND. The catalogue work does not exist."
    access_responses["413"]["description"] = "ACCESS_CAPACITY_EXCEEDED. More than 100 visible revisions."
    operation(base + "/entities", "get", "findEntities", "Read bounded characters and factions", obj({"items": array(ref("Entity"), 500)}),
              parameters=[param("q", string(200)), param("category", category)])
    operation(base + "/sources", "get", "sources", "Read registered metadata source records", obj({"items": array(ref("Source"))}))
    key = param("Idempotency-Key", string(128, 1, pattern="^[A-Za-z0-9._:-]+$"), "header")
    imports = base + "/imports"
    part_path = imports + "/{id}/parts/{n}"
    upload_id = param("id", uuid, "path", True)
    part_params = [upload_id, param("n", integer(0, 99), "path", True)]
    file_mutation = [*mutation_security, *admin_security]
    file_origin = {**origin, "required": False, "description": "Required with a session cookie."}
    file_errors = (401, 403, 404, 409, 413, 422, 503)
    operation(imports, "post", "startDocumentImport", "Start or resume an encrypted import",
        ref("DocumentUpload"), body=ref("DocumentImport"), security=file_mutation, body_limit=8192,
        parameters=[file_origin], errors=(*file_errors, 415),
        description="TXT up to 5 MiB, EPUB 30 MiB, PDF 100 MiB. Personal uploads require consent. Only personal imports may explicitly opt into local translation. "
            "Administrator uploads additionally require an edition, traceable evidence, future expiry and public export rights.")
    operation(imports, "get", "listDocumentImports", "List owned imports or available public editions",
        obj({"items": array(ref("DocumentUpload"), 50)}), parameters=[param("workId", identifier), pinned_read],
        security=[{}, *session_security, *admin_security], errors=(401, 403, 404, 503),
        description="Anonymous only with workId. Public lists omit private, pending and unavailable items. "
            "Only authenticated administrators see evidence references.")
    binary = {"application/octet-stream": {"schema": string(format="binary")}}
    operation(part_path, "put", "putDocumentPart", "Store one independently verified zero-based part",
        ref("DocumentUpload"), security=file_mutation, body_limit=1048576, errors=(*file_errors, 415),
        parameters=[*part_params, file_origin, param("X-Part-SHA256", digest, "header", True)])
    doc["paths"][part_path]["put"]["requestBody"] = {"required": True, "content": binary}
    operation(imports + "/{id}/complete", "post", "completeDocumentImport", "Verify and atomically publish a revision",
        ref("DocumentUpload"), security=file_mutation, parameters=[upload_id, file_origin], errors=file_errors, body_limit=8192)
    operation(part_path, "get", "getDocumentPart", "Read one authorized part after publication",
        security=[{}, *session_security], parameters=[*part_params, pinned_read], errors=(401, 403, 404, 503))
    part_response = doc["paths"][part_path]["get"]["responses"]["200"]
    part_response["content"] = binary
    part_response["headers"] = {**part_response["headers"], "X-Part-SHA256": {"schema": digest, "required": True}}
    operation(imports + "/{id}", "delete", "deleteDocumentImport", "Remove an owned import and its parts",
        code=204, security=file_mutation, parameters=[upload_id, file_origin], errors=(401, 403, 404, 409, 503))
    operation(base + "/documents/{id}/chapters/{n}", "get", "readDocumentChapter", "Read one authorized chapter or original page",
        ref("DocumentChapter"), security=[{}, *session_security],
        parameters=[upload_id, param("n", integer(0, 1999), "path", True), pinned_read], errors=(401, 403, 404, 413, 422, 503),
        description="Zero-based. Requires both read and host. Rechecked after extraction. A PDF response contains one JPEG and any native text.")
    operation(base + "/documents/{id}/permit", "get", "checkDocumentPermit", "Check live reading rights without delivering text",
        ref("DocumentPermit"), security=[{}, *session_security], parameters=[upload_id, pinned_read], errors=(401, 403, 404, 503))
    operation(base + "/me/documents/{id}", "delete", "purgeDocument", "Revoke an owned revision and queue removal",
        obj({"purgeId": uuid}), security=mutation_security, parameters=[upload_id, origin], errors=(401, 403, 404, 503),
        description="Replays by the same owner return the original receipt even after physical removal. No text or file URLs.")
    operation(base + "/glossaries/{version}", "get", "getGlossary", "Read a locked glossary version",
        ref("GlossarySnapshot"), security=[{}, *session_security],
        parameters=[param("version", identifier, "path", True), pinned_read], errors=(401, 403, 404))
    operation(base + "/admin/glossaries", "post", "publishGlossary", "Publish an immutable glossary",
        ref("GlossarySnapshot"), body=obj(release), security=admin_security, body_limit=2097152,
        errors=(401, 409, 413, 415, 503))
    operation(base + "/me/glossaries", "post", "preferTerms", "Pin personal choices from an existing publication",
        ref("GlossarySnapshot"), security=mutation_security, parameters=[origin],
        body=obj({"baseVersion": identifier, "preferredIds": array(identifier, 64, 1, unique=True)}),
        errors=(401, 403, 404, 409, 413, 415), body_limit=65536)
    operation(base + "/me/documents/{id}/terms", "post", "resolveTerms", "Match terms in authorized blocks of one chapter",
        array(ref("TermMatch"), 256), security=mutation_security, parameters=[upload_id, origin],
        body=obj({"glossaryVersion": identifier, "sourceIds": array(source_block, 32, 1, unique=True)}),
        errors=(401, 403, 404, 413, 415, 422, 503), body_limit=65536,
        description="UTF-16 offsets within each block. Conflicts have no winning translation. Does not send text to a model.")
    opt_in = {"consent": {"const": True}}
    # Private versions contain reader-supplied terms with no attributed public source.
    schemas["PersonalGlossaryTerm"] = obj({**schemas["GlossaryTerm"]["properties"],
        "sourceIds": array(identifier, 16, unique=True)})
    schemas["GlossarySnapshot"]["properties"]["terms"] = array(ref("PersonalGlossaryTerm"), 256, 1)
    operation(base + "/me/glossaries", "get", "personalGlossaryVersions", "List personal glossary versions",
        obj({"versions": array(identifier, 256)}), security=session_security, parameters=[pinned_read], errors=(401, 403))
    operation(base + "/me/glossaries/import", "post", "importGlossary", "Preview or save a private CSV glossary",
        obj({"version": nullable(identifier), "added": integer(), "changed": integer(), "unchanged": integer(),
             "conflicts": array(string(120), 256)}), security=mutation_security, parameters=[origin],
        body=obj({"baseVersion": identifier, "csv": string(65536, 1), "dryRun": boolean}), body_limit=65536,
        errors=(401, 403, 404, 409, 413, 415, 503), description="Header original,translation,universe. Conflicts block import.")
    editorial_path = base + "/me/translations/{id}"
    editorial_segment = editorial_path + "/segments/{ordinal}"
    ordinal_param = param("ordinal", integer(), "path", True)
    edit_errors = (401, 403, 404, 409, 413, 415, 503)
    schemas["TranslationFinding"] = obj({"code": string(), "severity": enum("warning","error"),
        "message": string(), "reason": nullable(string(500))})
    editorial = {"editVersion": integer(), "locked": boolean, "reviewed": boolean,
        "note": nullable(string(2000)), "candidate": nullable(string()), "findings": array(ref("TranslationFinding")),
        "alignmentVersion": integer(), "sourceIds": array(integer(),32), "targetIds": array(integer(),32)}
    operation(editorial_segment + "/revise", "post", "reviseTranslation", "Append a revision at the expected version",
        obj({"version": integer()}), security=mutation_security, parameters=[upload_id, ordinal_param, origin],
        body=obj({"action": enum("edit","lock","unlock","restore","accept","reject","note","dismiss","review"),
            "baseVersion": integer(), "text": string(12000), "restoreVersion": integer(), "code": string()},
            ["action","baseVersion"]), body_limit=65536, errors=edit_errors)
    operation(editorial_segment + "/history", "get", "translationHistory", "Read revision history, newest first",
        obj({"items": array(obj({"version": integer(), "action": string(), "text": string(),
            "note": nullable(string(2000)), "locked": boolean, "reviewed": boolean,
            "createdAt": nullable(timestamp), "glossaryVersion": identifier}),50), "total": integer()}),
        security=session_security, parameters=[upload_id, ordinal_param, pinned_read, *pagination(50,10000)],
        errors=(401,403,404,409,413,503))
    operation(editorial_path + "/alignment", "post", "saveAlignment", "Save or reset an ordered paragraph mapping",
        obj({"alignmentId": uuid, "version": integer()}), security=mutation_security, parameters=[upload_id,origin],
        body=obj({"expectedVersion": integer(), "sourceIds": array(integer(),32,1,True),
            "targetIds": array(integer(),32,0,True), "reset": boolean},["expectedVersion","sourceIds","targetIds"]),
        body_limit=65536, errors=edit_errors)
    operation(editorial_path + "/impact", "post", "translationImpact", "Find translated and locked glossary ranges",
        obj({"ordinals": array(integer()), "lockedOrdinals": array(integer())}), security=mutation_security,
        parameters=[upload_id,origin], body=obj({"glossaryVersion": identifier, "termIds": array(identifier,64,0,True)}),
        body_limit=65536, errors=edit_errors)
    operation(editorial_path + "/export", "get", "exportTranslation", "Export permission-checked reader files",
        obj({"filename": string(), "content": string(), "mediaType": string()}), security=session_security,
        parameters=[upload_id,pinned_read,param("format",enum("translation","bilingual","glossary","notes"),"query",True)],
        errors=(401,403,404,409,413,503))

    translation = base + "/me/translations"
    local = {"model": string(200, 1), "provider": {"const": "ollama"}, "tariffVersion": identifier}
    scope = enum("selection", "chapter", "book")
    fee = {"currency": {"const": "CNY"}, "maxCost": string(), "estimatedTokens": integer()}
    translation_info = {**local, "revisionId": uuid, "scope": scope, "glossaryVersion": identifier}
    schemas["TranslationQuote"] = obj({**translation_info, **fee, "quoteId": uuid,
        "segments": integer(1, 200000), "expiresAt": timestamp})
    schemas["TranslationPlan"] = obj({"revisionId": uuid, "scope": scope, "chapter": integer(),
        "fromBlock": integer(), "toBlock": integer(), "glossaryVersion": identifier,
        "parentJobId": uuid, "ordinals": array(integer(), 1000, 1, True)}, ["revisionId", "scope"])
    metered = {"inputTokens": integer(), "outputTokens": integer(), "cachedTokens": integer()}
    schemas["TranslationJob"] = obj({"jobId": uuid, "revisionId": uuid, "scope": scope,
        "model": local["model"], "provider": local["provider"], "glossaryVersion": identifier,
        "createdAt": timestamp, "status": enum("queued", "running", "succeeded", "paused", "failed",
            "interrupted", "cancelled", "review_required"), "version": integer(1), "completed": integer(),
        "total": integer(1), "cacheHits": integer(), "failedOrdinal": nullable(integer()),
        "reason": nullable(string()), "parentJobId": nullable(uuid), "canExport": boolean,
        "pendingAttemptId": nullable(uuid),
        "usage": obj({**fee, **metered, "cost": string()})})
    segment = {"ordinal": integer(), "chapter": integer(), "block": integer(), "source": nullable(string()),
               "target": nullable(string()), "termIds": array(identifier, 256)}
    schemas["TranslationSegment"] = obj({**segment, **editorial}, list(segment))
    read_errors = (401, 403, 404, 409, 413, 503)
    job_errors = (*read_errors, 415, 422)
    job_params = [upload_id, pinned_read]
    operation(translation + "/capabilities", "get", "translationCapabilities", "Check local engine and permission",
        obj({**local, "enabled": boolean, "canTranslate": boolean, "canExport": boolean}), security=session_security,
        parameters=[pinned_read, param("revisionId", uuid, required=True)], errors=read_errors)
    operation(translation + "/quote", "post", "quoteTranslation", "Estimate a private translation before consent",
        ref("TranslationQuote"), security=mutation_security, parameters=[origin], body=ref("TranslationPlan"),
        body_limit=65536, errors=job_errors, description="Book omits indices. Chapter takes chapter. "
        "Selection takes chapter and inclusive block indices, or parentJobId and ordinals for candidates. "
        "All indices start at zero. The estimate expires after 15 minutes.")
    operation(translation, "post", "startTranslation", "Confirm an estimate exactly once", ref("TranslationJob"),
        body=obj({"quoteId": uuid, **opt_in, "idempotencyKey": uuid}), security=mutation_security,
        parameters=[origin], body_limit=65536, errors=job_errors)
    operation(translation, "get", "listTranslations", "List recent authorized jobs", obj({
        "items": array(ref("TranslationJob"), 100)}), security=session_security, parameters=[pinned_read], errors=read_errors)
    operation(editorial_path, "get", "translationJob", "Read progress and recorded usage", ref("TranslationJob"),
        security=session_security, parameters=job_params, errors=read_errors)
    operation(editorial_path + "/control", "post", "controlTranslation", "Change state at the expected version",
        ref("TranslationJob"), body=obj({"action": enum("pause", "resume", "cancel", "retry"),
        "expectedVersion": integer(1)}), security=mutation_security, parameters=[origin, upload_id],
        body_limit=65536, errors=job_errors)
    operation(editorial_path + "/chapters", "get", "translationChapters", "Locate the first segment in each chapter",
        obj({"items": array(obj({"chapter": integer(), "ordinal": integer()}))}), security=session_security,
        parameters=job_params, errors=read_errors)
    operation(editorial_path + "/segments", "get", "translationSegments", "Read private parallel text and review cues",
        obj({"items": array(ref("TranslationSegment"), 50), "total": integer(), "offset": integer(), "limit": integer()}),
        security=session_security, parameters=[*job_params, *pagination(50, 200000)], errors=read_errors)
    progress = editorial_path + "/events"
    operation(progress, "get", "translationEvents", "Replay progress counters or receive the latest snapshot",
        security=session_security, parameters=[*job_params, param("Last-Event-ID", integer(), "header")],
        errors=read_errors, description="Finite event-stream response. The progress event ID is the job version. "
        "After 128 retained versions the server returns the current snapshot. No source or translated text.")
    doc["paths"][progress]["get"]["responses"]["200"]["content"] = {"text/event-stream": {"schema": string()}}
    operation(base + "/admin/translation-attempts/{id}/reconcile", "post", "reconcileTranslation",
        "Record a verified receipt without redispatch", obj({"state": enum("not_sent", "settled")}),
        security=admin_security, parameters=[upload_id], errors=(401, 404, 409, 413, 415, 503), body_limit=2097152,
        body=obj({"receiptId": string(64, 1), "notSent": boolean, **metered}, ["receiptId", "notSent"]),
        description="Provide all three token counts for confirmed delivery and none if confirmed not sent.")

    operation(base + "/me/documents/links", "post", "linkReadingState", "Enable synchronization for one revision",
        obj({"revisionId": uuid}), security=mutation_security, parameters=[origin],
        body={"oneOf": [obj({**opt_in, "matchKey": digest}), obj({**opt_in, "revisionId": uuid})]},
        errors=(401, 403, 404, 413, 415, 503), body_limit=65536,
        description="An account-scoped local file match key only enables position sync. Hosted owner revisions also allow annotations.")
    reading = base + "/me/documents/{id}/state"
    operation(reading, "get", "getReadingState", "Read the current position and annotations", ref("ReadingState"),
        security=session_security, parameters=[upload_id, pinned_read], errors=(401, 403, 404, 503))
    operation(reading, "put", "saveReadingState", "Save a position and annotation changes at an expected version",
        ref("ReadingState"), body=ref("ReadingMutation"), security=mutation_security, parameters=[upload_id, origin],
        errors=(401, 403, 404, 409, 413, 415, 503), body_limit=65536)
    conflict = doc["paths"][reading]["put"]["responses"]["409"]
    conflict["description"] = "Current state after a concurrent change, deleted ID or mutation ID conflict."
    conflict["content"]["application/json"]["schema"] = ref("ReadingState")
    operation(base + "/admin/imports", "post", "importDataset", "Atomically import validated metadata", ref("ImportResult"),
        body=ref("Dataset"), security=admin_security, parameters=[key], errors=(401, 409, 413, 415, 503), body_limit=2097152,
        description="Omitted key defaults to a dataset content hash. Equal key and body replay the previous result. Referenced sources and entities must be included. Omitted works are retained.")
    operation(base + "/admin/imports", "get", "importHistory", "Read the most recent 100 import jobs", obj({"items": array(ref("ImportJob"), 100)}),
              security=admin_security, errors=(401, 503))
    operation(base + "/auth/session", "get", "currentSession", "Read the current or anonymous session", ref("Session"))
    for route, input_type, code in (("register", "Registration", 201), ("login", "Login", 200)):
        operation(base + "/auth/" + route, "post", route, "Create an authenticated session", ref("Session"),
            body=ref(input_type), code=code, parameters=[origin], body_limit=8192, errors=(401, 403, 409, 413, 415, 429),
            description="Sets the session cookie and rotates any previous session. If already signed in, supply that session's X-CSRF-Token. Usernames are normalized to lowercase.")
    operation(base + "/auth/logout", "post", "logout", "Revoke the current session and clear its cookie", code=204, parameters=[origin],
        security=[{}, {"SessionCookie": [], "CsrfToken": []}], errors=(403, 413),
        description="Anonymous logout is idempotent. Authenticated logout requires CSRF; Origin is always required.")
    operation(base + "/me/shelf", "get", "myShelf", "Read the current account's bookshelf", ref("Shelf"), security=session_security, errors=(401,))
    shelf_id = param("workId", identifier, "path", True)
    operation(base + "/me/shelf/{workId}", "put", "putShelfItem", "Create or update one versioned shelf item", ref("ShelfItem"),
        body=ref("ShelfChange"), security=mutation_security, parameters=[shelf_id, origin], errors=(401, 403, 404, 409, 413, 415), body_limit=65536,
        description="expectedVersion=0 creates; existing records require their current version. Version counters are monotonic per account, including delete/recreate.")
    operation(base + "/me/shelf/{workId}", "delete", "deleteShelfItem", "Delete a shelf item at its current version", code=204,
        security=mutation_security, parameters=[shelf_id, origin, param("expectedVersion", integer(1), required=True)], errors=(401, 403, 404, 409))
    operation(base + "/me/shelf/import", "post", "importShelf", "Explicitly merge a guest bookshelf", ref("ShelfImportResult"),
        body=ref("ShelfImport"), security=mutation_security, parameters=[origin], errors=(401, 403, 404, 409, 413, 415), body_limit=131072,
        description="Up to 500 distinct works. Existing account statuses win. Missing works or capacity overflow roll back the entire import.")
    operation(base + "/me/recommendations", "post", "accountRecommendations", "Recommend using account read exclusions", ref("RecommendationResponse"),
        body=ref("AccountRecommendationRequest"), security=mutation_security, parameters=[origin], body_limit=65536,
        errors=(401, 403, 413, 415, 422, 502, 503, 504),
        description="Java loads read work IDs from the database, forwards only query constraints to the fixed Agent origin, and validates its bounded response. No account IDs, cookies or credentials reach Python.")
    runs = base + "/me/recommendation-runs"
    run_id = param("id", uuid, "path", True)
    cursor = param("after", integer(0, 40), description="Last committed event already received; default zero. A cursor ahead of the run is invalid.")
    operation(runs, "post", "createRecommendationRun", "Persist and enqueue an account recommendation run", ref("CreateRunResult"),
        code=202, body=ref("AccountRecommendationRequest"), security=mutation_security,
        parameters=[origin, {**key, "required": True}], errors=(401, 403, 409, 413, 415, 422, 429, 503), body_limit=65536,
        description="The first creation freezes server read exclusions. Equal owner, key and normalized caller input replay the same run even after shelf changes. Limits: 2 active and 100 retained runs per account, 20 queued and 2 executing globally. No automatic replay of external model work.")
    operation(runs, "get", "myRecommendationRuns", "List private execution history without result bodies", ref("RunPage"),
        security=session_security, parameters=pagination(50, 100), errors=(401,))
    operation(runs + "/{id}", "get", "myRecommendationRun", "Read an owned execution and frozen result", ref("RunDetail"),
        security=session_security, parameters=[run_id], errors=(401, 404))
    operation(runs + "/{id}/cancel", "post", "cancelRecommendationRun", "Cancel active work or return its already terminal state", ref("RunDetail"),
        security=mutation_security, parameters=[run_id, origin], errors=(401, 403, 404, 413),
        description="Completion and cancellation serialize: exactly one terminal event wins. Cancellation does not undo completed reads or provider calls already made.")
    operation(runs + "/{id}", "delete", "deleteRecommendationRun", "Delete a terminal run, result and event history", code=204,
        security=mutation_security, parameters=[run_id, origin], errors=(401, 403, 404, 409),
        description="Active runs and terminal records whose live HTTP claim is still being released return RUN_ACTIVE. Once cleanup finishes, deleting a terminal record also releases its history slot and idempotency key.")
    operation(runs + "/{id}/events", "get", "recommendationRunEvents", "Read committed events after a sequence cursor", ref("RunEventPage"),
        security=session_security, parameters=[run_id, cursor], errors=(401, 404))
    operation(runs + "/{id}/stream", "get", "streamRecommendationRunEvents", "Stream committed run events with cursor-based replay",
        security=session_security, parameters=[run_id, cursor,
            param("Last-Event-ID", string(2, 1, pattern="^(0|[1-9][0-9]?)$"), "header",
                  description="Last received sequence; must agree with after when both are explicitly supplied.")],
        errors=(401, 404, 503),
        description="SSE subscription configured with a 20-second timeout; blocking network writes remain subject to Servlet container behavior. id is sequence, event is run, and data is one RunEvent. Heartbeat comments do not advance the cursor. Only committed events are sent, session validity is rechecked, terminal delivery closes the stream, and disconnect does not cancel the job. Errors after headers close the stream; reconnect or GET detail verifies current state.")
    doc["paths"][runs + "/{id}/stream"]["get"]["responses"]["200"]["content"] = {
        "text/event-stream": {"schema": {"type": "string"},
            "x-event-schema": ref("RunEvent"),
            "example": 'id: 1\nevent: run\ndata: {"sequence":1,"type":"accepted","createdAt":"2026-10-22T00:00:00Z","data":{"status":"queued"}}\n\n'}}
    route_id = param("id", identifier, "path", True)
    plan_id = param("id", uuid, "path", True)
    operation(base + "/reading-routes", "get", "readingRoutes", "Browse source-backed reading routes", ref("ReadingRoutePage"),
        parameters=[param("category", category), param("entity", identifier)], errors=(413,))
    operation(base + "/reading-routes/{id}", "get", "readingRoute", "Read a route and its ordered source-linked steps", ref("ReadingRouteDetail"),
        parameters=[route_id], errors=(404, 409, 413))
    operation(base + "/reading-plans/preview", "post", "guestReadingPlan", "Preview a route using explicit guest read IDs", ref("ReadingPlanPreview"),
        body=ref("GuestReadingPlanRequest"), errors=(404, 409, 413, 415), body_limit=65536,
        description="Selects the prefix ending at targetWorkId. Missing verified Chinese editions block the route without deleting steps. No account write occurs.")
    operation(base + "/me/reading-plans/preview", "post", "accountReadingPlanPreview", "Preview using only server-owned read progress", ref("ReadingPlanPreview"),
        body=ref("ReadingPlanRequest"), security=mutation_security, parameters=[origin],
        errors=(401, 403, 404, 409, 413, 415), body_limit=65536)
    operation(base + "/me/reading-plans", "post", "saveReadingPlan", "Save an immutable route and evidence snapshot", ref("SaveReadingPlanResult"),
        body=ref("SaveReadingPlanRequest"), security=mutation_security, parameters=[origin],
        errors=(401, 403, 404, 409, 413, 415, 422), body_limit=65536,
        description="expectedRevision must match the current route. Equal owner, route, target, Chinese flag and revision reuse the existing plan. Account locking enforces a 20-plan cap. Blocked routes cannot create a plan. Saved snapshots are bounded to 256 KiB.")
    operation(base + "/me/reading-plans", "get", "myReadingPlans", "Read private plans with current server bookshelf progress", ref("SavedReadingPlanPage"),
        security=session_security, errors=(401, 413))
    operation(base + "/me/reading-plans/{id}", "get", "myReadingPlan", "Read an owned plan and its stale indicator", ref("SavedReadingPlan"),
        security=session_security, parameters=[plan_id], errors=(401, 404, 413))
    operation(base + "/me/reading-plans/{id}", "delete", "deleteReadingPlan", "Delete an owned immutable plan", code=204,
        security=mutation_security, parameters=[plan_id, origin], errors=(401, 403, 404))
    operation(base + "/works/{id}/review-context", "get", "reviewContext", "Read editable values and content precondition", ref("ReviewContext"), parameters=[work_id], errors=(404, 422))
    operation(base + "/works/{id}/history", "get", "workHistory", "Read approved public changes without submitter identity or private notes", ref("HistoryPage"),
        parameters=[work_id, *pagination()], errors=(404, 422))
    operation(base + "/me/corrections", "post", "submitCorrection", "Submit an evidence-backed correction", ref("Correction"), code=201,
        body=ref("CorrectionSubmission"), security=mutation_security, parameters=[origin, {**key, "required": True}],
        errors=(401, 403, 404, 409, 413, 415, 422), body_limit=32768,
        description="At most 20 pending proposals per owner. Equal owner/key/payload replays with 201; a changed payload conflicts. Sources must be linked to the work. Notes and locators become public only after approval; reason and reviewNote remain private.")
    for prefix, security in (("me", session_security), ("admin", admin_security)):
        operation(base + "/" + prefix + "/corrections", "get", prefix + "Corrections", "Read a stable paginated correction queue", ref("CorrectionPage"),
            security=security, parameters=[param("status", correction_status), *pagination()], errors=(401, 422, 503) if prefix == "admin" else (401, 422))
        operation(base + "/" + prefix + "/corrections/{id}", "get", prefix + "Correction", "Read correction detail", ref("AdminCorrectionDetail" if prefix == "admin" else "Correction"),
            security=security, parameters=[param("id", uuid, "path", True)], errors=(401, 404, 422, 503) if prefix == "admin" else (401, 404, 422))
    operation(base + "/admin/corrections/{id}/review", "post", "reviewCorrection", "Approve atomically or reject a pending correction", ref("Correction"),
        body=ref("ReviewDecision"), security=admin_security, parameters=[param("id", uuid, "path", True)],
        errors=(401, 404, 409, 413, 415, 422, 503), body_limit=16384,
        description="Approval compares the work-plus-sources fingerprint and commits the update, decision and public history together. Stale proposals can only be rejected. Exact decision/note retries return the recorded result; different closed decisions conflict.")
    return doc


def agent_document():
    from loreatlas_agent.api import create_app
    return create_app().openapi()


def exports():
    return {"catalogue.json": document(), "agent.json": agent_document()}


def serialize(value):
    return json.dumps(value, ensure_ascii=False, indent=2) + "\n"


if __name__ == "__main__":
    destination = ROOT / "docs/openapi"
    destination.mkdir(parents=True, exist_ok=True)
    for name, payload in exports().items():
        (destination / name).write_text(serialize(payload))
        print("Exported", name)
