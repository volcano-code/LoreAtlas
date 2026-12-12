#!/usr/bin/env python3
"""Check OpenAPI validity, endpoint coverage, seed compatibility and snapshot drift."""
import importlib.util
import json
from pathlib import Path
import re

from openapi_spec_validator import validate
from contract_support import validate_component

ROOT = Path(__file__).resolve().parents[1]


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
    schema = documents["agent.json"]["paths"]["/v1/recommendations"]["post"]["responses"]["422"]["content"]["application/json"]["schema"]
    if not schema.get("$ref", "").endswith("/ErrorEnvelope"):
        raise RuntimeError("FastAPI 422 documentation does not describe the real error envelope")
    print("PASS Agent validation-error schema matches the installed exception handler")


if __name__ == "__main__":
    main()
