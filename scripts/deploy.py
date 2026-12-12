#!/usr/bin/env python3
"""Read-only local deployment checks; no install, container start or data deletion.

doctor checks prerequisites before Compose startup. status checks the running
loopback services (including a native development stack) and both Web proxies.
Reports never contain configuration values, raw child output, HTTP bodies or
credentials. Each HTTP probe runs in a killable child with a wall deadline.
"""
from __future__ import annotations

import argparse
from concurrent.futures import ThreadPoolExecutor
import datetime as dt
import json
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import sys
import urllib.error
import urllib.request
from urllib.parse import urlsplit

from deploy_config import ALLOWED_KEYS, ConfigurationError, public_error, read_env

ROOT = Path(__file__).resolve().parents[1]
MIN_COMPOSE = (2, 20, 0)
COMMAND_TIMEOUT = 5
PROBE_TIMEOUT = 3
JSON_BYTES = 64 * 1024
SEMVER = re.compile(r"v?(\d{1,4})\.(\d{1,4})\.(\d{1,4})(?:[-+][A-Za-z0-9.-]{1,40})?")
ENDPOINTS = {
    "api": (18080, "/api/v1/health/ready", "catalogue"),
    "agent": (18081, "/ready", "agent"),
    "web_api": (3000, "/api/v1/health/ready", "catalogue"),
    "web_agent": (3000, "/agent/v1/capabilities", "capabilities"),
    "web": (3000, "/", "html"),
}
COMPOSE_DEFAULTS = {"LOREATLAS_DATABASE_NAME": "loreatlas",
    "LOREATLAS_ALLOWED_ORIGINS": "http://localhost:3000,http://127.0.0.1:3000",
    "LOREATLAS_COOKIE_SECURE": "false", "LOREATLAS_PLANNER_ENABLED": "false",
    "LOREATLAS_PLANNER_ALLOW_LOCAL_HTTP": "false", "LOREATLAS_RUN_WORKER_ENABLED": "true"}


def check(key: str, passed: bool, message: str, *, code: str | None = None,
          next_step: str | None = None, warning: bool = False, **facts) -> dict:
    item = {"id": key, "status": "warn" if warning else "pass" if passed else "blocked",
            "code": code or ("OK" if passed else "CHECK_FAILED"), "message": message, **facts}
    if next_step:
        item["nextStep"] = next_step
    return item


def base_report(kind: str, root: Path) -> dict:
    report = {"schemaVersion": 1, "kind": kind, "checkedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
              "status": "blocked", "release": None, "readOnly": True, "secretsIncluded": False,
              "checks": []}
    try:
        version = json.loads((root / "package.json").read_text())["version"]
        if not isinstance(version, str) or not SEMVER.fullmatch(version):
            raise ValueError
        report["release"] = version
        report["checks"].append(check("release", True, "已读取源码版本。", version=version))
    except (OSError, ValueError, KeyError, TypeError):
        report["checks"].append(check("release", False, "无法读取有效的项目版本。",
            code="RELEASE_INVALID", next_step="从完整源码包中的 LoreAtlas 目录运行脚本。"))
    return report


def finish(report: dict) -> dict:
    report["status"] = "blocked" if any(x["status"] == "blocked" for x in report["checks"]) else "pass"
    return report


def command(args: list[str], *, timeout: float = COMMAND_TIMEOUT) -> subprocess.CompletedProcess:
    # Caller consumes only narrowly parsed fields and never includes raw output in a report.
    return subprocess.run(args, capture_output=True, text=True, encoding="utf-8", errors="replace",
                          timeout=timeout, check=False)


def docker_checks(find=shutil.which, run=command, environment=None) -> list[dict]:
    environment = os.environ if environment is None else environment
    executable = find("docker")
    if not executable:
        return [check("docker_cli", False, "未找到 Docker CLI。", code="DOCKER_MISSING",
                      next_step="安装适用于本机的 Docker Engine 和 Compose v2 插件后，运行 docker version 与 docker compose version。")]
    result = [check("docker_cli", True, "已找到 Docker CLI。")]
    try:
        client = run([executable, "--version"])
        match = re.fullmatch(r"Docker version (v?\d{1,4}\.\d{1,4}\.\d{1,4}(?:[-+][A-Za-z0-9.-]{1,40})?), build [A-Za-z0-9._-]{1,80}",
                             client.stdout.strip()) if client.returncode == 0 else None
        result.append(check("docker_client_version", match is not None,
            "已读取 Docker CLI 版本。" if match else "无法识别 Docker CLI 版本。",
            code="OK" if match else "DOCKER_CLIENT_VERSION_UNKNOWN",
            next_step=None if match else "docker --version",
            **({"version": match[1].removeprefix("v")} if match else {})))
    except (OSError, subprocess.TimeoutExpired):
        result.append(check("docker_client_version", False, "Docker CLI 版本检查未完成。",
                            code="DOCKER_CLIENT_UNAVAILABLE", next_step="docker --version"))
    try:
        compose = run([executable, "compose", "version", "--short"])
        match = SEMVER.fullmatch(compose.stdout.strip()) if compose.returncode == 0 else None
        supported = match is not None and tuple(map(int, match.groups())) >= MIN_COMPOSE
        result.append(check("compose_version", supported,
            "Compose 版本满足本项目最低要求。" if supported else "需要 Compose 2.20.0 或更新版本。",
            code="OK" if supported else "COMPOSE_VERSION_UNSUPPORTED",
            next_step=None if supported else "docker compose version",
            **({"version": compose.stdout.strip().removeprefix("v")} if match else {})))
    except (OSError, subprocess.TimeoutExpired):
        result.append(check("compose_version", False, "Compose 版本检查未完成。",
                            code="COMPOSE_UNAVAILABLE", next_step="docker compose version"))
    # Do not accidentally inspect a remote daemon inherited from DOCKER_HOST/context.
    host = environment.get("DOCKER_HOST", "")
    if host and not is_local_docker_host(host):
        result.append(check("docker_daemon", False, "当前 Docker 配置指向非本机端点，未连接该端点。",
            code="REMOTE_DOCKER_CONTEXT", next_step="选择本机 Docker context，并清除不适用的 DOCKER_HOST 覆盖后重新检查。"))
        return result
    try:
        context = run([executable, "context", "inspect"])
        contexts = json.loads(context.stdout) if context.returncode == 0 and len(context.stdout) <= JSON_BYTES else []
        endpoint = contexts[0]["Endpoints"]["docker"]["Host"] if len(contexts) == 1 else None
        if not isinstance(endpoint, str) or not is_local_docker_host(endpoint):
            result.append(check("docker_daemon", False, "无法确认当前 context 使用本机 Unix socket，未查询 daemon。",
                code="REMOTE_OR_UNKNOWN_DOCKER_CONTEXT", next_step="docker context ls"))
            return result
        daemon = run([executable, "info", "--format", "{{json .ServerVersion}}"])
        version = json.loads(daemon.stdout) if daemon.returncode == 0 and len(daemon.stdout) < 1024 else None
        if not isinstance(version, str) or not SEMVER.fullmatch(version):
            raise ValueError
        result.append(check("docker_daemon", True, "本机 Docker daemon 可达。", version=version))
    except (OSError, subprocess.TimeoutExpired, ValueError, KeyError, IndexError, TypeError):
        result.append(check("docker_daemon", False, "无法读取本机 Docker daemon 状态。",
            code="DOCKER_DAEMON_UNAVAILABLE", next_step="启动本机 Docker 服务并确认当前用户权限，再运行 docker info。"))
    return result


def is_local_docker_host(host: str) -> bool:
    try:
        parsed = urlsplit(host)
    except ValueError:
        return False
    return parsed.scheme == "unix" and not parsed.netloc and parsed.path.startswith("/") and not parsed.query and not parsed.fragment


def port_check(port: int) -> dict:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
            probe.bind(("127.0.0.1", port))
        return check(f"port_{port}", True, f"本机回环端口 {port} 当前可绑定。", port=port)
    except OSError:
        return check(f"port_{port}", False, f"本机回环端口 {port} 当前不可绑定。", port=port,
            code="PORT_UNAVAILABLE", next_step="若项目已启动，运行 python3 scripts/deploy.py status；否则检查端口占用，不要直接终止未知进程。")


def doctor(root: Path = ROOT, *, docker_probe=docker_checks, port_probe=port_check, environment=None) -> dict:
    environment = os.environ if environment is None else environment
    report = base_report("local-compose-preflight", root)
    writable = os.access(root, os.W_OK | os.X_OK)
    report["checks"].append(check("workspace_writable", writable,
        "项目目录可写；本检查未创建探测文件。" if writable else "当前用户不能写入项目目录。",
        code="OK" if writable else "WORKSPACE_NOT_WRITABLE",
        next_step=None if writable else "将源码解压到当前用户拥有的目录后运行，不要用 sudo 安装项目依赖。"))
    try:
        config = read_env(root / ".env")
        report["checks"].append(check("configuration", True, "本机配置格式、所属用户及私有权限有效；值未输出。"))
        inherited = [key for key in ALLOWED_KEYS if key in environment
                     and environment[key] != config.get(key, COMPOSE_DEFAULTS.get(key, ""))]
        compose_overrides = any(environment.get(key) for key in ("COMPOSE_FILE", "COMPOSE_PROFILES", "COMPOSE_PROJECT_NAME"))
        if inherited or compose_overrides:
            report["checks"].append(check("configuration_overrides", False,
                "检测到会改变本项目 Compose 配置的环境覆盖；本检查未采用或修改覆盖值。",
                code="CONFIG_ENVIRONMENT_OVERRIDE", next_step="在干净终端运行，或确认并清除本项目数据库、管理员及 COMPOSE_* 的旧环境覆盖，再重试。"))
        if config.get("LOREATLAS_RUN_WORKER_ENABLED", "true") == "false":
            report["checks"].append(check("background_worker_configuration", True,
                "后台推荐执行已配置为关闭（维护模式）。", warning=True, code="WORKER_DISABLED",
                next_step="需要恢复后台执行时，将 LOREATLAS_RUN_WORKER_ENABLED 设为 true 并重新创建 API 容器。"))
        if config.get("LOREATLAS_PLANNER_ENABLED", "false") == "true":
            report["checks"].append(check("model_configuration", True,
                "模型配置字段已填写；本检查没有连接供应商或发起模型调用。", warning=True,
                code="MODEL_CANARY_NOT_RUN"))
    except ConfigurationError as error:
        message, action = public_error(str(error))
        report["checks"].append(check("configuration", False, message, code=str(error), next_step=action))
    report["checks"].extend(docker_probe())
    report["checks"].extend(port_probe(port) for port in (3000, 18080, 18081))
    report["notes"] = ["端口可用性只是本次观测，不会保留端口。",
        "doctor 不安装软件、不启动容器、不修改配置，也不验证模型供应商。",
        "检查通过后可运行 docker compose up --build -d --wait；停止使用 docker compose down，不添加 -v。"]
    return finish(report)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def probe_http(key: str, port: int) -> dict:
    """Child-only I/O. The parent enforces the absolute process deadline."""
    _, path, kind = ENDPOINTS[key]
    request = urllib.request.Request(f"http://127.0.0.1:{port}{path}",
        headers={"Accept": "text/html" if kind == "html" else "application/json"})
    # Ignore proxy environment variables: all status requests stay on loopback.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    try:
        try:
            response = opener.open(request, timeout=2)
        except urllib.error.HTTPError as error:
            response = error
        with response:
            result = {"httpStatus": response.status}
            media = response.headers.get_content_type()
            if kind == "html":
                result["html"] = media == "text/html"
                return result
            raw = response.read(JSON_BYTES + 1)
            if len(raw) > JSON_BYTES or media != "application/json":
                return {**result, "error": "HTTP_BODY_INVALID"}
            body = json.loads(raw)
            if not isinstance(body, dict):
                return {**result, "error": "HTTP_BODY_INVALID"}
            version = body.get("version")
            if isinstance(version, str) and SEMVER.fullmatch(version):
                result["version"] = version
            if body.get("service") in {"catalogue", "agent"}:
                result["service"] = body["service"]
            if body.get("status") in {"ok", "unavailable"}:
                result["healthStatus"] = body["status"]
            if kind == "capabilities":
                result["capabilities"] = body.get("metadataOnly") is True and body.get("planner") in {"policy", "llm"}
            checks = body.get("checks", {})
            if isinstance(checks, dict):
                if checks.get("backgroundWorker") in {"enabled", "disabled"}:
                    result["backgroundWorker"] = checks["backgroundWorker"]
                if checks.get("startup") in {"ready", "starting"}:
                    result["startup"] = checks["startup"]
                if checks.get("agentStartup") in {"waiting", "passed", "disabled"}:
                    result["agentStartup"] = checks["agentStartup"]
            return result
    except Exception:
        return {"error": "HTTP_UNAVAILABLE"}


def probe_child(key: str, port: int, *, run=command) -> dict:
    try:
        completed = run([sys.executable, str(Path(__file__).resolve()), "_probe", key, "--port", str(port)],
                        timeout=PROBE_TIMEOUT)
        if completed.returncode != 0 or len(completed.stdout) > 4096:
            return {"error": "HTTP_PROBE_FAILED"}
        value = json.loads(completed.stdout)
        return value if isinstance(value, dict) else {"error": "HTTP_PROBE_FAILED"}
    except subprocess.TimeoutExpired:
        return {"error": "HTTP_PROBE_DEADLINE"}
    except (OSError, ValueError):
        return {"error": "HTTP_PROBE_FAILED"}


def running_status(root: Path = ROOT, *, api_port=18080, agent_port=18081, web_port=3000,
                   probe=probe_child) -> dict:
    report = base_report("local-running-service-status", root)
    ports = {"api": api_port, "agent": agent_port, "web_api": web_port, "web_agent": web_port, "web": web_port}
    with ThreadPoolExecutor(max_workers=5) as pool:
        pending = {key: pool.submit(probe, key, ports[key]) for key in ENDPOINTS}
        values = {key: future.result() for key, future in pending.items()}
    for key, value in values.items():
        kind = ENDPOINTS[key][2]
        ok = value.get("httpStatus") == 200
        if kind == "html":
            ok = ok and value.get("html") is True
        else:
            ok = ok and value.get("version") == report["release"] and report["release"] is not None
            if kind == "capabilities":
                ok = ok and value.get("capabilities") is True
            else:
                ok = ok and value.get("service") == kind and value.get("healthStatus") == "ok"
        facts = {name: value[name] for name in ("httpStatus", "version", "healthStatus", "service") if name in value}
        report["checks"].append(check(key, bool(ok),
            "服务响应与当前版本匹配。" if ok and kind != "html" else "Web 页面可达。" if ok else "服务或代理尚未就绪，或版本不匹配。",
            code="OK" if ok else value.get("error", "SERVICE_NOT_READY"), **facts,
            next_step=None if ok else "检查本机服务状态；更新源码后重新构建 API、Agent 和 Web，再重试 status。"))
    api = values["api"]
    if (api.get("backgroundWorker") == "disabled" or api.get("startup") == "starting"
            or api.get("agentStartup") in {"waiting", "disabled"}):
        report["checks"].append(check("background_execution", False,
            "后台执行处于维护关闭或启动等待状态，不能确认后台推荐可用。",
            code="BACKGROUND_EXECUTION_UNAVAILABLE",
            next_step="检查 LOREATLAS_RUN_WORKER_ENABLED，并等待 Agent 就绪后重试。",
            **{key: api[key] for key in ("backgroundWorker", "startup", "agentStartup") if key in api}))
    elif (api.get("backgroundWorker") == "enabled" and api.get("startup") == "ready"
          and api.get("agentStartup") == "passed"):
        report["checks"].append(check("background_execution", True,
            "API 报告后台执行已启用且启动阶段就绪；本检查没有创建推荐任务。",
            backgroundWorker="enabled", startup="ready", agentStartup="passed"))
    else:
        report["checks"].append(check("background_execution", False,
            "未获得当前版本的后台执行状态。", code="BACKGROUND_EXECUTION_UNKNOWN"))
    report["notes"] = ["这里只检查 HTTP 就绪与版本，不代替推荐任务、登录或备份恢复验收。",
        "Web 检查包含页面可达及两条代理的服务版本，不表示独立验证了 Web 构建版本。",
        "没有模型调用、登录、写库操作，也没有读取 .env。"]
    return finish(report)


def write_report(path: Path, report: dict) -> None:
    # Never overwrite an old report, .env or a source file on an accidental path.
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, "w", encoding="utf-8") as target:
        os.fchmod(target.fileno(), 0o600)
        json.dump(report, target, ensure_ascii=False, indent=2, allow_nan=False)
        target.write("\n")


def valid_port(text: str) -> int:
    try:
        port = int(text)
    except ValueError:
        raise argparse.ArgumentTypeError("port must be an integer") from None
    if not 1 <= port <= 65535:
        raise argparse.ArgumentTypeError("port must be between 1 and 65535")
    return port


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="action", required=True)
    for action in ("doctor", "status"):
        current = sub.add_parser(action)
        current.add_argument("--json", action="store_true", help="Print sanitized JSON")
        current.add_argument("--output", type=Path, help="Save a new report file; existing files are never replaced")
        if action == "status":
            current.add_argument("--api-port", type=valid_port, default=18080)
            current.add_argument("--agent-port", type=valid_port, default=18081)
            current.add_argument("--web-port", type=valid_port, default=3000)
    child = sub.add_parser("_probe", help=argparse.SUPPRESS)
    child.add_argument("endpoint", choices=ENDPOINTS)
    child.add_argument("--port", type=valid_port, required=True)
    args = parser.parse_args(argv)
    if args.action == "_probe":
        print(json.dumps(probe_http(args.endpoint, args.port), allow_nan=False))
        return 0
    report = doctor() if args.action == "doctor" else running_status(
        api_port=args.api_port, agent_port=args.agent_port, web_port=args.web_port)
    if args.output:
        try:
            write_report(args.output, report)
        except OSError:
            report["checks"].append(check("report_write", False,
                "报告未写入；已有文件未覆盖。请指定可写的新文件路径。", code="REPORT_WRITE_FAILED"))
            finish(report)
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2, allow_nan=False))
    else:
        print(f"LoreAtlas {report['release'] or 'unknown'}: {report['status']}")
        for item in report["checks"]:
            print(f"[{item['status']}] {item['id']}: {item['message']}")
            if item.get("nextStep"):
                print(f"  下一步：{item['nextStep']}")
        for note in report.get("notes", []):
            print(note)
    return 0 if report["status"] == "pass" else 2


if __name__ == "__main__":
    raise SystemExit(main())
