"""escalate_to_human: the client's POST and the write tool. The customer and ticket come from the
ticket context; the reason must be one support-core accepts."""

import json
from collections.abc import Callable
from typing import get_args
from uuid import UUID

import httpx
import pytest

from agent_service.agent.llm import LlmFailure
from agent_service.errors import ToolErrorKind
from agent_service.support_core import SupportCoreClient, SupportCoreSettings
from agent_service.tools import HandoffReason, TicketContext, ToolError, WriteTools

SERVICE_KEY = "test-service-key"
CUSTOMER = UUID("00000000-0000-4000-8000-000000000101")
HANDOFF_ID = "00000000-0000-4000-8000-000000000901"
HANDOFFS = "/api/v1/me/handoffs"
CONTEXT = TicketContext(ticket_id="T-DEMO-1", customer_id=CUSTOMER)

Handler = Callable[[httpx.Request], httpx.Response]


def handoff_json(reason: str = "no_policy") -> dict[str, str]:
    return {
        "handoffId": HANDOFF_ID,
        "ticketId": "T-DEMO-1",
        "reason": reason,
        "createdAt": "2026-12-09T10:00:00Z",
    }


def recorded(request: httpx.Request) -> httpx.Response:
    reason = json.loads(request.content)["reason"]
    return httpx.Response(201, json=handoff_json(reason))


def make_client(handler: Handler, sent: list[httpx.Request] | None = None) -> SupportCoreClient:
    def recording(request: httpx.Request) -> httpx.Response:
        if sent is not None:
            sent.append(request)
        return handler(request)

    return SupportCoreClient(
        SupportCoreSettings(base_url="http://support-core", service_key=SERVICE_KEY),
        transport=httpx.MockTransport(recording),
    )


# --- SupportCoreClient.post_json ---


def test_post_json_sends_the_body_with_the_service_key_and_customer() -> None:
    sent: list[httpx.Request] = []
    client = make_client(recorded, sent)

    result = client.post_json(HANDOFFS, CUSTOMER, {"ticketId": "T-DEMO-1", "reason": "no_policy"})

    assert result.body["handoffId"] == HANDOFF_ID
    assert result.replayed is False
    assert sent[0].method == "POST"
    assert sent[0].headers["X-Service-Key"] == SERVICE_KEY
    assert sent[0].headers["X-Customer-Id"] == str(CUSTOMER)
    assert json.loads(sent[0].content) == {"ticketId": "T-DEMO-1", "reason": "no_policy"}


def test_post_json_reports_a_replay_from_the_header() -> None:
    client = make_client(
        lambda _: httpx.Response(201, json=handoff_json(), headers={"Idempotent-Replayed": "true"})
    )

    assert client.post_json(HANDOFFS, CUSTOMER, {}).replayed is True


@pytest.mark.parametrize(
    ("status", "kind"),
    [(404, "not_found"), (409, "conflict"), (422, "invalid_input"), (500, "backend_error")],
)
def test_post_json_maps_error_statuses_to_tool_errors(status: int, kind: str) -> None:
    client = make_client(lambda _: httpx.Response(status, json={"status": status}))

    with pytest.raises(ToolError) as caught:
        client.post_json(HANDOFFS, CUSTOMER, {})

    assert caught.value.kind == kind


def test_post_json_network_failure_is_a_backend_error() -> None:
    def down(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("refused", request=request)

    with pytest.raises(ToolError) as caught:
        make_client(down).post_json(HANDOFFS, CUSTOMER, {})

    assert caught.value.kind == "backend_error"


def test_reads_keep_their_error_mapping() -> None:
    # 409/422 are mapped for writes only; a read's 422 stays a backend_error as before.
    client = make_client(lambda _: httpx.Response(422, json={"status": 422}))

    with pytest.raises(ToolError) as caught:
        client.get_json("/api/v1/kb/search", CUSTOMER)

    assert caught.value.kind == "backend_error"


# --- WriteTools.escalate_to_human ---


def test_escalation_uses_the_ticket_context_for_ticket_and_customer() -> None:
    sent: list[httpx.Request] = []
    tools = WriteTools(make_client(recorded, sent), CONTEXT)

    result = tools.escalate_to_human("no_policy", "Refund asked; no policy covers it.")

    assert result.handoff.handoff_id == UUID(HANDOFF_ID)
    assert result.replayed is False
    assert [r.url.path for r in sent] == [HANDOFFS]
    assert sent[0].headers["X-Customer-Id"] == str(CUSTOMER)
    assert json.loads(sent[0].content) == {
        "ticketId": "T-DEMO-1",
        "reason": "no_policy",
        "summary": "Refund asked; no policy covers it.",
    }


@pytest.mark.parametrize("reason", ["unknown", "made_up", ""])
def test_unknown_reason_is_refused_before_any_request(reason: str) -> None:
    sent: list[httpx.Request] = []
    tools = WriteTools(make_client(recorded, sent), CONTEXT)

    with pytest.raises(ToolError) as caught:
        tools.escalate_to_human(reason, "A summary.")

    assert caught.value.kind == "invalid_input"
    assert sent == []


def test_blank_summary_is_refused_before_any_request() -> None:
    sent: list[httpx.Request] = []
    tools = WriteTools(make_client(recorded, sent), CONTEXT)

    with pytest.raises(ToolError) as caught:
        tools.escalate_to_human("no_policy", "   ")

    assert caught.value.kind == "invalid_input"
    assert sent == []


def test_summary_is_cut_to_1000_characters_counting_emoji_once() -> None:
    sent: list[httpx.Request] = []
    tools = WriteTools(make_client(recorded, sent), CONTEXT)

    tools.escalate_to_human("no_policy", "\U0001f600" * 1500)

    summary = json.loads(sent[0].content)["summary"]
    assert len(summary) == 1000  # code points, the unit support-core counts
    assert summary == "\U0001f600" * 1000


def test_unexpected_response_shape_is_a_backend_error() -> None:
    tools = WriteTools(make_client(lambda _: httpx.Response(201, json=[{"id": 1}])), CONTEXT)

    with pytest.raises(ToolError) as caught:
        tools.escalate_to_human("no_policy", "A summary.")

    assert caught.value.kind == "backend_error"


# --- The reason list, kept in sync with support-core and with what the graph can emit ---

SUPPORT_CORE_REASONS = {  # V10__handoff_approval_reasons.sql CHECK and HandoffReasons.java
    "out_of_scope",
    "unknown_tool",
    "empty_answer",
    "step_limit",
    "llm_unavailable",
    "llm_error",
    "unsupported_claim",
    "unsupported_citation",
    "no_policy",
    "tool_invalid_input",
    "tool_unauthorized",
    "tool_forbidden",
    "tool_not_found",
    "tool_backend_error",
    "tool_conflict",
    "refund_out_of_window",
    "refund_exceeds_charge",
    "not_a_duplicate",
    "plan_not_allowed",
    "multiple_approvals",
    "approval_rejected",
    "approval_expired",
}
GRAPH_FIXED_REASONS = {
    "out_of_scope",
    "unknown_tool",
    "empty_answer",
    "step_limit",
    "unsupported_claim",
    "unsupported_citation",
    "no_policy",
    "refund_out_of_window",  # decide
    "refund_exceeds_charge",
    "not_a_duplicate",
    "plan_not_allowed",
    "multiple_approvals",
    "approval_rejected",  # resume
    "approval_expired",
}


def test_handoff_reasons_match_support_core() -> None:
    assert set(get_args(HandoffReason)) == SUPPORT_CORE_REASONS
    assert "unknown" not in get_args(HandoffReason)


def test_every_reason_the_graph_can_emit_is_a_handoff_reason() -> None:
    emittable = (
        GRAPH_FIXED_REASONS
        | set(get_args(LlmFailure))
        | {f"tool_{kind}" for kind in get_args(ToolErrorKind)}
    )

    assert emittable <= set(get_args(HandoffReason))
    assert "conflict" in get_args(ToolErrorKind)
