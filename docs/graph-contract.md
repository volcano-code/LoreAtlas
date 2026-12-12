# Bibliographic graph API (Phase 1 foundation)

This is a read-only projection of existing, source-checked work/entity relations.
Sharing a book does not assert an alliance, rivalry, meeting, chronology, or other
in-universe relationship. No novel text, generated lore, new source permissions,
or database migration is introduced.

## Request

`GET /api/v1/graph?entity=horus-lupercal&category=30k&depth=2&limit=20`

- `entity`: required stable character/faction ID, `[a-z0-9][a-z0-9-]{0,119}`.
- `category`: optional `fantasy`, `aos`, `30k`, or `40k`; omitted/empty means all
  categories supported by the root entity. An incompatible category is rejected.
- `depth`: integer 1 or 2, default 2. Depth 1 includes the root entity and its
  directly associated works. Depth 2 additionally includes other entities attached
  to those selected works. It does not expand a second set of works.
- `limit`: integer 1–40, default 20; limits directly associated works.

Errors use the existing `{error:{code,message},requestId}` envelope. Missing or
malformed values, unsupported depths/limits/categories produce 400
`INVALID_REQUEST`. Unknown roots produce 404 `ENTITY_NOT_FOUND`; an incompatible
category produces 400 `ENTITY_CATEGORY_MISMATCH`. Snapshot capacity errors retain
413 `SNAPSHOT_CAPACITY_EXCEEDED`. Inconsistent or non-metadata relation evidence
produces 409 `GRAPH_UNAVAILABLE`, never a partially trusted graph. Unexpected
failures return 500 `INTERNAL_ERROR` with a request ID for correlation.

## Response

The OpenAPI response schema is [`BibliographicGraph`](openapi/catalogue.json#/components/schemas/BibliographicGraph).
This synthetic empty-neighbourhood example uses a placeholder revision.

```json
{
  "schemaVersion": 1,
  "kind": "bibliographic",
  "rootEntityId": "synthetic-root",
  "category": "30k",
  "depth": 2,
  "limit": 20,
  "revision": "0000000000000000000000000000000000000000000000000000000000000000",
  "truncated": false,
  "counts": {"works": 0, "entities": 1, "relations": 0},
  "limits": {"maxWorks": 20, "maxEntities": 80, "maxEdges": 200},
  "nodes": [{
    "id": "entity:synthetic-root",
    "recordId": "synthetic-root",
    "kind": "character",
    "name": "Synthetic root",
    "englishName": "Synthetic root",
    "category": null,
    "categories": ["30k"],
    "chineseTitleStatus": null,
    "verifiedChinese": null
  }],
  "edges": [],
  "sources": []
}
```

`category` is null when unfiltered. `revision` is the existing complete catalogue
snapshot hash (64 lowercase hexadecimal digits). Changes to any catalogue metadata,
entity, work, or source may change it.

Each node has these fields:

| Field | Meaning |
| --- | --- |
| `id` | `entity:<recordId>` or `work:<recordId>`; graph endpoint ID |
| `recordId` | Original entity/work ID, suitable for existing detail/search links |
| `kind` | `character`, `faction`, or `work` |
| `name` | Entity name, or work Chinese label when available, otherwise original title |
| `englishName` | Entity English name or original work title |
| `category` | Work category; null for entities |
| `categories` | Entity categories, or a singleton list for a work |
| `chineseTitleStatus` | Work label's existing `official/working/none`; null for entities |
| `verifiedChinese` | Existing work edition verification flag; null for entities |

Each edge has `id`, `source`, `target`, `role`, `evidenceIds`, and `reviewStatus`.
`id` is `relation:<workId>:<entityId>`; `source` always names an entity node and
`target` a work node. `role` retains `protagonist/major_support/setting`;
`reviewStatus` is `source_checked`. All edge endpoints exist in `nodes` and every
evidence ID resolves in `sources`. `sources` contains exactly the existing Source
records cited by visible edges, retaining all original permission flags and URLs.
Each cited source must allow metadata only (`metadata=true`, `embedding=false`,
`llmContext=false`, `fullText=false`) and use HTTPS with a host, no user info and
either port 443 or no explicit port.
Chinese labels must not be displayed as verified published translations unless the
existing edition verification supports that statement.

## Determinism, consistency and limits

The graph uses one existing bounded atomic catalogue snapshot. No per-edge network
calls, separate mutable index, model calls, account data, or client-selected source
URLs are used. Source permissions are checked rather than changed.

Candidate works are ordered by ID and the first `limit` are selected. The root node
and its edges are retained first. At depth 2, secondary relations are considered in
work-ID then entity-ID order. A maximum of 80 entity nodes (including the root) and
200 edges may be returned. A secondary edge is omitted if either limit would be
exceeded; its previously unseen entity is omitted with it. Nodes and edges are
finally ordered by their graph IDs; sources are ordered by source ID.

`truncated=true` means eligible works or depth-2 edges were omitted by these bounds.
It does not claim a complete graph. `counts` describes visible arrays only. A valid
root with no matching works returns just that root, zero edges/sources, and
`truncated=false`. Depth 1 does not count intentionally unexpanded secondary
relations as truncation. The full snapshot's 500-work/500-entity/2000-source/4-MiB
capacity limit remains in force; overflow never silently becomes a smaller corpus.

## UI semantics

The `/graph` page should label this as a book/entity relationship view, show source
evidence for selected connections, provide existing work-detail links, disclose
truncation, and explain that co-occurrence in a book is not an in-universe relation.
Loading/error/empty states must remain explicit. A stale request after changing
entity, category, or depth must not overwrite the current selection.
