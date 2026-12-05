from fastapi.testclient import TestClient

from agent_service.app import create_app


def test_healthz_returns_ok() -> None:
    # Empty env: ambient LLM_PROVIDER / DEMO_CONSOLE must not change this test.
    client = TestClient(create_app({}))

    response = client.get("/healthz")

    assert response.status_code == 200
    assert response.json() == {"status": "ok"}
