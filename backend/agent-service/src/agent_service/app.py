"""FastAPI application.

/healthz is always mounted. Two hooks stay off unless the process asks for them:

- LLM_PROVIDER=fake mounts POST /api/v1/tickets/run. The model is DeterministicFakeLlm,
  or the LlmPort passed into create_app.
- DEMO_CONSOLE=true serves the read-only support console and a same-origin account proxy.

A real provider still has no ticket HTTP API. The console is not a place business rules live.
"""

from __future__ import annotations

import os
from collections.abc import Mapping
from pathlib import Path
from typing import Any
from uuid import UUID

from fastapi import FastAPI, HTTPException
from fastapi.staticfiles import StaticFiles

from agent_service.agent.fake_llm import DeterministicFakeLlm
from agent_service.agent.graph import AgentResult, Ticket, run_ticket
from agent_service.agent.llm import LlmPort
from agent_service.errors import ToolError
from agent_service.support_core import SupportCoreClient, SupportCoreSettings

_DEMO_TRUE = frozenset({"1", "true", "yes"})
_TOOL_STATUS = {
    "unauthorized": 401,
    "forbidden": 403,
    "not_found": 404,
    "invalid_input": 422,
    "backend_error": 502,
}


def create_app(
    environ: Mapping[str, str] | None = None,
    *,
    support_core: SupportCoreClient | None = None,
    llm: LlmPort | None = None,
) -> FastAPI:
    """Build a new application instance (one per process, or one per test)."""
    env = os.environ if environ is None else environ
    app = FastAPI(title="agent-service")

    @app.get("/healthz")
    def healthz() -> dict[str, str]:
        # Liveness only: the process is up. Dependency checks belong in a separate readiness probe.
        return {"status": "ok"}

    fake = env.get("LLM_PROVIDER", "").strip() == "fake"
    demo = env.get("DEMO_CONSOLE", "").strip().lower() in _DEMO_TRUE
    if not fake and not demo:
        return app

    client = (
        support_core
        if support_core is not None
        else SupportCoreClient(SupportCoreSettings.from_env(env))
    )
    if fake:
        _mount_ticket_run(app, client, llm if llm is not None else DeterministicFakeLlm())
    if demo:
        _mount_demo(app, client, _console_dir(env))
    return app


def _console_dir(env: Mapping[str, str]) -> Path:
    configured = env.get("CONSOLE_STATIC_DIR", "").strip()
    if configured:
        directory = Path(configured)
    else:
        # backend/agent-service/src/agent_service/app.py -> repository root.
        directory = Path(__file__).resolve().parents[4] / "frontend" / "console"
    if not directory.is_dir():
        raise RuntimeError(f"DEMO_CONSOLE static directory does not exist: {directory}")
    return directory


def _mount_ticket_run(app: FastAPI, client: SupportCoreClient, llm: LlmPort) -> None:
    @app.post("/api/v1/tickets/run")
    def run_one(ticket: Ticket) -> AgentResult:
        """Investigate one ticket. The model is the injected fake; nothing is written."""
        return run_ticket(ticket, llm, client)


def _mount_demo(app: FastAPI, client: SupportCoreClient, directory: Path) -> None:
    @app.get("/api/v1/demo/health")
    def demo_health() -> dict[str, str]:
        status = client.probe("/actuator/health")
        return {"agent": "ok", "support_core": "up" if status == 200 else "down"}

    @app.get("/api/v1/demo/account/{customer_id}")
    def demo_account(customer_id: UUID) -> dict[str, Any]:
        """Proxy the session reads so the browser never sees the service key."""
        try:
            customer = client.get_json("/api/v1/me/customer", customer_id)
            subscriptions = client.get_json("/api/v1/me/subscriptions", customer_id)
            orders = client.get_json("/api/v1/me/orders", customer_id)
        except ToolError as exc:
            raise HTTPException(
                status_code=_TOOL_STATUS.get(exc.kind, 502), detail=exc.kind
            ) from exc
        if (
            not isinstance(customer, dict)
            or not isinstance(subscriptions, list)
            or not isinstance(orders, list)
        ):
            raise HTTPException(status_code=502, detail="backend_error")
        return {"customer": customer, "subscriptions": subscriptions, "orders": orders}

    app.mount("/console", StaticFiles(directory=directory, html=True), name="console")
