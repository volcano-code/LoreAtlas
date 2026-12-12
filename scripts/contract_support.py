"""Validate real responses without printing credentials or response bodies."""
from functools import lru_cache
import json
import os
from pathlib import Path
import re
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]


@lru_cache(maxsize=2)
def contract(service):
    if service not in {"catalogue", "agent"}:
        raise ValueError("Unknown contract service")
    return json.loads((ROOT / "docs/openapi" / f"{service}.json").read_text())


def validator_for(service, pointer):
    from jsonschema import Draft202012Validator, FormatChecker
    from referencing import Registry, Resource
    from referencing.jsonschema import DRAFT202012
    uri = f"urn:loreatlas:{service}"
    registry = Registry().with_resource(uri, Resource(contents=contract(service), specification=DRAFT202012))
    return Draft202012Validator({"$ref": uri + pointer}, registry=registry, format_checker=FormatChecker())


@lru_cache(maxsize=128)
def response_validator(service, route, method, status):
    token = route.replace("~", "~0").replace("/", "~1")
    return validator_for(service, f"#/paths/{token}/{method}/responses/{status}/content/application~1json/schema")


def validate_response(service, method, path, status, payload):
    if os.getenv("LOREATLAS_VALIDATE_CONTRACTS") != "1":
        return
    clean_path, method = urlsplit(path).path, method.lower()
    paths = contract(service)["paths"]
    route = clean_path if clean_path in paths else next((candidate for candidate in paths
        if re.fullmatch(re.sub(r"\\\{[^}]+\\\}", "[^/]+", re.escape(candidate)), clean_path)), None)
    if route is None or method not in paths[route]:
        raise RuntimeError("HTTP operation is missing from the committed contract")
    response = paths[route][method]["responses"].get(str(status))
    if response is None:
        raise RuntimeError(f"Undocumented HTTP status for {method.upper()} {route}: {status}")
    if "content" not in response:
        if payload is not None:
            raise RuntimeError("A no-content response unexpectedly contained a body")
        return
    error = next(response_validator(service, route, method, str(status)).iter_errors(payload), None)
    if error is not None:
        # ValidationError.message/repr can contain the entire session object. Never log them.
        raise RuntimeError(f"Response violates {service} contract: {method.upper()} {route}, keyword {error.validator}")


def validate_component(service, name, payload):
    if next(validator_for(service, f"#/components/schemas/{name}").iter_errors(payload), None):
        raise RuntimeError(f"Fixture violates {service} component {name}")
