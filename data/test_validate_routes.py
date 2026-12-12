"""Checks that invalid editorial evidence cannot be published as a valid route."""
import copy
import json
import tempfile
import unittest
from pathlib import Path

from validate_routes import load_route_file, validate


DATA = Path(__file__).parent


class RouteEvidenceTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.catalogue = json.loads((DATA / "catalogue.v1.json").read_text(encoding="utf-8"))
        cls.routes = load_route_file(DATA / "reading-routes.v1.json")

    def setUp(self):
        self.catalogue = copy.deepcopy(type(self).catalogue)
        self.routes = copy.deepcopy(type(self).routes)

    def test_packaged_routes_have_live_evidence_in_all_four_categories(self):
        report = validate(self.routes, self.catalogue)
        self.assertEqual(report["routes"], 7)
        self.assertEqual(report["steps"], 19)
        self.assertEqual(set(report["categoryCounts"]), {"fantasy", "aos", "30k", "40k"})

    def test_removed_work_is_rejected_instead_of_silently_skipping_a_step(self):
        self.catalogue["works"] = [w for w in self.catalogue["works"] if w["id"] != "false-gods"]
        with self.assertRaisesRegex(ValueError, "unknown route work"):
            validate(self.routes, self.catalogue)

    def test_existing_but_unrelated_source_cannot_be_a_step_citation(self):
        route = self.routes["routes"][0]
        route["sourceIds"].append("ss-ravenor-omnibus")
        route["steps"][0]["evidenceIds"] = ["ss-ravenor-omnibus"]
        with self.assertRaisesRegex(ValueError, "outside work sources"):
            validate(self.routes, self.catalogue)

    def test_step_source_must_also_be_present_in_route_disclosure(self):
        self.routes["routes"][0]["sourceIds"].remove("ss-false-gods")
        with self.assertRaisesRegex(ValueError, "outside route sources"):
            validate(self.routes, self.catalogue)

    def test_cross_category_work_is_rejected(self):
        self.routes["routes"][0]["steps"][1]["workId"] = "xenos"
        with self.assertRaisesRegex(ValueError, "cross-category route work"):
            validate(self.routes, self.catalogue)

    def test_cross_category_entity_is_rejected(self):
        self.routes["routes"][0]["entityIds"] = ["gregor-eisenhorn"]
        with self.assertRaisesRegex(ValueError, "cross-category route entity"):
            validate(self.routes, self.catalogue)

    def test_duplicate_work_cannot_inflate_plan_length(self):
        route = self.routes["routes"][0]
        route["steps"][1] = copy.deepcopy(route["steps"][0])
        with self.assertRaisesRegex(ValueError, "duplicate route work"):
            validate(self.routes, self.catalogue)

    def test_revoked_metadata_permission_rejects_route(self):
        source = next(s for s in self.catalogue["sources"] if s["id"] == "ss-horus-rising")
        source["permissions"]["metadata"] = False
        with self.assertRaisesRegex(ValueError, "does not permit metadata"):
            validate(self.routes, self.catalogue)

    def test_empty_evidence_is_rejected(self):
        self.routes["routes"][0]["steps"][0]["evidenceIds"] = []
        with self.assertRaisesRegex(ValueError, "step evidence count"):
            validate(self.routes, self.catalogue)

    def test_duplicate_json_keys_cannot_override_visible_route_content(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "routes.json"
            path.write_text('{"schemaVersion": 1, "schemaVersion": 2}', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "duplicate JSON field"):
                load_route_file(path)


if __name__ == "__main__":
    unittest.main()
