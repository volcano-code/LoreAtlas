from typing import Any

import httpx


class CatalogueUnavailable(Exception):
    """Upstream catalogue failure, without exposing response text or secrets."""


class ToolBudgetExceeded(Exception):
    pass


class CatalogueTools:
    """Per-run call budget; only fixed read-only paths are available."""

    def __init__(self, client: httpx.AsyncClient, max_calls: int = 8):
        self.client = client
        self.max_calls = max_calls
        self.calls = 0

    async def get(self, path: str, params: dict[str, Any] | None = None) -> dict[str, Any]:
        if path not in {"/api/v1/entities", "/api/v1/works", "/api/v1/catalog/snapshot"}:
            raise ValueError("Unregistered tool path")
        if self.calls >= self.max_calls:
            raise ToolBudgetExceeded()
        self.calls += 1
        try:
            async with self.client.stream("GET", path, params=params) as response:
                response.raise_for_status()
                payload = bytearray()
                async for chunk in response.aiter_bytes():
                    payload.extend(chunk)
                    limit = 4 * 1024 * 1024 if path == "/api/v1/catalog/snapshot" else 2_000_000
                    if len(payload) > limit:
                        raise CatalogueUnavailable("Catalogue response too large")
                import json

                result = json.loads(payload)
                if not isinstance(result, dict):
                    raise CatalogueUnavailable("Invalid catalogue response")
                if path != "/api/v1/catalog/snapshot" and not isinstance(result.get("items"), list):
                    raise CatalogueUnavailable("Invalid catalogue response")
                return result
        except (httpx.HTTPError, ValueError, TypeError) as exc:
            raise CatalogueUnavailable("Catalogue unavailable") from exc
