"""Deployment guard tests. Fake daemon output is not a Docker deployment claim."""
from __future__ import annotations

import base64
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

import deploy
from deploy_config import ConfigurationError, parse_env, read_env

SECRET_ONE = "test_only_database_value_1234567890abcdefgh"
SECRET_TWO = "test_only_administrator_value_0987654321xyz"
DOCUMENT_KEY = base64.b64encode(bytes(range(224, 256))).decode("ascii")
ENV = f"DATABASE_PASSWORD={SECRET_ONE}\nLOREATLAS_ADMIN_TOKEN={SECRET_TWO}\n"


@contextmanager
def local_http(respond):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_):
            pass

        def do_GET(self):
            try:
                respond(self)
            except (BrokenPipeError, ConnectionResetError):
                pass
    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server.server_address[1]
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def json_response(handler, payload, status=200):
    raw = json.dumps(payload).encode()
    handler.send_response(status)
    handler.send_header("Content-Type", "application/json")
    handler.send_header("Content-Length", str(len(raw)))
    handler.end_headers()
    handler.wfile.write(raw)


class ConfigurationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        (self.root/"package.json").write_text('{"version":"0.7.0"}')
        (self.root/".env").write_text(ENV)
        (self.root/".env").chmod(0o600)

    def tearDown(self):
        self.temp.cleanup()

    def test_existing_valid_configuration_is_read_without_changes(self):
        path = self.root/".env"
        before = (path.read_bytes(), path.stat().st_mtime_ns, path.stat().st_mode)
        self.assertEqual(read_env(path)["DATABASE_PASSWORD"], SECRET_ONE)
        self.assertEqual(before, (path.read_bytes(), path.stat().st_mtime_ns, path.stat().st_mode))

    def test_permissions_and_symlinks_are_rejected_without_changes(self):
        path = self.root/".env"
        path.chmod(0o644)
        with self.assertRaisesRegex(ConfigurationError, "CONFIG_PERMISSIONS"):
            read_env(path)
        self.assertEqual(path.stat().st_mode & 0o777, 0o644)
        link = self.root/"linked.env"
        link.symlink_to(path)
        with self.assertRaisesRegex(ConfigurationError, "CONFIG_NOT_REGULAR"):
            read_env(link)
        self.assertEqual(path.read_text(), ENV)

    def test_ambiguous_or_interpreted_configuration_is_rejected(self):
        for extra, code in [
            ("DATABASE_PASSWORD=duplicate\n", "CONFIG_DUPLICATE_KEY"),
            ("UNKNOWN=ignored\n", "CONFIG_UNKNOWN_KEY"),
            ("LOREATLAS_PLANNER_MODEL=${PRIVATE_VALUE}\n", "CONFIG_INTERPOLATION_UNSUPPORTED"),
            ("LOREATLAS_RUN_WORKER_ENABLED=maybe\n", "CONFIG_BOOLEAN"),
            ("LOREATLAS_ALLOWED_ORIGINS=http://localhost:3000/\n", "CONFIG_ORIGIN"),
            ("LOREATLAS_COOKIE_SECURE=true\n", "CONFIG_SECURE_COOKIE_HTTP_ORIGIN"),
        ]:
            with self.subTest(code=code), self.assertRaisesRegex(ConfigurationError, code):
                parse_env(ENV+extra)

    def test_secret_and_model_validation_never_echoes_values(self):
        malformed = [ENV.replace(SECRET_TWO, SECRET_ONE), ENV.replace(SECRET_ONE, "short"),
            ENV+"LOREATLAS_PLANNER_ENABLED=true\n",
            ENV+"LOREATLAS_PLANNER_ENABLED=true\nLOREATLAS_PLANNER_BASE_URL=https://example.test/../v1\n",
            ENV+"LOREATLAS_PLANNER_ALLOW_LOCAL_HTTP=true\n"]
        for content in malformed:
            with self.subTest(contentLength=len(content)):
                with self.assertRaises(ConfigurationError) as error:
                    parse_env(content)
                self.assertNotIn(SECRET_ONE, str(error.exception))
                self.assertNotIn(SECRET_TWO, str(error.exception))

    def test_enabled_https_model_configuration_is_only_parsed(self):
        config = parse_env(ENV+"LOREATLAS_PLANNER_ENABLED=true\n"
            "LOREATLAS_PLANNER_BASE_URL=https://example.test/gateway/v1\n"
            "LOREATLAS_PLANNER_MODEL=test-model\nLOREATLAS_PLANNER_API_KEY=test-only-key\n")
        self.assertEqual(config["LOREATLAS_PLANNER_ENABLED"], "true")

    def test_optional_document_key_matches_java_standard_base64(self):
        self.assertNotIn("LOREATLAS_DOCUMENT_KEY", parse_env(ENV))
        for key in ("", DOCUMENT_KEY, DOCUMENT_KEY.rstrip("=")):
            with self.subTest(length=len(key)):
                values = parse_env(ENV + f"LOREATLAS_DOCUMENT_KEY={key}\n")
                self.assertEqual(values["LOREATLAS_DOCUMENT_KEY"], key)

    def test_invalid_document_keys_block_doctor_without_disclosing_values(self):
        for key in (DOCUMENT_KEY[:-2] + "==", DOCUMENT_KEY[:-1] + "A", DOCUMENT_KEY + "=",
                    DOCUMENT_KEY.replace("/", "_"), "私" + DOCUMENT_KEY[1:]):
            with self.subTest(length=len(key)):
                (self.root/".env").write_text(ENV + f"LOREATLAS_DOCUMENT_KEY={key}\n")
                report = deploy.doctor(self.root, docker_probe=lambda: [],
                    port_probe=lambda p: deploy.check(str(p), True, "synthetic port fixture"), environment={})
                self.assertEqual(report["status"], "blocked")
                self.assertIn("CONFIG_DOCUMENT_KEY", [x["code"] for x in report["checks"]])
                self.assertNotIn(key[8:32], json.dumps(report, ensure_ascii=False))

    def test_database_name_defaults_for_existing_files_and_rejects_unsafe_targets(self):
        self.assertNotIn("LOREATLAS_DATABASE_NAME", parse_env(ENV))
        valid = parse_env(ENV+"LOREATLAS_DATABASE_NAME=loreatlas_restore_20261026\n")
        self.assertEqual(valid["LOREATLAS_DATABASE_NAME"], "loreatlas_restore_20261026")
        for name in ("", "postgres;drop", "1target", "UPPER", "my-target", "../loreatlas", "x"*64):
            with self.subTest(nameLength=len(name)), self.assertRaisesRegex(ConfigurationError, "CONFIG_DATABASE_NAME"):
                parse_env(ENV+"LOREATLAS_DATABASE_NAME="+name+"\n")

    def test_configure_is_idempotent_and_preserves_malformed_existing_file(self):
        scripts = self.root/"scripts"
        scripts.mkdir()
        for name in ("configure.py", "deploy_config.py"):
            shutil.copy2(deploy.ROOT/"scripts"/name, scripts/name)
        path = self.root/".env"
        before = (path.read_bytes(), path.stat().st_mtime_ns)
        first = subprocess.run([sys.executable, str(scripts/"configure.py")], capture_output=True, text=True)
        self.assertEqual(first.returncode, 0)
        self.assertEqual(before, (path.read_bytes(), path.stat().st_mtime_ns))
        path.write_text("invalid="+SECRET_ONE)
        second = subprocess.run([sys.executable, str(scripts/"configure.py")], capture_output=True, text=True)
        self.assertEqual(second.returncode, 2)
        self.assertEqual(path.read_text(), "invalid="+SECRET_ONE)
        self.assertNotIn(SECRET_ONE, second.stdout+second.stderr)
        for key, status in ((DOCUMENT_KEY, 0), (DOCUMENT_KEY[:-2], 2)):
            with self.subTest(status=status):
                content = ENV + f"LOREATLAS_DOCUMENT_KEY={key}\n"
                path.write_text(content)
                result = subprocess.run([sys.executable, str(scripts/"configure.py")], capture_output=True, text=True)
                self.assertEqual(result.returncode, status)
                self.assertEqual(path.read_text(), content)
                self.assertNotIn(key, result.stdout + result.stderr)

    def test_configure_creates_private_distinct_credentials_once(self):
        scripts = self.root/"scripts"
        scripts.mkdir()
        for name in ("configure.py", "deploy_config.py"):
            shutil.copy2(deploy.ROOT/"scripts"/name, scripts/name)
        (self.root/".env").unlink()
        generated = subprocess.run([sys.executable, str(scripts/"configure.py")], capture_output=True, text=True)
        self.assertEqual(generated.returncode, 0)
        values = read_env(self.root/".env")
        self.assertNotIn("LOREATLAS_DOCUMENT_KEY", values)
        self.assertNotEqual(values["DATABASE_PASSWORD"], values["LOREATLAS_ADMIN_TOKEN"])
        self.assertEqual((self.root/".env").stat().st_mode & 0o777, 0o600)
        for value in values.values():
            self.assertNotIn(value, generated.stdout+generated.stderr)

    def test_doctor_reports_real_configuration_but_no_secrets_or_side_effects(self):
        (self.root/".env").write_text(ENV + f"LOREATLAS_DOCUMENT_KEY={DOCUMENT_KEY}\n")
        before = (self.root/".env").read_bytes()
        report = deploy.doctor(self.root, docker_probe=lambda: [deploy.check("docker", True, "synthetic daemon fixture")],
            port_probe=lambda p: deploy.check(str(p), True, "synthetic port fixture"), environment={})
        self.assertEqual(report["status"], "pass")
        encoded = json.dumps(report)
        self.assertNotIn(SECRET_ONE, encoded)
        self.assertNotIn(SECRET_TWO, encoded)
        self.assertNotIn(DOCUMENT_KEY, encoded)
        self.assertEqual((self.root/".env").read_bytes(), before)
        self.assertEqual(sorted(p.name for p in self.root.iterdir()), [".env", "package.json"])

    def test_shell_overrides_cannot_silently_change_checked_compose_configuration(self):
        for environment in ({"DATABASE_PASSWORD": "different-secret"},
                            {"LOREATLAS_DOCUMENT_KEY": DOCUMENT_KEY},
                            {"LOREATLAS_RUN_WORKER_ENABLED": "false"},
                            {"LOREATLAS_DATABASE_NAME": "unreviewed_target"},
                            {"COMPOSE_FILE": "other-project.yml"}):
            report = deploy.doctor(self.root, docker_probe=lambda: [],
                port_probe=lambda p: deploy.check(str(p), True, "synthetic port fixture"), environment=environment)
            self.assertEqual(report["status"], "blocked")
            self.assertIn("CONFIG_ENVIRONMENT_OVERRIDE", [x["code"] for x in report["checks"]])
            self.assertNotIn("different-secret", json.dumps(report))
            self.assertNotIn(DOCUMENT_KEY, json.dumps(report))

    def test_report_write_is_private_and_never_overwrites_configuration(self):
        path = self.root/"new-report.json"
        deploy.write_report(path, {"status": "pass"})
        self.assertEqual(path.stat().st_mode & 0o777, 0o600)
        with self.assertRaises(FileExistsError):
            deploy.write_report(path, {"changed": True})
        with self.assertRaises(FileExistsError):
            deploy.write_report(self.root/".env", {"changed": True})
        self.assertEqual((self.root/".env").read_text(), ENV)


class DockerGuardTests(unittest.TestCase):
    def runner(self, *, compose="2.20.0", endpoint="unix:///var/run/docker.sock", fail=False):
        calls = []
        def run(args, **_):
            calls.append(args)
            if "--version" in args:
                out = "Docker version 29.0.1, build test_fixture"
            elif "compose" in args:
                out = compose
            elif "context" in args:
                out = json.dumps([{"Endpoints": {"docker": {"Host": endpoint}}}])
            else:
                out = '"29.0.1"'
            return subprocess.CompletedProcess(args, 1 if fail else 0, out, SECRET_ONE)
        return run, calls

    def test_supported_local_daemon_does_not_expand_compose_or_expose_output(self):
        run, calls = self.runner()
        checks = deploy.docker_checks(find=lambda _: "/fixture/docker", run=run, environment={})
        self.assertTrue(all(x["status"] == "pass" for x in checks))
        self.assertTrue(any("info" in args for args in calls))
        self.assertFalse(any("config" in args for args in calls))
        self.assertNotIn(SECRET_ONE, json.dumps(checks))

    def test_missing_docker_old_compose_and_daemon_failure_are_distinct(self):
        missing = deploy.docker_checks(find=lambda _: None, environment={})
        self.assertEqual(missing[0]["code"], "DOCKER_MISSING")
        run, _ = self.runner(compose="1.29.2")
        old = deploy.docker_checks(find=lambda _: "/fixture/docker", run=run, environment={})
        self.assertIn("COMPOSE_VERSION_UNSUPPORTED", [x["code"] for x in old])
        run, _ = self.runner(fail=True)
        failure = deploy.docker_checks(find=lambda _: "/fixture/docker", run=run, environment={})
        self.assertTrue(any(x["status"] == "blocked" for x in failure))
        self.assertNotIn(SECRET_ONE, json.dumps(failure))

    def test_remote_context_and_host_do_not_contact_daemon(self):
        for host in ("ssh://private-user@example.test", "tcp://example.test:2376", "http://["):
            run, calls = self.runner()
            checks = deploy.docker_checks(find=lambda _: "/fixture/docker", run=run, environment={"DOCKER_HOST": host})
            self.assertIn("REMOTE_DOCKER_CONTEXT", [x["code"] for x in checks])
            self.assertFalse(any("info" in args or "context" in args for args in calls))
            self.assertNotIn(host, json.dumps(checks))
        run, calls = self.runner(endpoint="ssh://private-user@example.test")
        checks = deploy.docker_checks(find=lambda _: "/fixture/docker", run=run, environment={})
        self.assertFalse(any("info" in args for args in calls))
        self.assertNotIn("private-user", json.dumps(checks))


class StatusTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        (self.root/"package.json").write_text('{"version":"0.7.0"}')

    def tearDown(self):
        self.temp.cleanup()

    @staticmethod
    def ready(key, _port):
        if key == "web":
            return {"httpStatus": 200, "html": True}
        if key == "web_agent":
            return {"httpStatus": 200, "version": "0.7.0", "capabilities": True}
        return {"httpStatus": 200, "version": "0.7.0", "service": "agent" if key == "agent" else "catalogue",
            "healthStatus": "ok", "startup": "ready", "backgroundWorker": "enabled", "agentStartup": "passed"}

    def test_running_native_stack_can_pass_without_docker_or_env(self):
        with patch.object(deploy, "read_env", side_effect=AssertionError("status must not read secrets")):
            report = deploy.running_status(self.root, probe=self.ready)
        self.assertEqual(report["status"], "pass")

    def test_mismatched_proxy_version_is_blocked(self):
        def probe(key, port):
            result = self.ready(key, port)
            if key == "web_api":
                result["version"] = "0.6.0"
            return result
        report = deploy.running_status(self.root, probe=probe)
        self.assertEqual(report["status"], "blocked")
        self.assertEqual(next(x for x in report["checks"] if x["id"] == "web_api")["status"], "blocked")

    def test_worker_disabled_or_waiting_does_not_claim_complete_readiness(self):
        for field, value in (("backgroundWorker", "disabled"), ("agentStartup", "waiting")):
            def probe(key, port):
                result = self.ready(key, port)
                if key == "api":
                    result[field] = value
                return result
            report = deploy.running_status(self.root, probe=probe)
            self.assertEqual(report["status"], "blocked")
            item = next(x for x in report["checks"] if x["id"] == "background_execution")
            self.assertEqual(item["code"], "BACKGROUND_EXECUTION_UNAVAILABLE")

    def test_probe_preserves_safe_state_but_omits_private_body_fields(self):
        body = {"status": "ok", "service": "catalogue", "version": "0.7.0",
            "checks": {"startup": "ready", "backgroundWorker": "enabled", "agentStartup": "passed", "private": SECRET_ONE},
            "password": SECRET_TWO}
        with local_http(lambda h: json_response(h, body)) as port:
            result = deploy.probe_child("api", port)
        self.assertEqual(result["httpStatus"], 200)
        self.assertEqual(result["agentStartup"], "passed")
        self.assertNotIn(SECRET_ONE, json.dumps(result))
        self.assertNotIn(SECRET_TWO, json.dumps(result))

    def test_probe_never_follows_redirects(self):
        def redirect(handler):
            handler.send_response(302)
            handler.send_header("Location", "http://external.invalid/"+SECRET_ONE)
            handler.end_headers()
        with local_http(redirect) as port:
            result = deploy.probe_child("api", port)
        self.assertEqual(result["httpStatus"], 302)
        self.assertNotIn(SECRET_ONE, json.dumps(result))

    def test_oversized_json_and_non_json_are_explicit_bounded_failures(self):
        for body in ({"secret": SECRET_ONE*(deploy.JSON_BYTES//len(SECRET_ONE)+1)}, [SECRET_ONE]):
            with local_http(lambda h: json_response(h, body)) as port:
                result = deploy.probe_child("api", port)
            self.assertEqual(result["error"], "HTTP_BODY_INVALID")
            self.assertNotIn(SECRET_ONE, json.dumps(result))

    def test_slow_trickle_hits_absolute_child_deadline(self):
        def trickle(handler):
            handler.send_response(200)
            handler.send_header("Content-Type", "application/json")
            handler.end_headers()
            for _ in range(100):
                handler.wfile.write(b" ")
                handler.wfile.flush()
                time.sleep(0.1)
        with local_http(trickle) as port:
            started = time.monotonic()
            result = deploy.probe_child("api", port)
            elapsed = time.monotonic()-started
        self.assertEqual(result["error"], "HTTP_PROBE_DEADLINE")
        self.assertLess(elapsed, 6, "Probe must terminate its own child instead of waiting for socket inactivity")

    def test_occupied_port_is_reported_without_terminating_owner(self):
        with socket.socket() as owner:
            owner.bind(("127.0.0.1", 0))
            owner.listen()
            port = owner.getsockname()[1]
            result = deploy.port_check(port)
            self.assertEqual(result["code"], "PORT_UNAVAILABLE")
            self.assertEqual(owner.getsockname()[1], port)


if __name__ == "__main__":
    unittest.main()
