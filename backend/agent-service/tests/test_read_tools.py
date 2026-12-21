"""Typed read tools: the customer comes from the ticket context, never from model arguments."""

import json
from collections.abc import Callable
from uuid import UUID

import httpx
import pytest

from agent_service.support_core import SupportCoreClient, SupportCoreSettings
from agent_service.tools import (
    GetCustomerInput,
    GetOrdersInput,
    GetSubscriptionsInput,
    ReadTools,
    SearchKbInput,
    TicketContext,
    ToolError,
)

SERVICE_KEY = "test-service-key"
TICKET_CUSTOMER = UUID("00000000-0000-4000-8000-000000000101")
OTHER_CUSTOMER = UUID("00000000-0000-4000-8000-000000000102")
SUBSCRIPTION = UUID("00000000-0000-4000-8000-000000000301")

CUSTOMER_JSON = {
    "id": str(TICKET_CUSTOMER),
    "email": "priya.shah@example.com",
    "name": "Priya Shah",
    "createdAt": "2026-05-15T10:00:00Z",
}
SUBSCRIPTION_JSON = {
    "id": str(SUBSCRIPTION),
    "planCode": "pro-monthly",
    "planName": "Pro",
    "priceCents": 4900,
    "currency": "USD",
    "billingInterval": "MONTH",
    "status": "ACTIVE",
    "currentPeriodEnd": "2026-12-29T10:00:00Z",
}

Handler = Callable[[httpx.Request], httpx.Response]


def make_tools(handler: Handler, sent: list[httpx.Request] | None = None) -> ReadTools:
    def recording(request: httpx.Request) -> httpx.Response:
        if sent is not None:
            sent.append(request)
        return handler(request)

    client = SupportCoreClient(
        SupportCoreSettings(base_url="http://support-core", service_key=SERVICE_KEY),
        transport=httpx.MockTransport(recording),
    )
    return ReadTools(client, TicketContext(ticket_id="T-1001", customer_id=TICKET_CUSTOMER))


def test_requests_carry_service_key_and_the_ticket_customer() -> None:
    sent: list[httpx.Request] = []
    tools = make_tools(lambda _: httpx.Response(200, json=CUSTOMER_JSON), sent)

    customer = tools.get_customer({})

    assert customer.email == "priya.shah@example.com"
    assert sent[0].url.path == "/api/v1/me/customer"
    assert sent[0].headers["X-Service-Key"] == SERVICE_KEY
    assert sent[0].headers["X-Customer-Id"] == str(TICKET_CUSTOMER)


def test_model_supplied_customer_id_is_rejected_and_nothing_is_sent() -> None:
    sent: list[httpx.Request] = []
    tools = make_tools(lambda _: httpx.Response(200, json=CUSTOMER_JSON), sent)

    with pytest.raises(ToolError) as error:
        tools.get_customer({"customer_id": str(OTHER_CUSTOMER)})

    assert error.value.kind == "invalid_input"
    assert sent == []


def test_customer_id_hidden_next_to_valid_arguments_is_rejected() -> None:
    sent: list[httpx.Request] = []
    tools = make_tools(lambda _: httpx.Response(200, json=SUBSCRIPTION_JSON), sent)

    with pytest.raises(ToolError) as error:
        tools.get_subscriptions(
            {"subscription_id": str(SUBSCRIPTION), "customer_id": str(OTHER_CUSTOMER)}
        )

    assert error.value.kind == "invalid_input"
    assert sent == []


def test_tool_input_schemas_have_no_customer_field() -> None:
    for schema in (GetCustomerInput, GetSubscriptionsInput, GetOrdersInput, SearchKbInput):
        properties = schema.model_json_schema().get("properties", {})
        assert not any("customer" in name.lower() for name in properties)
        assert "customer" not in json.dumps(properties).lower()


def test_subscription_lookup_uses_path_id_and_session_customer_header() -> None:
    sent: list[httpx.Request] = []
    tools = make_tools(lambda _: httpx.Response(200, json=SUBSCRIPTION_JSON), sent)

    subscriptions = tools.get_subscriptions({"subscription_id": str(SUBSCRIPTION)})

    assert [s.plan_code for s in subscriptions] == ["pro-monthly"]
    assert sent[0].url.path == f"/api/v1/me/subscriptions/{SUBSCRIPTION}"
    assert sent[0].headers["X-Customer-Id"] == str(TICKET_CUSTOMER)


@pytest.mark.parametrize(
    ("status", "kind"),
    [(401, "unauthorized"), (403, "forbidden"), (404, "not_found"), (500, "backend_error")],
)
def test_http_errors_become_typed_tool_errors(status: int, kind: str) -> None:
    tools = make_tools(lambda _: httpx.Response(status, json={"status": status}))

    with pytest.raises(ToolError) as error:
        tools.get_orders({})

    assert error.value.kind == kind


def test_timeout_is_a_backend_error() -> None:
    def timeout(request: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout("slow", request=request)

    with pytest.raises(ToolError) as error:
        make_tools(timeout).get_customer({})

    assert error.value.kind == "backend_error"


def test_unexpected_response_shape_is_a_backend_error() -> None:
    tools = make_tools(lambda _: httpx.Response(200, json={"unexpected": True}))

    with pytest.raises(ToolError) as error:
        tools.get_customer({})

    assert error.value.kind == "backend_error"


def test_settings_refuse_to_load_without_url_or_key() -> None:
    with pytest.raises(RuntimeError):
        SupportCoreSettings.from_env({"SUPPORT_CORE_URL": "http://support-core"})
    with pytest.raises(RuntimeError):
        SupportCoreSettings.from_env({"SUPPORT_CORE_SERVICE_API_KEY": SERVICE_KEY})


# --- search_kb: the model gives only the question; k is fixed in code ---

KB_JSON = [
    {
        "slug": "duplicate-charge-policy",
        "title": "Duplicate charges",
        "body": "Example policy for a demo SaaS. ...",
        "score": 0.49,
    }
]


def test_search_kb_sends_the_question_with_k_fixed_at_3() -> None:
    sent: list[httpx.Request] = []
    tools = make_tools(lambda _: httpx.Response(200, json=KB_JSON), sent)

    hits = tools.search_kb({"query": "charged twice"})

    assert [h.slug for h in hits] == ["duplicate-charge-policy"]
    assert sent[0].url.path == "/api/v1/kb/search"
    assert sent[0].url.params["q"] == "charged twice"
    assert sent[0].url.params["k"] == "3"
    assert sent[0].headers["X-Service-Key"] == SERVICE_KEY


@pytest.mark.parametrize("args", [{"query": "refund", "k": 5}, {"query": ""}, {}])
def test_search_kb_rejects_model_chosen_k_and_empty_questions(args: dict[str, object]) -> None:
    sent: list[httpx.Request] = []
    tools = make_tools(lambda _: httpx.Response(200, json=KB_JSON), sent)

    with pytest.raises(ToolError) as error:
        tools.search_kb(args)

    assert error.value.kind == "invalid_input"
    assert sent == []


def test_search_kb_with_no_match_is_an_empty_list() -> None:
    tools = make_tools(lambda _: httpx.Response(200, json=[]))

    assert tools.search_kb({"query": "reset my password"}) == []


# --- get_plan: code-only, never offered to the model ---

PLAN_JSON = {
    "code": "basic-monthly",
    "name": "Basic",
    "priceCents": 900,
    "currency": "USD",
    "billingInterval": "MONTH",
}


def test_get_plan_reads_one_plan_from_the_catalog() -> None:
    sent: list[httpx.Request] = []
    tools = make_tools(lambda request: httpx.Response(200, json=PLAN_JSON), sent)

    plan = tools.get_plan("basic-monthly")

    assert (plan.code, plan.name, plan.price_cents, plan.currency, plan.billing_interval) == (
        "basic-monthly",
        "Basic",
        900,
        "USD",
        "MONTH",
    )
    assert [r.url.path for r in sent] == ["/api/v1/plans/basic-monthly"]


def test_get_plan_for_an_unknown_code_is_not_found() -> None:
    tools = make_tools(lambda request: httpx.Response(404, json={"status": 404}))

    with pytest.raises(ToolError) as caught:
        tools.get_plan("no-such-plan")

    assert caught.value.kind == "not_found"


@pytest.mark.parametrize("code", ["../me/customer", "a/b", "..", "%2e%2e", "x?y=1"])
def test_get_plan_sends_the_code_as_one_encoded_path_segment(code: str) -> None:
    # The code comes from the model's draft. It must never reach another route.
    sent: list[httpx.Request] = []
    tools = make_tools(lambda request: httpx.Response(404, json={"status": 404}), sent)

    with pytest.raises(ToolError):
        tools.get_plan(code)

    [request] = sent
    raw = request.url.raw_path.decode()
    assert raw.startswith("/api/v1/plans/")
    segment = raw.removeprefix("/api/v1/plans/")
    assert "/" not in segment and "?" not in segment and segment not in ("..", ".")
    assert request.url.query == b""


# --- get_subscriptions: a pending (SCHEDULED) plan change ---

PENDING_JSON = {
    "planChangeId": "00000000-0000-4000-8000-000000000501",
    "toPlanCode": "basic-monthly",
    "toPlanName": "Basic",
    "direction": "DOWNGRADE",
    "effectiveAt": "2026-12-29T10:00:00Z",
}


def subscription_with(pending: object, *, omit: bool = False) -> ReadTools:
    body = dict(SUBSCRIPTION_JSON) if omit else {**SUBSCRIPTION_JSON, "pendingPlanChange": pending}
    return make_tools(lambda request: httpx.Response(200, json=body))


def test_a_pending_plan_change_is_parsed() -> None:
    [subscription] = subscription_with(PENDING_JSON).get_subscriptions(
        {"subscription_id": str(SUBSCRIPTION)}
    )

    pending = subscription.pending_plan_change
    assert pending is not None
    assert pending.plan_change_id == UUID(PENDING_JSON["planChangeId"])
    assert (pending.to_plan_code, pending.to_plan_name, pending.direction) == (
        "basic-monthly",
        "Basic",
        "DOWNGRADE",
    )
    assert pending.effective_at.isoformat() == "2026-12-29T10:00:00+00:00"


@pytest.mark.parametrize("omit", [False, True], ids=["null", "missing"])
def test_no_pending_plan_change_is_none(omit: bool) -> None:
    [subscription] = subscription_with(None, omit=omit).get_subscriptions(
        {"subscription_id": str(SUBSCRIPTION)}
    )

    assert subscription.pending_plan_change is None


@pytest.mark.parametrize(
    "bad",
    [
        {"direction": "UPGRADE"},  # a scheduled change is never an upgrade
        {"toPlanName": ""},
        {"effectiveAt": "2026-12-29T10:00:00"},  # no offset
    ],
    ids=["upgrade", "blank-name", "no-offset"],
)
def test_a_malformed_pending_plan_change_is_a_backend_error(bad: dict[str, str]) -> None:
    tools = subscription_with({**PENDING_JSON, **bad})

    with pytest.raises(ToolError) as caught:
        tools.get_subscriptions({"subscription_id": str(SUBSCRIPTION)})

    assert caught.value.kind == "backend_error"
