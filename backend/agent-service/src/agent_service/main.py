"""ASGI entry point: `uv run uvicorn agent_service.main:app`."""

from agent_service.app import create_app

app = create_app()
