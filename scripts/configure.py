#!/usr/bin/env python3
"""Create ignored, unique development secrets. Never prints their values."""
import os
from pathlib import Path
import secrets
import sys

from deploy_config import ConfigurationError, public_error, read_env

root = Path(__file__).resolve().parents[1]
target = root / ".env"
body = ("# Local development secrets; never commit this file.\n"
        "LOREATLAS_DATABASE_NAME=loreatlas\n"
        f"DATABASE_PASSWORD={secrets.token_urlsafe(32)}\n"
        f"LOREATLAS_ADMIN_TOKEN={secrets.token_urlsafe(36)}\n")
try:
    descriptor = os.open(target, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
except FileExistsError:
    try:
        read_env(target)
    except ConfigurationError as error:
        message, action = public_error(str(error))
        print(f"{error}: {message}\n{action}", file=sys.stderr)
        raise SystemExit(2) from None
    print("Existing valid .env preserved. No credentials or permissions were changed.")
    raise SystemExit(0)
except OSError:
    raise SystemExit("Cannot create .env. Check the project directory permissions; no secrets were printed.") from None
with os.fdopen(descriptor, "w") as output:
    os.fchmod(output.fileno(), 0o600)
    output.write(body)
print("Created .env with unique local credentials. Values are not printed.")
