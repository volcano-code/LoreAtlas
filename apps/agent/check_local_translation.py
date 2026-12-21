"""Opt-in loopback test of the private translator against a locally installed Qwen3.

The model gets two fixed synthetic fixtures, never files or text from environment variables.
"""

import hashlib
import json
import secrets
import sys
import time
import uuid
from datetime import UTC, datetime

from fastapi.testclient import TestClient

from loreatlas_agent.private_api import create_app

MODEL = "qwen3:8b-q4_K_M"
VERSION = "synthetic-warhammer-1"
SINGLE = ["Horus sent 12 messages."]
BATCH = [
    "Horus Lupercal read 3 reports.",
    "Two ships reached the bridge.",
    "The Death Guard sent 12 messages.",
    "Only 5 soldiers remained.",
]


def digest(data):
    canonical = json.dumps(data, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
    return hashlib.sha256(canonical.encode()).hexdigest()


def probe(client, texts):
    terms = [{"original": "Horus", "translation": "荷鲁斯"}]
    if len(texts) > 1:
        terms = [
            {"original": "Horus Lupercal", "translation": "荷鲁斯"},
            {"original": "Death Guard", "translation": "死亡守卫"},
        ]
    request_id = str(uuid.uuid4())
    fixture = {
        "model": MODEL,
        "maxTokens": 512 + 4 * sum(map(len, texts)),
        "context": "",
        "terms": terms,
        "segments": [{"id": f"0:{i}", "text": text} for i, text in enumerate(texts)],
    }
    start = time.monotonic()
    response = client.post("/internal/v1/translate", json={"requestId": request_id, **fixture})
    result = response.json()
    report = dict(
        requestId=request_id,
        inputSha256=digest(fixture),
        seconds=round(time.monotonic() - start, 3),
        segments=len(texts),
        status=response.status_code,
        passed=False,
    )
    if "usage" in result:
        report["usage"] = result["usage"]
    if response.status_code == 200 and result["requestId"] == request_id:
        rows = result["translations"]
        terms_ok = "荷鲁斯" in rows[0]["text"] and (
            len(texts) == 1 or "死亡守卫" in rows[2]["text"]
        )
        report.update(
            passed=terms_ok, termsMatch=terms_ok, idsAndDigitsMatch=True, outputSha256=digest(rows)
        )
    return report


def main():
    secret = secrets.token_urlsafe(48)
    env = {
        "LOREATLAS_TRANSLATION_SECRET": secret,
        "LOREATLAS_TRANSLATE_ENABLED": "true",
        "LOREATLAS_TRANSLATE_ALLOW_LOCAL_HTTP": "true",
        "LOREATLAS_TRANSLATE_BASE_URL": "http://127.0.0.1:11434/v1",
        "LOREATLAS_TRANSLATE_MODEL": MODEL,
        "LOREATLAS_TRANSLATE_API_KEY": "local-only",
        "LOREATLAS_TRANSLATE_TIMEOUT_SECONDS": "30",
    }
    with TestClient(create_app(env), headers={"Authorization": "Bearer " + secret}) as client:
        reports = [probe(client, SINGLE), probe(client, BATCH)]
    print(
        json.dumps(
            dict(
                version=VERSION, checkedAt=datetime.now(UTC).isoformat(), model=MODEL, cases=reports
            ),
            indent=2,
        )
    )
    return 0 if all(r["passed"] for r in reports) else 1


if __name__ == "__main__":
    sys.exit(main())
