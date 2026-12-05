"""HTTP client for support-core. The only way agent-service reaches account data."""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass, field
from typing import Any
from uuid import UUID

import httpx

from agent_service.errors import ToolError, ToolErrorKind

# Explicit timeouts (seconds): a slow backend becomes a backend_error, never a hang.
SUPPORT_CORE_TIMEOUT = httpx.Timeout(5.0, connect=2.0)

_STATUS_KINDS: dict[int, ToolErrorKind] = {
    401: "unauthorized",
    403: "forbidden",
    404: "not_found",
}


@dataclass(frozen=True)
class SupportCoreSettings:
    base_url: str
    service_key: str = field(repr=False)  # never printed in logs or tracebacks

    @classmethod
    def from_env(cls, environ: Mapping[str, str]) -> SupportCoreSettings:
        """Fail closed: no defaults for the URL or the key."""
        base_url = environ.get("SUPPORT_CORE_URL", "").strip()
        service_key = environ.get("SUPPORT_CORE_SERVICE_API_KEY", "").strip()
        if not base_url or not service_key:
            raise RuntimeError("SUPPORT_CORE_URL and SUPPORT_CORE_SERVICE_API_KEY must be set")
        return cls(base_url=base_url, service_key=service_key)


class SupportCoreClient:
    def __init__(
        self, settings: SupportCoreSettings, transport: httpx.BaseTransport | None = None
    ) -> None:
        self._http = httpx.Client(
            base_url=settings.base_url,
            timeout=SUPPORT_CORE_TIMEOUT,
            headers={"X-Service-Key": settings.service_key},
            transport=transport,
        )

    def get_json(self, path: str, customer_id: UUID) -> Any:
        """GET a session-scoped path for the given customer; any failure becomes a ToolError."""
        try:
            response = self._http.get(path, headers={"X-Customer-Id": str(customer_id)})
        except httpx.HTTPError as exc:
            reason = type(exc).__name__
            raise ToolError("backend_error", f"support-core unreachable: {reason}") from exc

        if response.status_code != 200:
            kind = _STATUS_KINDS.get(response.status_code, "backend_error")
            raise ToolError(kind, f"support-core returned {response.status_code}")
        try:
            return response.json()
        except ValueError as exc:
            raise ToolError("backend_error", "support-core returned a non-JSON body") from exc

    def probe(self, path: str) -> int | None:
        """GET a path that is not customer-scoped. None when the connection fails."""
        try:
            response = self._http.get(path)
        except httpx.HTTPError:
            return None
        return response.status_code

    def close(self) -> None:
        self._http.close()
