#!/usr/bin/env python3
"""Check OpenAPI validity, endpoint coverage, seed compatibility and snapshot drift."""
import importlib.util
import json
from pathlib import Path
import re

from openapi_spec_validator import validate
from contract_support import validate_component, validator_for
from plan_baseline import check_baseline

ROOT = Path(__file__).resolve().parents[1]


def check_graph_contract():
    node = {"id": "entity:root", "recordId": "root", "kind": "character", "name": "Root",
            "englishName": "Root", "categories": ["30k"], "category": None,
            "chineseTitleStatus": None, "verifiedChinese": None}
    work = {**node, "id": "work:book", "recordId": "book", "kind": "work", "category": "30k",
            "name": "Synthetic book", "englishName": "Synthetic book",
            "chineseTitleStatus": "working", "verifiedChinese": False}
    edge = {"id": "relation:book:root", "source": node["id"], "target": work["id"],
            "role": "setting", "evidenceIds": ["source-1"], "reviewStatus": "source_checked"}
    for component, valid, changes in (
        ("GraphNode", node, [{"id": "root"}, {"verifiedChinese": False}, {"category": "30k"}]),
        ("GraphNode", work, [{"id": "entity:book"}, {"verifiedChinese": None}, {"chineseTitleStatus": None}]),
        ("GraphEdge", edge, [{"id": "book:root"}, {"source": work["id"]}, {"target": node["id"]},
                             {"evidenceIds": []}, {"evidenceIds": ["a", "a"]}]),
    ):
        validator = validator_for("catalogue", f"#/components/schemas/{component}")
        if not validator.is_valid(valid):
            raise RuntimeError(f"{component} rejected a valid graph fixture")
        for change in changes:
            if validator.is_valid({**valid, **change}):
                raise RuntimeError(f"{component} accepted invalid {next(iter(change))}")
    print("PASS graph node variants, namespaced IDs, edge direction and evidence constraints")


def check_metadata_contract(seed):
    # The real dataset must remain valid, and relaxing the schema alone must also fail.
    work = seed["works"][0]
    source = seed["sources"][0]
    for component, valid, fields in (
        ("WorkInput", work, ("siteReadable",)),
        ("Permissions", source["permissions"], ("metadata", "fullText", "embedding", "llmContext")),
    ):
        validator = validator_for("catalogue", f"#/components/schemas/{component}")
        if not validator.is_valid(valid):
            raise RuntimeError(f"{component} rejected the legacy catalogue fixture")
        for field in fields:
            if validator.is_valid({**valid, field: not valid[field]}):
                raise RuntimeError(f"{component} relaxed the legacy {field} constraint")
    print("PASS legacy WorkInput and source permission counterexamples")


def check_document_access():
    validator = validator_for("catalogue", "#/components/schemas/DocumentAccessList")
    valid = {"workId": "work-a", "editionId": "edition-a",
             "revisionId": "01234567-1234-4567-89ab-0123456789ab", "uses": ["read", "translate"]}
    if not all(validator.is_valid(payload) for payload in ([], [valid])):
        raise RuntimeError("Document access must support empty and visible revision lists")
    for invalid in ({"uses": ["translate"]}, {"uses": ["read", "read"]}, {"uses": ["read", "metadata"]},
                    {"revisionId": "not-a-uuid"}, {"owner": "private"}, {"evidenceRef": "private"}):
        if validator.is_valid([{**valid, **invalid}]):
            raise RuntimeError("Document access contract allowed missing read, duplicate uses or private data")
    if validator.is_valid([{**valid, "revisionId": f"01234567-1234-4567-89ab-{n:012d}"} for n in range(101)]):
        raise RuntimeError("Document access list exceeded its declared bound")
    print("PASS bounded document access, mandatory read and closed response fields")


def main():
    spec = importlib.util.spec_from_file_location("export_openapi", ROOT / "scripts/export-openapi.py")
    exporter = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(exporter)
    documents = exporter.exports()
    for name, document in documents.items():
        validate(document)
        saved = (ROOT / "docs/openapi" / name).read_text()
        if saved != exporter.serialize(document):
            raise RuntimeError(f"{name} is stale; run scripts/export-openapi.py")
        operations = [operation for path in document["paths"].values() for method, operation in path.items()
                      if method in {"get", "post", "put", "delete", "patch", "head", "options"}]
        identifiers = [operation["operationId"] for operation in operations]
        if len(set(identifiers)) != len(identifiers):
            raise RuntimeError("Duplicate OpenAPI operationId")
        print(f"PASS {name}: valid OpenAPI, fresh snapshot, {len(operations)} operations")
    check_baseline(ROOT)
    print("PASS handoff 3f049dc: catalogue and agent operations, Flyway V1–V5, metadata-only seed and routes")
    expected = set()
    for controller in (ROOT / "apps/api/src/main/java/com/loreatlas/catalog").glob("*Controller.java"):
        source = controller.read_text()
        prefix = re.search(r'@RequestMapping\("([^\"]+)"\)', source)
        for verb, suffix in re.findall(r'@(Get|Post|Put|Patch|Delete)Mapping\(\s*(?:value\s*=\s*)?"([^\"]*)"', source):
            expected.add((verb.lower(), (prefix.group(1) if prefix else "") + suffix))
    actual = {(verb, path) for path, methods in documents["catalogue.json"]["paths"].items() for verb in methods}
    if expected != actual:
        raise RuntimeError(f"Java endpoint coverage drift: missing={sorted(expected-actual)}, extra={sorted(actual-expected)}")
    seed = json.loads((ROOT / "data/catalogue.v1.json").read_text())
    validate_component("catalogue", "Dataset", seed)
    # Actual seed fixtures cover all work/source/entity/edition variants without live services.
    print(f"PASS Java route coverage ({len(actual)} operations) and the complete seed dataset")
    check_metadata_contract(seed)
    check_graph_contract()
    check_document_access()
    schema = documents["agent.json"]["paths"]["/v1/recommendations"]["post"]["responses"]["422"]["content"]["application/json"]["schema"]
    if not schema.get("$ref", "").endswith("/ErrorEnvelope"):
        raise RuntimeError("FastAPI 422 documentation does not describe the real error envelope")
    print("PASS Agent validation-error schema matches the installed exception handler")


if __name__ == "__main__":
    main()
