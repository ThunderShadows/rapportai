"""The act step: after resume reads APPROVED, carry out the approved write once via support-core.

A 409 or any other failure hands off (fail closed). A replay is success. These tests use the real
act step, not the `acts` fixture.
"""

import json
from typing import Any
from uuid import UUID

import httpx
import pytest
from test_agent_graph import APPROVAL_ID, PRIYA, REFUND, SUBSCRIPTION_ID, TICKET, plan_change
from test_pause_resume import FakeCore, resume, start

from agent_service.agent import graph
from agent_service.agent.checkpoint import Checkpointing, memory_checkpointing
from agent_service.agent.graph import HANDOFF_MESSAGE, AgentResult
from agent_service.agent.llm import RecommendedAction
from agent_service.agent.replies import cents_text

REFUNDS_PATH = "/api/v1/me/refunds"
PLAN_CHANGES_PATH = "/api/v1/me/plan-changes"
WRITE_PATHS = {REFUNDS_PATH, PLAN_CHANGES_PATH}
REFUND_ID = UUID("00000000-0000-4000-8000-000000000b01")
PLAN_CHANGE_ID = UUID("00000000-0000-4000-8000-000000000c01")
CHARGE_ORDER_ID = UUID("00000000-0000-4000-8000-000000000c02")
OTHER = "00000000-0000-4000-8000-00000000dead"
PLAN_NAMES = {  # as support-core's plan table
    "team-monthly": "Team",
    "basic-monthly": "Basic",
    "pro-plus-monthly": "Pro Plus",
    "basic-eur-monthly": "Basic EUR",
    "basic-yearly": "Basic Yearly",
}
# Plans the shared fake does not have: same price as Pro, and cheaper but another currency/interval.
EXTRA_PLANS = {
    code: {
        "code": code,
        "name": PLAN_NAMES[code],
        "priceCents": cents,
        "currency": currency,
        "billingInterval": interval,
    }
    for code, cents, currency, interval in (
        ("pro-plus-monthly", 4900, "USD", "MONTH"),
        ("basic-eur-monthly", 900, "EUR", "MONTH"),
        ("basic-yearly", 900, "USD", "YEAR"),
    )
}
PLANS_PATH = "/api/v1/plans/"
TEAM = plan_change("team-monthly")
BASIC = plan_change("basic-monthly")


class ActCore(FakeCore):
    """FakeCore plus the refund and plan-change endpoints, answering the way support-core does."""

    def __init__(self) -> None:
        super().__init__()
        self.write_status: int | str = 201  # or "unreachable"
        self.replayed = False
        self.crash_once = False  # the write commits, then the process dies before saving
        self.override: dict[str, Any] = {}
        self.omit: set[str] = set()  # fields a response stored by an older support-core lacks
        self.plan_status = "APPLIED"
        self.direction = "UPGRADE"
        self.proration = 2500
        self.plan_read_status = 200  # 404 or 500 to fail GET /api/v1/plans/{code}

    def __call__(self, request: httpx.Request) -> httpx.Response:
        code = request.url.path.removeprefix(PLANS_PATH)
        if request.url.path.startswith(PLANS_PATH) and (
            self.plan_read_status != 200 or code in EXTRA_PLANS
        ):
            self.sent.append(request)
            if self.plan_read_status != 200:
                return httpx.Response(self.plan_read_status, json={"status": self.plan_read_status})
            return httpx.Response(200, json=EXTRA_PLANS[code])
        if request.method != "POST" or request.url.path not in WRITE_PATHS:
            return super().__call__(request)
        self.sent.append(request)
        if self.write_status == "unreachable":
            raise httpx.ConnectError("support-core is down", request=request)
        if self.write_status != 201:
            assert isinstance(self.write_status, int)
            return httpx.Response(self.write_status, json={"status": self.write_status})
        body = json.loads(request.content)
        data = self._refund(body) if request.url.path == REFUNDS_PATH else self._plan_change(body)
        headers = {"Idempotent-Replayed": "true"} if self.replayed else {}
        if self.crash_once:
            self.crash_once = False
            self.replayed = True  # the next identical request is a replay of this one
            raise RuntimeError("the process died after support-core committed the write")
        data = {k: v for k, v in {**data, **self.override}.items() if k not in self.omit}
        return httpx.Response(201, json=data, headers=headers)

    def _refund(self, body: dict[str, Any]) -> dict[str, Any]:
        return {
            "refundId": str(REFUND_ID),
            "ticketId": body["ticketId"],
            "approvalId": body["approvalId"],
            "orderId": body["orderId"],
            "amountCents": body["amountCents"],
            "status": "SUCCEEDED",
            "createdAt": "2026-12-16T10:00:00Z",
        }

    def _plan_change(self, body: dict[str, Any]) -> dict[str, Any]:
        applied = self.plan_status == "APPLIED"
        return {
            "planChangeId": str(PLAN_CHANGE_ID),
            "ticketId": body["ticketId"],
            "approvalId": body.get("approvalId"),  # null on the no-approval path
            "subscriptionId": body["subscriptionId"],
            "fromPlanCode": "pro-monthly",
            "toPlanCode": body["planCode"],
            "toPlanName": PLAN_NAMES[body["planCode"]],
            "direction": self.direction,
            "status": self.plan_status,
            "effectiveAt": "2026-12-16T10:00:00Z" if applied else "2027-01-31T00:00:00Z",
            "prorationCents": self.proration if applied else 0,
            "orderId": str(CHARGE_ORDER_ID) if applied and self.proration > 0 else None,
            "createdAt": "2026-12-16T10:00:00Z",
        }

    def writes(self) -> list[httpx.Request]:
        return [r for r in self.sent if r.method == "POST" and r.url.path in WRITE_PATHS]


def approve_and_resume(
    core: ActCore, action: RecommendedAction = REFUND
) -> tuple[AgentResult, Checkpointing]:
    _, cp, _ = start(core, [action])
    core.status = "APPROVED"
    return resume(core, cp), cp


def acted(core: ActCore, cp: Checkpointing) -> Any:
    state = graph._graph_for(TICKET.ticket_id, core.client(), cp).get_state(
        graph._config(TICKET.ticket_id)
    )
    return state.values.get("acted")


# --- 1. refund ---


def test_approved_refund_posts_exactly_the_approved_params_once() -> None:
    core = ActCore()

    result, cp = approve_and_resume(core)

    [write] = core.writes()
    assert write.url.path == REFUNDS_PATH
    assert core.created is not None
    assert json.loads(write.content) == {
        **core.created["params"],
        "ticketId": TICKET.ticket_id,
        "approvalId": str(APPROVAL_ID),
    }
    assert write.headers["X-Customer-Id"] == str(PRIYA)  # from the paused ticket's state
    assert result.outcome == "approved"
    assert f"act:issue_refund({REFUND_ID})" in result.trace
    assert result.answer == "Your refund of 49.00 USD has been issued."
    assert core.handoff_reasons() == []
    assert acted(core, cp) is True


# --- 2. plan change ---


@pytest.mark.parametrize(
    ("action", "status", "direction", "proration", "entry", "answer"),
    [
        (
            TEAM,
            "APPLIED",
            "UPGRADE",
            2500,
            f"act:change_plan:applied({PLAN_CHANGE_ID})",
            "Your plan is now Team. We charged 25.00 USD for the rest of this billing period.",
        ),
        (
            TEAM,
            "APPLIED",
            "UPGRADE",
            0,
            f"act:change_plan:applied({PLAN_CHANGE_ID})",
            "Your plan is now Team.",
        ),
    ],
)
def test_approved_plan_change_posts_once_and_replies_from_the_response(
    action: RecommendedAction,
    status: str,
    direction: str,
    proration: int,
    entry: str,
    answer: str,
) -> None:
    core = ActCore()
    core.plan_status, core.direction, core.proration = status, direction, proration

    result, _ = approve_and_resume(core, action)

    [write] = core.writes()
    assert write.url.path == PLAN_CHANGES_PATH
    assert json.loads(write.content) == {
        "subscriptionId": SUBSCRIPTION_ID,
        "planCode": action.plan_code,
        "ticketId": TICKET.ticket_id,
        "approvalId": str(APPROVAL_ID),
    }
    assert result.outcome == "approved"
    assert entry in result.trace
    assert result.answer == answer


# --- 3. replay is success ---


@pytest.mark.parametrize(
    ("action", "entry"),
    [
        (REFUND, f"act:issue_refund({REFUND_ID}):replayed"),
        (TEAM, f"act:change_plan:applied({PLAN_CHANGE_ID}):replayed"),
    ],
)
def test_replayed_write_is_traced_and_counts_as_success(
    action: RecommendedAction, entry: str
) -> None:
    core = ActCore()
    core.replayed = True

    result, _ = approve_and_resume(core, action)

    assert result.outcome == "approved"
    assert entry in result.trace
    assert result.handoff_reason is None
    assert core.handoff_reasons() == []


def test_replay_of_a_response_without_a_plan_name_names_the_plan_by_its_code() -> None:
    # A response stored before support-core returned toPlanName is replayed byte for byte.
    core = ActCore()
    core.replayed = True
    core.omit = {"toPlanName"}

    result, _ = approve_and_resume(core, TEAM)

    assert result.outcome == "approved"
    assert f"act:change_plan:applied({PLAN_CHANGE_ID}):replayed" in result.trace
    assert result.answer == (
        "Your plan is now team-monthly. We charged 25.00 USD for the rest of this billing period."
    )


def test_blank_plan_name_hands_off_as_backend_error() -> None:
    core = ActCore()
    core.override = {"toPlanName": ""}

    result, _ = approve_and_resume(core, TEAM)

    assert result.outcome == "handoff"
    assert result.handoff_reason == "tool_backend_error"
    assert "act:failed(backend_error)" in result.trace


# --- 4. 409 hands off ---


@pytest.mark.parametrize("action", [REFUND, TEAM])
def test_conflict_from_the_write_hands_off(action: RecommendedAction) -> None:
    core = ActCore()
    core.write_status = 409

    result, cp = approve_and_resume(core, action)

    assert result.outcome == "handoff"
    assert result.handoff_reason == "tool_conflict"
    assert "act:failed(conflict)" in result.trace
    assert result.answer == HANDOFF_MESSAGE
    assert core.handoff_reasons() == ["tool_conflict"]
    assert len(core.writes()) == 1
    assert acted(core, cp) is None


# --- 5. other errors hand off with their kind ---


@pytest.mark.parametrize(
    ("status", "reason"),
    [
        (404, "tool_not_found"),
        (422, "tool_invalid_input"),
        (500, "tool_backend_error"),
        ("unreachable", "tool_backend_error"),
    ],
)
@pytest.mark.parametrize("action", [REFUND, TEAM])
def test_other_write_failures_hand_off_with_their_kind(
    action: RecommendedAction, status: int | str, reason: str
) -> None:
    core = ActCore()
    core.write_status = status

    result, cp = approve_and_resume(core, action)

    assert result.outcome == "handoff"
    assert result.handoff_reason == reason
    assert core.handoff_reasons() == [reason]
    assert acted(core, cp) is None


# --- 6. a response that is not what was asked for hands off ---


@pytest.mark.parametrize(
    ("action", "override"),
    [
        (REFUND, {"approvalId": OTHER}),
        (REFUND, {"ticketId": "T-OTHER"}),
        (REFUND, {"orderId": OTHER}),
        (REFUND, {"amountCents": 100}),
        (REFUND, {"status": "PENDING"}),
        (TEAM, {"approvalId": OTHER}),
        (TEAM, {"ticketId": "T-OTHER"}),
        (TEAM, {"subscriptionId": OTHER}),
        (TEAM, {"toPlanCode": "basic-monthly"}),
        (TEAM, {"status": "CANCELLED"}),
        (TEAM, {"direction": "SIDEWAYS"}),
    ],
)
def test_unexpected_write_response_hands_off_as_backend_error(
    action: RecommendedAction, override: dict[str, Any]
) -> None:
    core = ActCore()
    core.override = override

    result, cp = approve_and_resume(core, action)

    assert result.outcome == "handoff"
    assert result.handoff_reason == "tool_backend_error"
    assert "act:failed(backend_error)" in result.trace
    assert acted(core, cp) is None


# --- 7. a handed-off ticket is not acted on again ---


def test_resume_after_an_act_handoff_returns_the_stored_result() -> None:
    core = ActCore()
    core.write_status = 409
    first, cp = approve_and_resume(core)
    before = len(core.sent)

    again = resume(core, cp)

    assert again.outcome == "handoff"
    assert again.trace == first.trace
    assert core.sent[before:] == []


# --- 8. crash inside act: resume sends the same write again and gets a replay ---


def test_crash_inside_act_resumes_with_the_identical_write_as_a_replay() -> None:
    core = ActCore()
    core.crash_once = True
    _, cp, _ = start(core, [REFUND])
    core.status = "APPROVED"
    with pytest.raises(RuntimeError):
        resume(core, cp)
    snapshot = graph._graph_for(TICKET.ticket_id, core.client(), cp).get_state(
        graph._config(TICKET.ticket_id)
    )
    assert snapshot.next == ("act",)

    result = resume(core, cp)

    first, second = core.writes()
    assert second.content == first.content
    assert result.outcome == "approved"
    assert f"act:issue_refund({REFUND_ID}):replayed" in result.trace


# --- 9. no decision to act on, no write ---


@pytest.mark.parametrize("status", ["REJECTED", "EXPIRED", "PENDING"])
@pytest.mark.parametrize("action", [REFUND, TEAM])
def test_no_write_unless_approved(action: RecommendedAction, status: str) -> None:
    core = ActCore()
    _, cp, _ = start(core, [action])
    core.status = status

    result = resume(core, cp)

    assert core.writes() == []
    assert result.outcome != "approved"


# --- 10. money is formatted from integer cents ---


@pytest.mark.parametrize(
    ("cents", "text"),
    [(4900, "49.00"), (5, "0.05"), (100000, "1000.00"), (0, "0.00"), (2500, "25.00")],
)
def test_cents_are_formatted_with_integer_maths(cents: int, text: str) -> None:
    assert cents_text(cents) == text


# --- automatic: a downgrade or same-price change needs no approval (6b) ---

PRO_PLUS = plan_change("pro-plus-monthly")


def run_automatic(
    core: ActCore, actions: list[RecommendedAction] | None = None
) -> tuple[AgentResult, Checkpointing]:
    result, cp, _ = start(core, actions or [BASIC])
    return result, cp


def approval_posts(core: ActCore) -> list[httpx.Request]:
    return [r for r in core.sent if r.method == "POST" and r.url.path == "/api/v1/me/approvals"]


@pytest.mark.parametrize(
    ("action", "direction", "answer"),
    [
        (BASIC, "DOWNGRADE", "Your plan will change to Basic on 31 Jan 2027."),
        (PRO_PLUS, "SAME_PRICE", "Your plan will change to Pro Plus on 31 Jan 2027."),
    ],
)
def test_a_downgrade_or_same_price_change_is_carried_out_without_an_approval(
    action: RecommendedAction, direction: str, answer: str
) -> None:
    core = ActCore()
    core.plan_status, core.direction, core.proration = "SCHEDULED", direction, 0

    result, cp = run_automatic(core, [action])

    assert approval_posts(core) == []
    [write] = core.writes()
    assert write.url.path == PLAN_CHANGES_PATH
    assert json.loads(write.content) == {  # no approvalId key at all
        "ticketId": TICKET.ticket_id,
        "subscriptionId": SUBSCRIPTION_ID,
        "planCode": action.plan_code,
    }
    assert write.headers["X-Customer-Id"] == str(PRIYA)
    assert result.outcome == "acted"
    assert result.approval_id is None
    assert "decide:automatic(change_plan)" in result.trace
    assert f"act:change_plan:scheduled({PLAN_CHANGE_ID})" in result.trace
    assert result.answer == answer
    assert core.handoff_reasons() == []
    assert acted(core, cp) is True


def test_an_upgrade_still_waits_for_an_approval() -> None:
    core = ActCore()

    result, _ = run_automatic(core, [TEAM])

    assert result.outcome == "awaiting_approval"
    assert "decide:approval_needed(change_plan)" in result.trace
    assert len(approval_posts(core)) == 1
    assert core.writes() == []


@pytest.mark.parametrize("code", ["basic-eur-monthly", "basic-yearly"])
def test_a_plan_with_another_currency_or_interval_is_handed_off(code: str) -> None:
    core = ActCore()

    result, _ = run_automatic(core, [plan_change(code)])

    assert result.handoff_reason == "plan_not_allowed"
    assert core.writes() == []
    assert approval_posts(core) == []


@pytest.mark.parametrize(
    ("status", "reason"), [(404, "tool_not_found"), (500, "tool_backend_error")]
)
def test_a_failed_plan_read_hands_off_before_any_write(status: int, reason: str) -> None:
    core = ActCore()
    core.plan_read_status = status

    result, _ = run_automatic(core)

    assert result.handoff_reason == reason
    assert core.handoff_reasons() == [reason]
    assert core.writes() == []
    assert approval_posts(core) == []


def test_a_conflict_on_the_automatic_write_hands_off() -> None:
    core = ActCore()
    core.write_status = 409

    result, cp = run_automatic(core)

    assert result.outcome == "handoff"
    assert result.handoff_reason == "tool_conflict"
    assert "act:failed(conflict)" in result.trace
    assert result.answer == HANDOFF_MESSAGE
    assert core.handoff_reasons() == ["tool_conflict"]
    assert len(core.writes()) == 1
    assert acted(core, cp) is None


def test_a_replayed_automatic_write_counts_as_success() -> None:
    core = ActCore()
    core.plan_status, core.direction, core.proration = "SCHEDULED", "DOWNGRADE", 0
    core.replayed = True

    result, _ = run_automatic(core)

    assert result.outcome == "acted"
    assert f"act:change_plan:scheduled({PLAN_CHANGE_ID}):replayed" in result.trace
    assert core.handoff_reasons() == []


def test_a_crash_inside_the_automatic_act_resumes_with_the_identical_write() -> None:
    core = ActCore()
    core.plan_status, core.direction, core.proration = "SCHEDULED", "DOWNGRADE", 0
    core.crash_once = True
    cp = memory_checkpointing()
    with pytest.raises(RuntimeError):
        start(core, [BASIC], checkpointing=cp)
    snapshot = graph._graph_for(TICKET.ticket_id, core.client(), cp).get_state(
        graph._config(TICKET.ticket_id)
    )
    assert snapshot.next == ("act",)

    result = resume(core, cp)

    first, second = core.writes()
    assert second.content == first.content
    assert result.outcome == "acted"
    assert f"act:change_plan:scheduled({PLAN_CHANGE_ID}):replayed" in result.trace
    assert approval_posts(core) == []


def test_an_automatic_change_and_another_passing_action_are_handed_off() -> None:
    core = ActCore()

    result, _ = run_automatic(core, [BASIC, REFUND])

    assert result.handoff_reason == "multiple_approvals"
    assert core.writes() == []
    assert approval_posts(core) == []


def test_an_automatic_write_answered_with_an_approval_id_is_a_backend_error() -> None:
    core = ActCore()
    core.plan_status, core.direction, core.proration = "SCHEDULED", "DOWNGRADE", 0
    core.override = {"approvalId": OTHER}

    result, cp = run_automatic(core)

    assert result.handoff_reason == "tool_backend_error"
    assert "act:failed(backend_error)" in result.trace
    assert acted(core, cp) is None
