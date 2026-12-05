"""Black-box checks for agent-service with the fake LLM. No provider key is used."""

import os

import httpx

PRIYA = "00000000-0000-4000-8000-000000000101"
UNKNOWN = "00000000-0000-4000-8000-000000000099"
DUPLICATE_ORDER = "00000000-0000-4000-8000-000000000402"
TIMEOUT = 20.0


def _agent() -> str:
    return os.environ["AGENT_BASE_URL"]


def _run(ticket_id: str, customer_id: str, text: str) -> httpx.Response:
    return httpx.post(
        f"{_agent()}/api/v1/tickets/run",
        json={"ticket_id": ticket_id, "customer_id": customer_id, "text": text},
        timeout=TIMEOUT,
    )


def test_healthz() -> None:
    response = httpx.get(f"{_agent()}/healthz", timeout=TIMEOUT)

    assert response.status_code == 200
    assert response.json() == {"status": "ok"}


def test_demo_health_sees_support_core() -> None:
    response = httpx.get(f"{_agent()}/api/v1/demo/health", timeout=TIMEOUT)

    assert response.status_code == 200
    assert response.json() == {"agent": "ok", "support_core": "up"}


def test_demo_account_matches_the_seed() -> None:
    response = httpx.get(f"{_agent()}/api/v1/demo/account/{PRIYA}", timeout=TIMEOUT)

    assert response.status_code == 200
    body = response.json()
    assert body["customer"]["email"] == "priya.shah@example.com"
    assert body["subscriptions"][0]["planCode"] == "pro-monthly"
    assert [order["id"] for order in body["orders"]] == [
        DUPLICATE_ORDER,
        "00000000-0000-4000-8000-000000000401",
    ]


def test_duplicate_charge_is_deterministic_and_needs_approval() -> None:
    first = _run("T-PY-1", PRIYA, "I was charged twice for my Pro plan this month.")
    second = _run("T-PY-1", PRIYA, "I was charged twice for my Pro plan this month.")

    assert first.status_code == 200
    body = first.json()
    assert body["outcome"] == "answered"
    action = body["draft"]["recommended_actions"][0]
    assert action["action"] == "issue_refund"
    assert action["needs_approval"] is True
    assert action["order_id"] == DUPLICATE_ORDER
    assert action["amount_cents"] == 4900
    assert "refund issued" not in body["draft"]["customer_reply"].lower()
    assert "tool:get_orders" in body["trace"]
    assert second.json()["draft"] == body["draft"]


def test_product_question_hands_off() -> None:
    response = _run("T-PY-2", PRIYA, "How do I export my data to CSV?")

    assert response.status_code == 200
    assert response.json()["outcome"] == "handoff"
    assert response.json()["handoff_reason"] == "out_of_scope"


def test_unknown_customer_hands_off() -> None:
    response = _run("T-PY-3", UNKNOWN, "I was charged twice for my Pro plan.")

    assert response.status_code == 200
    assert response.json()["handoff_reason"] == "tool_not_found"


def test_malformed_ticket_is_422() -> None:
    response = httpx.post(
        f"{_agent()}/api/v1/tickets/run",
        json={"ticket_id": "T-PY-bad"},
        timeout=TIMEOUT,
    )

    assert response.status_code == 422
