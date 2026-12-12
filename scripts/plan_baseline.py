"""Read-only compatibility checks against the pinned handoff, without Git or a DB."""
from collections import Counter
import hashlib
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
HANDOFF = "3f049dc4834844cca607fc61c1867043dfa223f7"


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def baseline(sha):
    fixed = read_json(ROOT / "docs/fixtures/plan-baseline.json")
    if sha != HANDOFF or fixed["sha"] != HANDOFF:
        raise ValueError("Unknown LoreAtlas baseline SHA")
    return fixed


def check_body_fields(document, route, operation, expected):
    # The handoff has only JSON objects and arrays with local schema references.
    # Follow the frozen paths, so a new optional subobject can have its own rules.
    def resolve(schema):
        seen = set()
        while "$ref" in schema:
            ref = schema["$ref"]
            if ref in seen or not ref.startswith("#/components/schemas/"):
                raise RuntimeError(f"Unsupported request schema reference: {route}")
            seen.add(ref)
            target = document["components"]["schemas"].get(ref.removeprefix("#/components/schemas/"), {})
            schema = {**target, "required": [*target.get("required", []), *schema.get("required", [])]}
        return schema

    content = operation["requestBody"].get("content", {})
    root = resolve(content.get("application/json", {}).get("schema", {}))
    for path, fields in expected.items():
        schema = root
        for step in path.split(".")[1:]:
            schema = resolve(schema.get("properties", {}).get(step.removesuffix("[]"), {}))
            if step.endswith("[]"):
                schema = resolve(schema.get("items", {}))
        removed = fields.keys() - schema.get("properties", {}).keys()
        added = {key for key in schema.get("required", []) if not fields.get(key)}
        if removed or added:
            raise RuntimeError(f"Request body incompatible: {route} {path}, "
                               f"removed={sorted(removed)}, newly required={sorted(added)}")


def check_operations(document, expected):
    for route, old in expected.items():
        verb, path = route.split()
        item = document["paths"].get(path, {})
        operation = item.get(verb.lower(), {})
        if operation.get("operationId") != old["operationId"]:
            raise RuntimeError(f"Missing or renamed baseline operation: {route}")
        if not set(old["responses"]).issubset(operation["responses"]):
            raise RuntimeError(f"Missing baseline response status: {route}")

        # A new optional input is compatible. Requiring it would break old callers.
        inputs = {p["in"] + ":" + p["name"]: p.get("required", False)
                  for source in (item, operation) for p in source.get("parameters", [])}
        if "requestBody" in operation:
            inputs["body"] = operation["requestBody"].get("required", False)
        if not old["inputs"].keys() <= inputs.keys() or any(
                required and not old["inputs"].get(name) for name, required in inputs.items()):
            raise RuntimeError(f"Removed input or added requirement: {route}")
        if "body" in old["inputs"]:
            check_body_fields(document, route, operation, old["bodyFields"])


def check_migrations(directory, expected):
    for name, digest in expected.items():
        path = directory / name
        # Ignore the checkout's platform line endings, like Flyway.
        if not path.is_file() or hashlib.sha256(path.read_bytes().replace(b"\r\n", b"\n")).hexdigest() != digest:
            raise RuntimeError(f"Missing or edited Flyway migration: {name}")
    for path in directory.rglob("V*__*.sql"):
        version = re.fullmatch(r"V(\d+)(?:[._]\d+)*__.+\.sql", path.name)
        if version and int(version[1]) <= 5 and (path.parent != directory or path.name not in expected):
            raise RuntimeError(f"Unexpected migration in frozen Flyway history: {path.name}")


def check_seed(seed, routes, fixed):
    permissions = {"metadata": True, "embedding": False, "llmContext": False, "fullText": False}
    for source in seed["sources"]:
        actual = source.get("permissions")
        if (not isinstance(actual, dict) or actual.keys() != permissions.keys()
                or any(actual[key] is not value for key, value in permissions.items())):
            raise RuntimeError("Source permissions must remain metadata-only")
    if any(work.get("siteReadable") is not False for work in seed["works"]):
        raise RuntimeError("Catalogue v1 requires siteReadable=false")

    editions = [edition for work in seed["works"] for edition in work["editions"]]
    records = {**seed, "editions": editions, "routes": routes["routes"]}
    for field, ids in fixed["ids"].items():
        if not set(ids).issubset(item["id"] for item in records[field]):
            raise RuntimeError(f"Missing baseline IDs in {field}")
    counts = fixed["counts"]
    categories = Counter(work["category"] for work in seed["works"])
    if any(categories[key] < minimum for key, minimum in counts["categoryCounts"].items()):
        raise RuntimeError("Catalogue category below baseline")
    if sum(len(work["entities"]) for work in seed["works"]) < counts["relationships"]:
        raise RuntimeError("Catalogue relationships below baseline")
    if sum(e["language"] == "zh-CN" and e["verification"] == "verified"
           for e in editions) < counts["verifiedChineseEditions"]:
        raise RuntimeError("Verified Chinese editions below baseline")


def check_baseline(root=ROOT):
    fixed = baseline(HANDOFF)
    for service, operations in fixed["schema"].items():
        check_operations(read_json(root / "docs/openapi" / f"{service}.json"), operations)
    check_migrations(root / "apps/api/src/main/resources/db/migration", fixed["migrations"])
    check_seed(read_json(root / "data/catalogue.v1.json"), read_json(root / "data/reading-routes.v1.json"), fixed)
