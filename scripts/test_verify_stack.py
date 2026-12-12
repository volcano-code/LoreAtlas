"""Preflight failures must not touch a database, an old report or another service."""
from contextlib import redirect_stdout
import importlib.util
import io
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("verify_stack", Path(__file__).with_name("verify-stack.py"))
stack = importlib.util.module_from_spec(spec)
spec.loader.exec_module(stack)


class StackPreflightTest(unittest.TestCase):
    def test_fresh_reports_even_when_database_guard_fails(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(stack, "ROOT", Path(tmp)), redirect_stdout(io.StringIO()):
            legacy = Path(tmp) / "reports/stack-m7-verification.json"
            legacy.parent.mkdir()
            legacy.write_text("previous evidence")
            reports = Path(tmp) / "current"
            with patch.dict(os.environ, {"LOREATLAS_STACK_REPORT_DIR": str(reports)}, clear=True):
                with self.assertRaisesRegex(RuntimeError, "loreatlas_e2e"):
                    stack.main()
                summary = reports / "stack-verification.json"
                original = summary.read_text()
                self.assertFalse(json.loads(original)["passed"])
                with self.assertRaisesRegex(RuntimeError, "new, writable directory"):
                    stack.main()
                self.assertEqual(summary.read_text(), original)
            self.assertEqual(legacy.read_text(), "previous evidence")

    def test_wrong_database_or_inherited_flyway_override_stops_before_startup(self):
        prefix = "jdbc:postgresql://127.0.0.1:5432/"
        with patch.object(stack, "ensure_port_free", side_effect=AssertionError("preflight bypassed")):
            for url in ("jdbc:h2:mem:test", prefix + "loreatlas", prefix + "loreatlas_test",
                        prefix + "loreatlas_e2e?currentSchema=other"):
                with self.subTest(url=url), patch.dict(os.environ, {"DATABASE_URL": url}, clear=True):
                    with self.assertRaisesRegex(RuntimeError, "loreatlas_e2e"):
                        stack.verify({}, Path.cwd())
            overrides = {"DATABASE_URL": prefix + "loreatlas_e2e", "SPRING_FLYWAY_URL": prefix + "loreatlas"}
            with patch.dict(os.environ, overrides, clear=True):
                with self.assertRaisesRegex(RuntimeError, "Spring/JVM overrides"):
                    stack.verify({}, Path.cwd())

    def test_rejects_reserved_malformed_and_colliding_ports(self):
        for value in ("0", "1023", "65536", "localhost", "18081", "18082", "3000"):
            with self.subTest(value=value), patch.dict(os.environ, {"LOREATLAS_STACK_API_PORT": value}, clear=True):
                with self.assertRaisesRegex(RuntimeError, "port"):
                    stack.verify({}, Path.cwd())

    def test_built_proxy_must_point_to_the_test_services(self):
        with tempfile.TemporaryDirectory() as tmp:
            manifest = Path(tmp) / ".next/routes-manifest.json"
            manifest.parent.mkdir()
            rules = [{"source": "/api/v1/:path*", "destination": stack.API + "/api/v1/:path*"},
                     {"source": "/agent/v1/:path*", "destination": stack.AGENT + "/v1/:path*"}]
            manifest.write_text(json.dumps({"rewrites": {"afterFiles": rules}}))
            stack.check_web_proxies(Path(tmp))
            with patch.object(stack, "API", "http://127.0.0.1:28080"):
                with self.assertRaisesRegex(RuntimeError, "CATALOGUE_API_URL"):
                    stack.check_web_proxies(Path(tmp))
            manifest.write_text("{}")
            with self.assertRaisesRegex(RuntimeError, "Rebuild"):
                stack.check_web_proxies(Path(tmp))
