"""Offline integrity checks for bibliographic facts and safe import shape."""
import collections
import datetime
import json
import re
from pathlib import Path
from urllib.parse import urlparse


def check(condition, message):
    if not condition:
        raise ValueError(message)


def unique_ids(items, label):
    identifiers = [item["id"] for item in items]
    check(len(identifiers) == len(set(identifiers)), f"duplicate {label} ID")
    check(all(re.fullmatch(r"[a-z0-9]+(?:-[a-z0-9]+)*", value) for value in identifiers), f"invalid {label} ID")
    return set(identifiers)


def validate(data):
    check(data["schemaVersion"] == 1, "schemaVersion must be 1")
    check(bool(data["datasetVersion"]), "missing dataset version")
    categories = {"fantasy", "aos", "30k", "40k"}
    sources = unique_ids(data["sources"], "source")
    entities = unique_ids(data["entities"], "entity")
    unique_ids(data["works"], "work")
    entity_categories = {item["id"]: set(item["categories"]) for item in data["entities"]}
    for item in data["sources"]:
        parsed = urlparse(item["url"])
        check(parsed.scheme == "https" and bool(parsed.hostname) and not parsed.username, "invalid source URL")
        datetime.date.fromisoformat(item["checkedAt"])
        check(item["sourceType"] in {"publisher", "official", "authorized_retailer"}, "invalid source type")
        check(item["permissions"] == {"metadata": True, "embedding": False, "llmContext": False, "fullText": False}, "M1 usage gate violated")
    for item in data["entities"]:
        check(item["type"] in {"character", "faction"}, "invalid entity type")
        check(bool(item["categories"]) and set(item["categories"]) <= categories, "invalid entity categories")
    edition_ids = []
    verified_chinese = 0
    relationships = 0
    for item in data["works"]:
        check(item["category"] in categories, "invalid work category")
        check(item["kind"] in {"novel", "novella", "anthology", "omnibus"}, "invalid work type")
        check(item["chineseTitleStatus"] in {"official", "working", "none"}, "invalid Chinese title status")
        check(item["introStatus"] == "bibliographic", "M1 introductions must be bibliographic")
        check(len(item["intro"]) <= 220, "unexpected long-form content")
        check(item["siteReadable"] is False, "unauthorized full-text access")
        check(bool(item["sourceIds"]) and set(item["sourceIds"]) <= sources, "missing work source")
        for rel in item["entities"]:
            check(rel["entityId"] in entities, "unknown entity reference")
            check(item["category"] in entity_categories[rel["entityId"]], "cross-category entity error")
            check(bool(rel["evidenceIds"]) and set(rel["evidenceIds"]) <= set(item["sourceIds"]), "missing relation evidence")
            check(rel["role"] in {"protagonist", "major_support", "setting"}, "invalid role")
            check(rel["reviewStatus"] == "source_checked", "unreviewed source relationship")
            relationships += 1
        verified = False
        for edition in item["editions"]:
            edition_ids.append(edition["id"])
            check(edition["language"] in {"en", "zh-CN"}, "invalid edition language")
            check(bool(edition["sourceIds"]) and set(edition["sourceIds"]) <= set(item["sourceIds"]), "missing edition source")
            check(edition["verification"] in {"verified", "unverified"}, "invalid verification status")
            check(edition["access"] in {"external", "unavailable"}, "invalid access mode")
            if edition["url"]:
                check(urlparse(edition["url"]).scheme == "https", "non-HTTPS edition URL")
            if edition["isbn"]:
                digits = edition["isbn"]
                check(bool(re.fullmatch(r"\d{13}", digits)), "ISBN must be ISBN-13")
                check(sum(int(x) * (1 if i % 2 == 0 else 3) for i, x in enumerate(digits)) % 10 == 0, "ISBN checksum mismatch")
            if edition["language"] == "zh-CN" and edition["verification"] == "verified":
                verified = True
                verified_chinese += 1
        check(item["verifiedChinese"] == verified, "Chinese availability inconsistent with editions")
        check(item["chineseTitleStatus"] != "official" or verified, "official title without verified edition")
    check(len(edition_ids) == len(set(edition_ids)), "duplicate edition ID")
    return {"status": "passed", "schemaVersion": 1, "datasetVersion": data["datasetVersion"],
            "works": len(data["works"]), "categoryCounts": dict(collections.Counter(w["category"] for w in data["works"])),
            "sources": len(sources), "entities": len(entities), "relationships": relationships,
            "editions": len(edition_ids), "verifiedChineseEditions": verified_chinese, "siteReadableWorks": 0,
            "note": "Offline structural and checksum verification. Source fact review is described in docs/data-sources.md; this is not independent human literary annotation."}


if __name__ == "__main__":
    target = Path(__file__).with_name("catalogue.v1.json")
    report = validate(json.loads(target.read_text(encoding="utf-8")))
    print(json.dumps(report, ensure_ascii=False, indent=2))
