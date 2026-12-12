"""Validate packaged reading routes against the actual bibliographic catalogue.

This checks references and evidence boundaries, not literary chronology or the
truth of a publisher page. Field-level source review lives in source-audit.m5.json.
"""
import argparse
import collections
import json
import re
import unicodedata
from pathlib import Path


CATEGORIES = {"fantasy", "aos", "30k", "40k"}
ORDER_BASES = {"publisher_series", "publisher_collection", "editorial"}
MAX_FILE_BYTES = 256 * 1024


def check(condition, message):
    if not condition:
        raise ValueError(message)


def fields(value, expected, label):
    check(isinstance(value, dict), f"{label} must be an object")
    check(set(value) == set(expected), f"{label} has missing or unknown fields")


def text(value, maximum, label):
    check(isinstance(value, str) and bool(value.strip()) and len(value) <= maximum,
          f"invalid {label}")
    check(not any(unicodedata.category(c) == "Cc" for c in value), f"control character in {label}")


def identifier(value, label):
    check(isinstance(value, str) and len(value) <= 120
          and re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", value) is not None,
          f"invalid {label} ID")


def ids(values, minimum, maximum, label):
    check(isinstance(values, list) and minimum <= len(values) <= maximum, f"invalid {label} count")
    for value in values:
        identifier(value, label)
    check(len(set(values)) == len(values), f"duplicate {label} ID")
    return set(values)


def validate(route_data, catalogue):
    fields(route_data, {"schemaVersion", "datasetVersion", "routes"}, "route file")
    check(type(route_data["schemaVersion"]) is int and route_data["schemaVersion"] == 1,
          "route schemaVersion must be 1")
    text(route_data["datasetVersion"], 100, "route datasetVersion")
    routes = route_data["routes"]
    check(isinstance(routes, list) and 1 <= len(routes) <= 20, "invalid route count")
    sources = {item["id"]: item for item in catalogue["sources"]}
    entities = {item["id"]: item for item in catalogue["entities"]}
    works = {item["id"]: item for item in catalogue["works"]}
    check(len(sources) == len(catalogue["sources"]), "duplicate catalogue source ID")
    check(len(entities) == len(catalogue["entities"]), "duplicate catalogue entity ID")
    check(len(works) == len(catalogue["works"]), "duplicate catalogue work ID")
    route_ids = set()
    referenced_works = set()
    total_steps = 0
    for route in routes:
        fields(route, {"id", "title", "category", "entityIds", "summary", "orderBasis",
                       "orderExplanation", "sourceIds", "steps"}, "route")
        identifier(route["id"], "route")
        check(route["id"] not in route_ids, "duplicate route ID")
        route_ids.add(route["id"])
        text(route["title"], 200, "route title")
        text(route["summary"], 1200, "route summary")
        text(route["orderExplanation"], 1200, "route orderExplanation")
        check(isinstance(route["category"], str) and route["category"] in CATEGORIES,
              "invalid route category")
        check(isinstance(route["orderBasis"], str) and route["orderBasis"] in ORDER_BASES,
              "invalid route orderBasis")
        route_sources = ids(route["sourceIds"], 1, 100, "route source")
        check(route_sources <= sources.keys(), "unknown route source")
        for source_id in route_sources:
            check(sources[source_id]["permissions"]["metadata"] is True,
                  "route source does not permit metadata")
        route_entities = ids(route["entityIds"], 0, 50, "route entity")
        check(route_entities <= entities.keys(), "unknown route entity")
        check(all(route["category"] in entities[e]["categories"] for e in route_entities),
              "cross-category route entity")
        steps = route["steps"]
        check(isinstance(steps, list) and 2 <= len(steps) <= 12, "route requires 2 to 12 steps")
        step_work_ids = set()
        for step in steps:
            fields(step, {"workId", "reason", "evidenceIds"}, "route step")
            work_id = step["workId"]
            identifier(work_id, "route work")
            check(work_id in works, "unknown route work")
            check(work_id not in step_work_ids, "duplicate route work")
            step_work_ids.add(work_id)
            work = works[work_id]
            check(work["category"] == route["category"], "cross-category route work")
            text(step["reason"], 1200, "step reason")
            evidence = ids(step["evidenceIds"], 1, 100, "step evidence")
            check(evidence <= set(work["sourceIds"]), "step evidence is outside work sources")
            check(evidence <= route_sources, "step evidence is outside route sources")
        referenced_works.update(step_work_ids)
        total_steps += len(steps)
    return {
        "status": "passed",
        "schemaVersion": 1,
        "datasetVersion": route_data["datasetVersion"],
        "catalogueVersion": catalogue["datasetVersion"],
        "routes": len(routes),
        "steps": total_steps,
        "uniqueWorks": len(referenced_works),
        "categoryCounts": dict(collections.Counter(route["category"] for route in routes)),
        "orderBasisCounts": dict(collections.Counter(route["orderBasis"] for route in routes)),
        "note": "Offline reference and permission checks only; source and ordering facts are reviewed separately in data/source-audit.m5.json.",
    }


def no_duplicate_keys(pairs):
    result = {}
    for key, value in pairs:
        check(key not in result, f"duplicate JSON field: {key}")
        result[key] = value
    return result


def load_route_file(path):
    raw = Path(path).read_bytes()
    check(len(raw) <= MAX_FILE_BYTES, "route file exceeds 256 KiB")
    return json.loads(raw.decode("utf-8"), object_pairs_hook=no_duplicate_keys)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--routes", type=Path, default=Path(__file__).with_name("reading-routes.v1.json"))
    parser.add_argument("--catalogue", type=Path, default=Path(__file__).with_name("catalogue.v1.json"))
    args = parser.parse_args()
    catalogue = json.loads(args.catalogue.read_text(encoding="utf-8"))
    print(json.dumps(validate(load_route_file(args.routes), catalogue), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
