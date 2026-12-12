"""Mutate private copies so failed checks never touch the repository or a database."""
import json
from pathlib import Path
import shutil
import tempfile
import unittest

from plan_baseline import baseline, check_baseline


ROOT = Path(__file__).resolve().parents[1]
MIGRATIONS = Path("apps/api/src/main/resources/db/migration")
CATALOGUE = Path("docs/openapi/catalogue.json")
AGENT = Path("docs/openapi/agent.json")
SEED = Path("data/catalogue.v1.json")


class PlanBaselineTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        for path in (CATALOGUE, AGENT, SEED, Path("data/reading-routes.v1.json")):
            (self.root / path).parent.mkdir(exist_ok=True, parents=True)
            shutil.copyfile(ROOT / path, self.root / path)
        shutil.copytree(ROOT / MIGRATIONS, self.root / MIGRATIONS)

    def read(self, path):
        return json.loads((self.root / path).read_text(encoding="utf-8"))

    def write(self, path, data):
        (self.root / path).write_text(json.dumps(data), encoding="utf-8")

    def test_committed_baseline_and_current_checkout(self):
        fixed = baseline("3f049dc4834844cca607fc61c1867043dfa223f7")
        self.assertEqual({k: len(v) for k, v in fixed["schema"].items()}, {"catalogue": 44, "agent": 5})
        self.assertEqual(len(fixed["migrations"]), 5)
        self.assertEqual(fixed["counts"]["works"], 38)
        self.assertEqual(fixed["featureFlags"], {"cloudSync": False, "model": False, "fullText": False})
        with self.assertRaises(ValueError):
            baseline("0" * 40)
        check_baseline(ROOT)

    def test_graph_cannot_be_replaced_even_with_an_equal_operation_count(self):
        doc = self.read(CATALOGUE)
        doc["paths"]["/api/v1/another"] = doc["paths"].pop("/api/v1/graph")
        self.write(CATALOGUE, doc)
        with self.assertRaisesRegex(RuntimeError, "GET /api/v1/graph"):
            check_baseline(self.root)

    def test_agent_operation_id_and_error_response_are_preserved(self):
        for field in ("operationId", "422"):
            with self.subTest(field=field):
                doc = json.loads((ROOT / AGENT).read_text())
                operation = doc["paths"]["/v1/recommendations"]["post"]
                if field == "operationId":
                    operation[field] = "replacement"
                else:
                    del operation["responses"][field]
                self.write(AGENT, doc)
                with self.assertRaisesRegex(RuntimeError, "POST /v1/recommendations"):
                    check_baseline(self.root)

    def test_old_clients_cannot_be_forced_to_send_new_parameters(self):
        doc = self.read(CATALOGUE)
        doc["paths"]["/api/v1/graph"]["get"]["parameters"].append(
            {"name": "revision", "in": "query", "required": True, "schema": {"type": "string"}})
        self.write(CATALOGUE, doc)
        with self.assertRaisesRegex(RuntimeError, "GET /api/v1/graph"):
            check_baseline(self.root)

    def test_request_body_references_and_array_items_cannot_require_new_fields(self):
        for path, component, route in (
            (CATALOGUE, "ShelfChange", "PUT /api/v1/me/shelf/"),
            (CATALOGUE, "ShelfImport", "POST /api/v1/me/shelf/import"),
            (CATALOGUE, "Edition", "POST /api/v1/admin/imports"),
            (AGENT, "RecommendationRequest", "POST /v1/recommendations"),
        ):
            with self.subTest(component=component):
                doc = self.read(path)
                schema = doc["components"]["schemas"][component]
                if component == "ShelfImport":
                    schema = schema["properties"]["items"]["items"]
                schema["properties"]["revision"] = {"type": "string"}
                self.write(path, doc)
                check_baseline(self.root)  # Optional additions remain compatible.
                schema["required"].append("revision")
                self.write(path, doc)
                with self.assertRaisesRegex(RuntimeError, route):
                    check_baseline(self.root)
                shutil.copyfile(ROOT / path, self.root / path)

    def test_optional_agent_input_cannot_be_promoted_to_required(self):
        doc = self.read(AGENT)
        doc["components"]["schemas"]["RecommendationRequest"]["required"].append("strategy")
        self.write(AGENT, doc)
        with self.assertRaisesRegex(RuntimeError, "POST /v1/recommendations"):
            check_baseline(self.root)

    def test_metadata_only_even_if_the_exported_schema_is_relaxed(self):
        for field, value in (("siteReadable", True), ("embedding", True), ("llmContext", True),
                             ("fullText", True), ("metadata", False), ("fullText", 0)):
            with self.subTest(field=field, value=value):
                seed = json.loads((ROOT / SEED).read_text())
                target = seed["works"][0] if field == "siteReadable" else seed["sources"][0]["permissions"]
                target[field] = value
                self.write(SEED, seed)
                with self.assertRaisesRegex(RuntimeError, "siteReadable|permissions"):
                    check_baseline(self.root)

    def test_old_ids_cannot_disappear_behind_equal_totals(self):
        seed = self.read(SEED)
        seed["works"][0]["id"] = "unrelated-work"
        self.write(SEED, seed)
        with self.assertRaisesRegex(RuntimeError, "works"):
            check_baseline(self.root)

    def test_flyway_history_cannot_be_edited_deleted_or_shadowed(self):
        for action in ("edit", "delete", "shadow"):
            with self.subTest(action=action):
                directory = self.root / MIGRATIONS
                first = directory / "V1__catalogue.sql"
                if action == "edit":
                    first.write_text("-- changed")
                elif action == "delete":
                    first.unlink()
                else:
                    (directory / "V1__duplicate.sql").write_text("-- duplicate")
                with self.assertRaisesRegex(RuntimeError, "V1"):
                    check_baseline(self.root)
                shutil.copyfile(ROOT / MIGRATIONS / first.name, first)

    def test_additive_changes_are_allowed(self):
        doc = self.read(CATALOGUE)
        doc["paths"]["/api/v1/new"] = {"get": {"operationId": "another", "responses": {
            "200": {"description": "OK"}}}}
        doc["paths"]["/api/v1/graph"]["get"]["parameters"].append(
            {"name": "extra", "in": "query", "required": False, "schema": {"type": "string"}})
        self.write(CATALOGUE, doc)
        seed = self.read(SEED)
        seed["sources"].append({**seed["sources"][0], "id": "another-source"})
        self.write(SEED, seed)
        (self.root / MIGRATIONS / "V99__additional.sql").write_text("select 1;")
        check_baseline(self.root)
