#!/usr/bin/env python3
"""Exercise the real HTTP services; never substitutes mock catalogue records."""
import argparse
import datetime as dt
import json
from pathlib import Path
import sys
import urllib.error
import urllib.parse
import urllib.request
from contract_support import validate_response

ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--api", default="http://127.0.0.1:18080")
    parser.add_argument("--agent", default="http://127.0.0.1:18081")
    parser.add_argument("--output", default=str(ROOT / "reports/system-smoke.json"))
    args = parser.parse_args()
    results = []

    def call(base, path, body=None, expected=200):
        data = json.dumps(body).encode() if body is not None else None
        request = urllib.request.Request(base + path, data=data,
                    headers={"Content-Type": "application/json"} if data else {})
        try:
            response = urllib.request.urlopen(request, timeout=20)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            payload = json.load(response)
            assert response.status == expected, (path, response.status)
            validate_response("catalogue" if base == args.api else "agent", "POST" if data else "GET", path, response.status, payload)
            return payload

    def check(name, function):
        try:
            detail = function()
            results.append({"name": name, "passed": True, "detail": detail})
            print("PASS", name)
        except Exception as exc:
            results.append({"name": name, "passed": False, "error": str(exc)})
            print("FAIL", name, str(exc))

    def health():
        api = call(args.api, "/api/v1/health")
        agent = call(args.agent, "/health")
        assert api["status"] == agent["status"] == "ok"
        assert agent["llmEnabled"] is False
        return {"api": api, "agent": agent}

    def categories():
        stats = call(args.api, "/api/v1/catalog/stats")
        for category in ("fantasy", "aos", "30k", "40k"):
            page = call(args.api, "/api/v1/works?category=" + category + "&limit=100")
            assert page["items"] and all(w["category"] == category for w in page["items"])
            assert page["total"] == stats["categoryCounts"][category]
        return stats

    def chinese_versions():
        page = call(args.api, "/api/v1/works?chineseOnly=true&limit=100")
        assert page["items"]
        for work in page["items"]:
            assert work["verifiedChinese"] and work["siteReadable"] is False
            assert any(e["language"] == "zh-CN" and e["verification"] == "verified"
                       and e["sourceIds"] for e in work["editions"])
        return {"verifiedWorks": page["total"]}

    def sources_and_aliases():
        q = urllib.parse.urlencode({"q": "荷鲁斯崛起"})
        page = call(args.api, "/api/v1/works?" + q)
        assert any(w["id"] == "horus-rising" for w in page["items"])
        detail = call(args.api, "/api/v1/works/horus-rising")
        assert {s["id"] for s in detail["sources"]} == set(detail["sourceIds"])
        assert all(s["url"].startswith("https://") for s in detail["sources"])
        assert all(not s["permissions"]["llmContext"] for s in detail["sources"])
        return {"sourceCount": len(detail["sources"])}

    def document_access():
        path = "/api/v1/works/"
        assert call(args.api, path + "horus-rising/access") == []
        assert call(args.api, path + "missing-work/access", expected=404)["error"]["code"] == "WORK_NOT_FOUND"
        assert call(args.api, path + "Bad/access", expected=400)["error"]["code"] == "INVALID_REQUEST"
        return {"metadataOnly": True, "visibleRevisions": 0}

    def bibliographic_graph():
        path = "/api/v1/graph?entity=horus-lupercal"
        defaults = call(args.api, path)
        assert (defaults["category"], defaults["depth"], defaults["limit"]) == (None, 2, 20)
        path += "&category=30k"
        direct = call(args.api, path + "&depth=1")
        expanded = call(args.api, path + "&depth=2")
        limited = call(args.api, path + "&limit=1")
        root = "entity:horus-lupercal"
        assert direct["counts"]["entities"] == 1 and expanded["counts"]["entities"] > 1
        assert limited["truncated"] and limited["counts"]["works"] == 1
        assert expanded["counts"]["works"] == direct["counts"]["works"] > 1
        for graph in (direct, expanded, limited):
            assert graph["revision"] == defaults["revision"] and graph["category"] == "30k"
            nodes = {node["id"]: node for node in graph["nodes"]}
            works = {key for key, node in nodes.items() if node["kind"] == "work"}
            assert all(nodes[key]["category"] == "30k" for key in works)
            assert works == {edge["target"] for edge in graph["edges"] if edge["source"] == root}
            assert graph["counts"] == {"works": len(works), "entities": len(nodes) - len(works),
                                       "relations": len(graph["edges"])}
            cited = set()
            for edge in graph["edges"]:
                assert edge["target"] in works and edge["source"] in nodes.keys() - works
                assert edge["id"] == "relation:{}:{}".format(
                    nodes[edge["target"]]["recordId"], nodes[edge["source"]]["recordId"])
                assert edge["evidenceIds"]
                cited.update(edge["evidenceIds"])
            assert cited == {source["id"] for source in graph["sources"]}
        assert call(args.api, path + "&depth=3", expected=400)["error"]["code"] == "INVALID_REQUEST"
        missing = call(args.api, "/api/v1/graph?entity=not-a-catalogue-entity", expected=404)
        assert missing["error"]["code"] == "ENTITY_NOT_FOUND"
        return {"direct": direct["counts"], "expanded": expanded["counts"], "limited": limited["counts"],
                "truncated": limited["truncated"], "sourceCount": len(expanded["sources"])}

    def constrained_recommendation():
        result = call(args.agent, "/v1/recommendations", {
            "query": "30K 荷鲁斯，只要中文，最多一本", "category": "30k", "limit": 5,
        })
        assert result["mode"] == "catalogue_workflow"
        assert result["constraints"]["chineseOnly"] is True
        assert result["constraints"]["limit"] == 1
        assert len(result["items"]) == 1
        item = result["items"][0]
        assert item["work"]["category"] == "30k" and item["work"]["verifiedChinese"]
        assert set(item["evidenceIds"]).issubset(set(item["work"]["sourceIds"]))
        assert result["toolCalls"] <= 8
        return {"workId": item["work"]["id"], "toolCalls": result["toolCalls"]}

    def strict_empty_and_conflict():
        empty = call(args.agent, "/v1/recommendations", {
            "query": "40k 艾森霍恩，只要中文",
        })
        assert empty["constraints"]["chineseOnly"] is True and empty["items"] == []
        conflict = call(args.agent, "/v1/recommendations", {"query": "30K小说", "category": "40k"})
        assert conflict["items"] == [] and conflict["toolCalls"] == 0
        negative = call(args.agent, "/v1/recommendations", {"query": "40k 不要艾森霍恩"})
        assert negative["items"] == []
        return {"emptyWasNotRelaxed": True, "conflictDetected": True, "negativeNotInverted": True}

    def status_codes():
        assert call(args.api, "/api/v1/works/absent", expected=404)["error"]
        assert call(args.api, "/api/v1/works?category=invalid", expected=400)["error"]
        assert call(args.agent, "/v1/recommendations", {"query": " "}, expected=422)["error"]
        return {"404": True, "400": True, "422": True}

    for name, function in [
        ("service_health", health), ("four_category_isolation", categories),
        ("verified_chinese_editions", chinese_versions), ("alias_and_source_traceability", sources_and_aliases),
        ("document_access", document_access), ("bibliographic_graph", bibliographic_graph), ("constrained_recommendation", constrained_recommendation),
        ("no_silent_constraint_relaxation", strict_empty_and_conflict), ("error_contracts", status_codes),
    ]:
        check(name, function)
    report = {"checkedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
              "kind": "real-local-http-smoke", "results": results,
              "passed": all(item["passed"] for item in results)}
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    sys.exit(main())
