"""Read the small Compose configuration without evaluating shell or dotenv code.

Only validation codes leave this module. Secret values must never enter reports.
"""
from __future__ import annotations

import os
from pathlib import Path
import re
import stat
from urllib.parse import urlsplit

ENV_LIMIT = 64 * 1024
ALLOWED_KEYS = frozenset({
    "DATABASE_PASSWORD", "LOREATLAS_ADMIN_TOKEN", "LOREATLAS_ALLOWED_ORIGINS",
    "LOREATLAS_COOKIE_SECURE", "LOREATLAS_PLANNER_ENABLED",
    "LOREATLAS_PLANNER_BASE_URL", "LOREATLAS_PLANNER_MODEL",
    "LOREATLAS_PLANNER_API_KEY", "LOREATLAS_PLANNER_ALLOW_LOCAL_HTTP",
    "LOREATLAS_RUN_WORKER_ENABLED", "LOREATLAS_DATABASE_NAME", "LOREATLAS_DOCUMENT_KEY",
})
BOOLEAN_KEYS = frozenset({
    "LOREATLAS_COOKIE_SECURE", "LOREATLAS_PLANNER_ENABLED",
    "LOREATLAS_PLANNER_ALLOW_LOCAL_HTTP", "LOREATLAS_RUN_WORKER_ENABLED",
})


class ConfigurationError(ValueError):
    """A fixed, public error code; never include source text in the exception."""


def parse_env(text: str) -> dict[str, str]:
    result: dict[str, str] = {}
    if len(text.encode("utf-8")) > ENV_LIMIT:
        raise ConfigurationError("CONFIG_TOO_LARGE")
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        if "=" not in line:
            raise ConfigurationError("CONFIG_SYNTAX")
        key, value = line.split("=", 1)
        key, value = key.strip(), value.strip()
        if key not in ALLOWED_KEYS:
            raise ConfigurationError("CONFIG_UNKNOWN_KEY")
        if key in result:
            raise ConfigurationError("CONFIG_DUPLICATE_KEY")
        if value.startswith(("'", '"')):
            if len(value) < 2 or value[-1] != value[0]:
                raise ConfigurationError("CONFIG_SYNTAX")
            value = value[1:-1]
        # Compose interpolates '$'. Backslash/multiline/shell forms would require
        # a second interpreter, so fail explicitly instead of guessing a value.
        if any(char in value for char in ("$", "\\")) or any(ord(char) < 32 or ord(char) == 127 for char in value):
            raise ConfigurationError("CONFIG_INTERPOLATION_UNSUPPORTED")
        result[key] = value
    validate_values(result)
    return result


def validate_values(values: dict[str, str]) -> None:
    if not re.fullmatch(r"[a-z][a-z0-9_]{0,62}", values.get("LOREATLAS_DATABASE_NAME", "loreatlas")):
        raise ConfigurationError("CONFIG_DATABASE_NAME")
    for key in ("DATABASE_PASSWORD", "LOREATLAS_ADMIN_TOKEN"):
        value = values.get(key, "")
        if not re.fullmatch(r"[A-Za-z0-9_.:-]{32,256}", value):
            raise ConfigurationError("CONFIG_SECRET_FORMAT")
    if values["DATABASE_PASSWORD"] == values["LOREATLAS_ADMIN_TOKEN"]:
        raise ConfigurationError("CONFIG_SECRETS_MUST_DIFFER")
    # Exactly 32 bytes use 43 standard Base64 digits. Java's Base64.getDecoder()
    # accepts the final padding character or its omission. Empty disables uploads.
    document_key = values.get("LOREATLAS_DOCUMENT_KEY", "")
    if document_key and not re.fullmatch(r"[A-Za-z0-9+/]{43}=?", document_key):
        raise ConfigurationError("CONFIG_DOCUMENT_KEY")
    for key in BOOLEAN_KEYS:
        if key in values and values[key] not in {"true", "false"}:
            raise ConfigurationError("CONFIG_BOOLEAN")
    origins = values.get("LOREATLAS_ALLOWED_ORIGINS", "http://localhost:3000,http://127.0.0.1:3000")
    if len(origins) > 2048:
        raise ConfigurationError("CONFIG_ORIGIN")
    for origin in origins.split(","):
        try:
            url = urlsplit(origin)
            port = url.port
        except ValueError:
            raise ConfigurationError("CONFIG_ORIGIN") from None
        if (origin != origin.strip() or url.scheme not in {"http", "https"} or not url.hostname
                or url.username or url.password or url.path or url.query or url.fragment
                or (port is not None and not 1 <= port <= 65535)):
            raise ConfigurationError("CONFIG_ORIGIN")
    if values.get("LOREATLAS_COOKIE_SECURE", "false") == "true" and any(
            origin.startswith("http:") for origin in origins.split(",")):
        raise ConfigurationError("CONFIG_SECURE_COOKIE_HTTP_ORIGIN")
    if values.get("LOREATLAS_PLANNER_ALLOW_LOCAL_HTTP", "false") != "false":
        raise ConfigurationError("CONFIG_COMPOSE_LOCAL_MODEL_HTTP_DISABLED")
    if values.get("LOREATLAS_PLANNER_ENABLED", "false") == "true":
        endpoint = values.get("LOREATLAS_PLANNER_BASE_URL", "")
        try:
            parsed = urlsplit(endpoint)
            _ = parsed.port
        except ValueError:
            raise ConfigurationError("CONFIG_MODEL_ENDPOINT") from None
        if (not endpoint or len(endpoint) > 2048 or any(char.isspace() for char in endpoint)
                or parsed.scheme != "https" or not parsed.hostname or parsed.username or parsed.password
                or parsed.query or parsed.fragment or parsed.port == 0
                or not re.fullmatch(r"(?:/[A-Za-z0-9._~-]+)*/?", parsed.path)
                or any(segment in {".", ".."} for segment in parsed.path.split("/"))):
            raise ConfigurationError("CONFIG_MODEL_ENDPOINT")
        if not values.get("LOREATLAS_PLANNER_MODEL") or not values.get("LOREATLAS_PLANNER_API_KEY"):
            raise ConfigurationError("CONFIG_MODEL_INCOMPLETE")
        if (not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._:/-]{0,199}", values["LOREATLAS_PLANNER_MODEL"])
                or not 1 <= len(values["LOREATLAS_PLANNER_API_KEY"]) <= 4096
                or not all(33 <= ord(char) <= 126 for char in values["LOREATLAS_PLANNER_API_KEY"])):
            raise ConfigurationError("CONFIG_MODEL_FORMAT")


def read_env(path: Path) -> dict[str, str]:
    try:
        metadata = path.lstat()
    except FileNotFoundError:
        raise ConfigurationError("CONFIG_MISSING") from None
    except OSError:
        raise ConfigurationError("CONFIG_UNREADABLE") from None
    if not stat.S_ISREG(metadata.st_mode):
        raise ConfigurationError("CONFIG_NOT_REGULAR")
    if metadata.st_mode & 0o077:
        raise ConfigurationError("CONFIG_PERMISSIONS")
    if hasattr(os, "getuid") and metadata.st_uid != os.getuid():
        raise ConfigurationError("CONFIG_OWNER")
    if metadata.st_size > ENV_LIMIT:
        raise ConfigurationError("CONFIG_TOO_LARGE")
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        descriptor = os.open(path, flags)
        with os.fdopen(descriptor, "rb") as source:
            opened = os.fstat(source.fileno())
            if ((opened.st_dev, opened.st_ino) != (metadata.st_dev, metadata.st_ino)
                    or opened.st_mode & 0o077):
                raise ConfigurationError("CONFIG_CHANGED_DURING_READ")
            raw = source.read(ENV_LIMIT + 1)
        if len(raw) > ENV_LIMIT:
            raise ConfigurationError("CONFIG_TOO_LARGE")
        return parse_env(raw.decode("utf-8"))
    except ConfigurationError:
        raise
    except (OSError, UnicodeError):
        raise ConfigurationError("CONFIG_UNREADABLE") from None


ERROR_GUIDANCE = {
    "CONFIG_MISSING": ("尚未创建本机配置。", "python3 scripts/configure.py"),
    "CONFIG_PERMISSIONS": ("配置文件向其他用户开放了权限。", "chmod 600 .env"),
    "CONFIG_OWNER": ("请使用配置文件所属用户运行检查。", "id; stat -c '%a %U %n' .env"),
    "CONFIG_NOT_REGULAR": ("配置必须是普通文件，不能是符号链接。", "检查 .env 的文件类型，保留原凭据后修正路径。"),
    "CONFIG_DATABASE_NAME": ("目标数据库名称不符合安全标识符要求。", "LOREATLAS_DATABASE_NAME 使用小写字母开头、仅小写字母/数字/下划线且不超过 63 字符；省略时使用 loreatlas。"),
    "CONFIG_SECRET_FORMAT": ("数据库密码和管理凭据需分别为 32–256 位安全字符。", "核对 .env；支持英文字母、数字、下划线、点、冒号和短横线。不要直接重置已有数据库密码。"),
    "CONFIG_SECRETS_MUST_DIFFER": ("数据库密码与管理员凭据必须使用不同值。", "为管理员凭据设置独立值，并保留数据库当前密码。"),
    "CONFIG_DOCUMENT_KEY": ("文档密钥必须是 32 字节的标准 Base64 编码。", "核对 LOREATLAS_DOCUMENT_KEY。已有加密文件时请恢复原密钥，未启用上传时可留空。"),
    "CONFIG_SECURE_COOKIE_HTTP_ORIGIN": ("Secure Cookie 与 HTTP 来源不一致。", "本机 HTTP 使用 false；HTTPS 部署使用精确 HTTPS 来源和 true。"),
    "CONFIG_MODEL_INCOMPLETE": ("启用模型后缺少模型名或服务器端密钥。", "配置全部模型变量，或将 LOREATLAS_PLANNER_ENABLED 设为 false。"),
    "CONFIG_MODEL_ENDPOINT": ("模型端点不符合固定 HTTPS 端点要求。", "使用无用户名、密码、查询参数或片段的 HTTPS 地址。"),
    "CONFIG_COMPOSE_LOCAL_MODEL_HTTP_DISABLED": ("Compose 部署禁用模型本地 HTTP 例外。", "将 LOREATLAS_PLANNER_ALLOW_LOCAL_HTTP 设为 false。"),
}


def public_error(code: str) -> tuple[str, str]:
    return ERROR_GUIDANCE.get(code, (
        "配置文件格式无效或无法安全读取，原文件未改动。",
        "按 .env.example 核对键名、重复键、true/false 和精确来源；不支持变量插值或多行值。",
    ))
