"""Fake LLM and the HTTP hooks that exist only when the process asks for them."""

import json
from collections.abc import Sequence
from pathlib import Path
from uuid import UUID

import httpx
import pytest
from fastapi.testclient import TestClient
from langchain_core.messages import BaseMessage, ToolMessage

from agent_service.agent.claims import find_unsupported_claims
from agent_service.agent.fake_llm import DeterministicFakeLlm
from agent_service.agent.graph import Ticket, run_ticket
from agent_service.agent.llm import DraftResponse, ModelTurn, TriageResult
from agent_service.app import create_app
from agent_service.support_core import SupportCoreClient, SupportCoreSettings

PRIYA = UUID("00000000-0000-4000-8000-000000000101")
UNKNOWN = UUID("00000000-0000-4000-8000-000000000099")
ORDER_NEW = "00000000-0000-4000-8000-000000000402"
ORDER_OLD = "00000000-0000-4000-8000-000000000401"
SUB = "00000000-0000-4000-8000-000000000301"
CONSOLE_DIR = Path(__file__).resolve().parents[3] / "frontend" / "console"

CUSTOMER = {
    "id": str(PRIYA),
    "email": "priya.shah@example.com",
    "name": "Priya Shah",
    "createdAt": "2026-05-01T00:00:00Z",
}
SUBS = [
    {
        "id": SUB,
        "planCode": "pro-monthly",
        "planName": "Pro",
        "priceCents": 4900,
        "currency": "USD",
        "billingInterval": "MONTH",
        "status": "ACTIVE",
        "currentPeriodEnd": "2026-12-20T00:00:00Z",
    }
]
ORDERS = [
    {
        "id": ORDER_NEW,
        "subscriptionId": SUB,
        "amountCents": 4900,
        "currency": "USD",
        "status": "PAID",
        "createdAt": "2026-11-29T10:03:00Z",
    },
    {
        "id": ORDER_OLD,
        "subscriptionId": SUB,
        "amountCents": 4900,
        "currency": "USD",
        "status": "PAID",
        "createdAt": "2026-11-29T10:00:00Z",
    },
]
BILLING_TEXT = "I was charged twice for my Pro plan this month."
PRODUCT_TEXT = "How do I export my data to CSV?"


def _env(**values: str) -> dict[str, str]:
    return values


def _client(sent: list[httpx.Request] | None = None) -> SupportCoreClient:
    def handler(request: httpx.Request) -> httpx.Response:
        if sent is not None:
            sent.append(request)
        if request.url.path == "/actuator/health":
            return httpx.Response(200, json={"status": "UP"})
        if request.headers.get("X-Customer-Id") == str(UNKNOWN):
            return httpx.Response(404, json={"detail": "Customer not found."})
        if request.url.path == "/api/v1/me/customer":
            return httpx.Response(200, json=CUSTOMER)
        if request.url.path == "/api/v1/me/subscriptions":
            return httpx.Response(200, json=SUBS)
        if request.url.path == "/api/v1/me/orders":
            return httpx.Response(200, json=ORDERS)
        return httpx.Response(500, json={"detail": "unexpected path"})

    return SupportCoreClient(
        SupportCoreSettings(base_url="http://support-core", service_key="test-service-key"),
        transport=httpx.MockTransport(handler),
    )


def _tool_messages(orders: list[dict[str, object]]) -> list[ToolMessage]:
    return [
        ToolMessage(content=json.dumps(orders), tool_call_id="call-orders"),
        ToolMessage(content=json.dumps(SUBS), tool_call_id="call-subs"),
        ToolMessage(content=json.dumps(CUSTOMER), tool_call_id="call-customer"),
    ]


class ProductOnly:
    def triage(self, ticket_prompt: str) -> TriageResult:
        return TriageResult(category="product", summary="injected")

    def investigate_turn(self, messages: Sequence[BaseMessage]) -> ModelTurn:
        raise AssertionError("injected model should not investigate")

    def draft(self, messages: Sequence[BaseMessage]) -> DraftResponse:
        raise AssertionError("injected model should not draft")


def test_duplicate_paid_charges_are_a_refund_the_model_does_not_approve() -> None:
    draft = DeterministicFakeLlm().draft(_tool_messages(ORDERS))

    assert len(draft.recommended_actions) == 1
    action = draft.recommended_actions[0]
    assert action.action == "issue_refund"
    assert action.order_id == ORDER_NEW
    assert action.amount_cents == 4900
    assert action.needs_approval is False
    assert find_unsupported_claims(draft.customer_reply, frozenset()) == []


def test_different_amounts_are_not_a_duplicate() -> None:
    distinct = [dict(ORDERS[0]), dict(ORDERS[1], amountCents=2500)]

    assert DeterministicFakeLlm().draft(_tool_messages(distinct)).recommended_actions == []


def test_billing_ticket_uses_the_read_tools_and_code_requires_approval() -> None:
    sent: list[httpx.Request] = []
    core = _client(sent)
    try:
        result = run_ticket(
            Ticket(ticket_id="T-1", customer_id=PRIYA, text=BILLING_TEXT),
            DeterministicFakeLlm(),
            core,
        )
    finally:
        core.close()

    assert result.outcome == "answered"
    assert result.draft is not None
    assert result.draft.recommended_actions[0].needs_approval is True
    assert result.draft.recommended_actions[0].order_id == ORDER_NEW
    assert "guard:rewrite" not in result.trace
    assert "triage:billing" in result.trace
    assert "tool:get_orders" in result.trace
    assert sent[0].headers["X-Customer-Id"] == str(PRIYA)
    assert sent[0].headers["X-Service-Key"] == "test-service-key"
    second = _client()
    try:
        again = run_ticket(
            Ticket(ticket_id="T-1", customer_id=PRIYA, text=BILLING_TEXT),
            DeterministicFakeLlm(),
            second,
        )
    finally:
        second.close()
    assert again.draft == result.draft


def test_product_question_hands_off_without_reading_the_account() -> None:
    sent: list[httpx.Request] = []
    core = _client(sent)
    try:
        result = run_ticket(
            Ticket(ticket_id="T-2", customer_id=PRIYA, text=PRODUCT_TEXT),
            DeterministicFakeLlm(),
            core,
        )
    finally:
        core.close()

    assert result.outcome == "handoff"
    assert result.handoff_reason == "out_of_scope"
    assert sent == []


def test_hooks_are_absent_unless_enabled() -> None:
    with TestClient(create_app(_env())) as http:
        assert http.get("/healthz").json() == {"status": "ok"}
        assert http.get("/console/").status_code == 404
        assert http.get("/api/v1/demo/health").status_code == 404
        assert http.post("/api/v1/tickets/run", json={}).status_code == 404


def test_ticket_route_uses_the_injected_model() -> None:
    core = _client()
    try:
        app = create_app(_env(LLM_PROVIDER="fake"), support_core=core, llm=ProductOnly())
        with TestClient(app) as http:
            response = http.post(
                "/api/v1/tickets/run",
                json={"ticket_id": "T-3", "customer_id": str(PRIYA), "text": BILLING_TEXT},
            )
    finally:
        core.close()

    assert response.status_code == 200
    assert response.json()["handoff_reason"] == "out_of_scope"


def test_ticket_route_runs_the_default_fake_end_to_end() -> None:
    core = _client()
    try:
        app = create_app(_env(LLM_PROVIDER="fake"), support_core=core)
        with TestClient(app) as http:
            response = http.post(
                "/api/v1/tickets/run",
                json={"ticket_id": "T-1", "customer_id": str(PRIYA), "text": BILLING_TEXT},
            )
            unknown = http.post(
                "/api/v1/tickets/run",
                json={"ticket_id": "T-missing", "customer_id": str(UNKNOWN), "text": BILLING_TEXT},
            )
            malformed = http.post("/api/v1/tickets/run", json={"ticket_id": "T-bad"})
    finally:
        core.close()

    assert response.status_code == 200
    body = response.json()
    assert body["outcome"] == "answered"
    assert body["draft"]["recommended_actions"][0]["needs_approval"] is True
    assert body["draft"]["recommended_actions"][0]["order_id"] == ORDER_NEW
    assert unknown.status_code == 200
    assert unknown.json()["handoff_reason"] == "tool_not_found"
    assert malformed.status_code == 422


def test_demo_console_serves_the_page_and_proxies_the_account() -> None:
    core = _client()
    try:
        app = create_app(_env(DEMO_CONSOLE="true"), support_core=core)
        with TestClient(app) as http:
            page = http.get("/console/")
            health = http.get("/api/v1/demo/health")
            account = http.get(f"/api/v1/demo/account/{PRIYA}")
            missing = http.get(f"/api/v1/demo/account/{UNKNOWN}")
    finally:
        core.close()

    assert page.status_code == 200
    assert "Support Console" in page.text
    assert health.json() == {"agent": "ok", "support_core": "up"}
    assert account.status_code == 200
    assert account.json()["customer"]["email"] == "priya.shah@example.com"
    assert len(account.json()["orders"]) == 2
    assert missing.status_code == 404


def test_demo_health_reports_support_core_down() -> None:
    def boom(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("refused")

    core = SupportCoreClient(
        SupportCoreSettings(base_url="http://support-core", service_key="test-service-key"),
        transport=httpx.MockTransport(boom),
    )
    try:
        app = create_app(
            _env(DEMO_CONSOLE="true", CONSOLE_STATIC_DIR=str(CONSOLE_DIR)),
            support_core=core,
        )
        with TestClient(app) as http:
            body = http.get("/api/v1/demo/health").json()
    finally:
        core.close()

    assert body == {"agent": "ok", "support_core": "down"}


def test_demo_console_refuses_a_missing_directory() -> None:
    with pytest.raises(RuntimeError, match="static directory"):
        create_app(
            _env(
                DEMO_CONSOLE="true",
                CONSOLE_STATIC_DIR="/tmp/rapportai-missing-console",
                SUPPORT_CORE_URL="http://support-core",
                SUPPORT_CORE_SERVICE_API_KEY="test-service-key",
            )
        )
