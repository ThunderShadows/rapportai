"""Pause for a person's approval, then resume. The decision is only ever read from support-core."""

import inspect
import json
import threading
from collections.abc import Callable, Sequence
from typing import Any
from uuid import UUID

import httpx
import pytest
from langgraph.types import Command
from test_agent_graph import (
    ANSWER,
    APPROVAL_ID,
    APPROVALS_PATH,
    CLEAN_DRAFT,
    DUPLICATE_ORDER,
    DUPLICATE_POLICY,
    HANDOFFS_PATH,
    JUST_AFTER_CHARGE,
    KB_PATH,
    PRIYA,
    REFUND,
    SUBSCRIPTION_ID,
    TICKET,
    FakeLlm,
    NoSleep,
    account,
    approval_json,
    plan_change,
)

from agent_service.agent import graph
from agent_service.agent.checkpoint import Checkpointing, memory_checkpointing
from agent_service.agent.graph import (
    HANDOFF_MESSAGE,
    AgentResult,
    Ticket,
    resume_ticket,
    run_ticket,
)
from agent_service.agent.llm import DraftResponse, RecommendedAction
from agent_service.support_core import SupportCoreClient, SupportCoreSettings

APPROVAL_PATH = f"{APPROVALS_PATH}/{APPROVAL_ID}"


class FakeCore:
    """support-core: T-DEMO-1's account plus the approvals API.

    POST returns the approval as created (PENDING). GET returns `status`, which a test changes the
    way a person's decision would.
    """

    def __init__(self, ticket_id: str = TICKET.ticket_id) -> None:
        self.status = "PENDING"
        self.ticket_id = ticket_id  # the ticket support-core says the approval belongs to
        self.post_status = 201
        self.sent: list[httpx.Request] = []
        self.created: dict[str, Any] | None = None
        self.get_body: dict[str, Any] | None = None  # a literal GET response, when a test needs one
        self.on_get: Callable[[], None] = lambda: None

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.sent.append(request)
        if request.method == "POST" and request.url.path == APPROVALS_PATH:
            if self.post_status != 201:
                return httpx.Response(self.post_status)
            self.created = json.loads(request.content)
            return httpx.Response(201, json=approval_json(self.created, "PENDING", self.ticket_id))
        if request.method == "GET" and request.url.path == APPROVAL_PATH:
            self.on_get()
            assert self.created is not None
            body = self.get_body or approval_json(self.created, self.status, self.ticket_id)
            return httpx.Response(200, json=body)
        return account(request)

    def client(self) -> SupportCoreClient:
        return SupportCoreClient(
            SupportCoreSettings(base_url="http://support-core", service_key="test-service-key"),
            transport=httpx.MockTransport(self),
        )

    def approval_requests(self) -> list[httpx.Request]:
        return [r for r in self.sent if r.method == "POST" and r.url.path == APPROVALS_PATH]

    def handoff_reasons(self) -> list[str]:
        return [
            json.loads(r.content)["reason"]
            for r in self.sent
            if r.method == "POST" and r.url.path == HANDOFFS_PATH
        ]


def start(
    core: FakeCore,
    actions: Sequence[RecommendedAction] = (REFUND,),
    checkpointing: Checkpointing | None = None,
    ticket: Ticket = TICKET,
    drafts: Sequence[DraftResponse | Exception] | None = None,
) -> tuple[AgentResult, Checkpointing, FakeLlm]:
    """Run the ticket until it pauses (or ends) with a model that recommends `actions`."""
    cp = checkpointing or memory_checkpointing()
    draft = CLEAN_DRAFT.model_copy(update={"recommended_actions": list(actions)})
    llm = FakeLlm(turns=[ANSWER], drafts=drafts or [draft])
    result = run_ticket(
        ticket,
        llm,
        core.client(),
        NoSleep().policy(),
        now=lambda: JUST_AFTER_CHARGE,
        checkpointing=cp,
    )
    return result, cp, llm


def resume(core: FakeCore, cp: Checkpointing, ticket_id: str = TICKET.ticket_id) -> AgentResult:
    return resume_ticket(ticket_id, core.client(), checkpointing=cp)


# --- pause: request one approval, then stop before anything is written ---


def test_approval_needed_requests_one_approval_and_pauses(acts: list[UUID]) -> None:
    core = FakeCore()

    result, _, _ = start(core)

    assert result.outcome == "awaiting_approval"
    assert result.approval_id == APPROVAL_ID
    assert result.handoff_reason is None
    assert result.draft is not None  # the findings stay available to the approver
    [request] = core.approval_requests()
    assert request.headers["X-Customer-Id"] == str(PRIYA)
    assert json.loads(request.content) == {
        "ticketId": TICKET.ticket_id,
        "action": "issue_refund",
        "targetId": DUPLICATE_ORDER,
        "params": {"orderId": DUPLICATE_ORDER, "amountCents": 4900},
        "reason": "duplicate charge",
        "policy": DUPLICATE_POLICY,
    }
    assert result.trace[-1] == f"approval:requested({APPROVAL_ID})"
    assert core.handoff_reasons() == []
    assert acts == []


def test_plan_change_approval_carries_the_subscription_and_plan(acts: list[UUID]) -> None:
    core = FakeCore()

    result, _, _ = start(core, [plan_change("team-monthly")])

    assert result.outcome == "awaiting_approval"
    [request] = core.approval_requests()
    assert json.loads(request.content) == {
        "ticketId": TICKET.ticket_id,
        "action": "change_plan",
        "targetId": SUBSCRIPTION_ID,
        "params": {"subscriptionId": SUBSCRIPTION_ID, "planCode": "team-monthly"},
        "reason": "asked to upgrade",
        "policy": "plan-change-policy",
    }


def test_no_write_before_approval_even_if_support_core_already_says_approved(
    acts: list[UUID],
) -> None:
    # An approval can read APPROVED at once (for example a replayed one). The first run must
    # still stop: only resume_ticket, called after a person decides, may go on to act.
    core = FakeCore()
    core.status = "APPROVED"

    result, _, _ = start(core)

    assert result.outcome == "awaiting_approval"
    assert acts == []
    assert [r.url.path for r in core.sent if r.method == "POST"] == [APPROVALS_PATH]
    assert APPROVAL_PATH not in [r.url.path for r in core.sent]  # the decision was not read yet


@pytest.mark.parametrize(
    ("status", "reason"),
    [(409, "tool_conflict"), (422, "tool_invalid_input"), (500, "tool_backend_error")],
)
def test_failed_approval_request_is_handed_off_without_pausing(
    status: int, reason: str, acts: list[UUID]
) -> None:
    core = FakeCore()
    core.post_status = status

    result, cp, _ = start(core)

    assert result.outcome == "handoff"
    assert result.handoff_reason == reason
    assert result.approval_id is None
    assert core.handoff_reasons() == [reason]
    assert resume(core, cp).outcome == "handoff"  # nothing is paused, so nothing resumes
    assert acts == []


# --- one approval per ticket: two passing actions are handed off, nothing is requested ---


def test_two_actions_that_both_pass_are_handed_off_as_multiple_approvals(
    acts: list[UUID],
) -> None:
    core = FakeCore()

    result, _, _ = start(core, [REFUND, plan_change("team-monthly")])

    assert result.outcome == "handoff"
    assert result.handoff_reason == "multiple_approvals"
    assert "decide:multiple_approvals" in result.trace
    assert core.approval_requests() == []
    assert core.handoff_reasons() == ["multiple_approvals"]


@pytest.mark.parametrize("failing_first", [True, False])
def test_one_passing_and_one_failing_action_hand_off_with_the_failed_rule(
    failing_first: bool, acts: list[UUID]
) -> None:
    failing = REFUND.model_copy(update={"amount_cents": 9800})
    passing = plan_change("team-monthly")
    core = FakeCore()

    result, _, _ = start(core, [failing, passing] if failing_first else [passing, failing])

    assert result.handoff_reason == "refund_exceeds_charge"
    assert core.approval_requests() == []
    assert core.handoff_reasons() == ["refund_exceeds_charge"]


# --- running the ticket again: the thread id is the ticket id ---


def test_running_a_paused_ticket_again_returns_the_same_approval(acts: list[UUID]) -> None:
    core = FakeCore()
    first, cp, _ = start(core)
    before = len(core.sent)

    again, _, llm = start(core, checkpointing=cp)

    assert again.outcome == "awaiting_approval"
    assert again.approval_id == first.approval_id
    assert core.sent[before:] == []  # no new approval, no reads, no handoff
    assert llm.triage_prompts == []  # the model is not run again


def test_running_a_finished_ticket_again_returns_the_stored_result() -> None:
    core = FakeCore()
    first, cp, _ = start(core, CLEAN_DRAFT.recommended_actions)
    before = len(core.sent)

    again, _, llm = start(core, CLEAN_DRAFT.recommended_actions, checkpointing=cp)

    assert first.outcome == again.outcome == "answered"
    assert again.trace == first.trace
    assert core.sent[before:] == []
    assert llm.triage_prompts == []


def test_a_run_that_crashed_continues_from_its_last_step() -> None:
    core = FakeCore()
    cp = memory_checkpointing()

    def kb_crashes(request: httpx.Request) -> httpx.Response:
        if request.url.path == KB_PATH:
            raise RuntimeError("process died mid-ticket")
        return core(request)

    crashing = SupportCoreClient(
        SupportCoreSettings(base_url="http://support-core", service_key="test-service-key"),
        transport=httpx.MockTransport(kb_crashes),
    )
    with pytest.raises(RuntimeError):
        run_ticket(TICKET, FakeLlm(turns=[ANSWER]), crashing, NoSleep().policy(), checkpointing=cp)

    result, _, llm = start(core, CLEAN_DRAFT.recommended_actions, checkpointing=cp)

    assert result.outcome == "answered"
    assert llm.triage_prompts == []  # triage finished before the crash; it is not run again
    assert result.trace.count("intake") == 1


# --- resume: read the decision from support-core, act at most once ---


def test_approved_resume_acts_once_without_requesting_another_approval(acts: list[UUID]) -> None:
    core = FakeCore()
    _, cp, _ = start(core)
    core.status = "APPROVED"
    before = len(core.sent)

    result = resume(core, cp)

    assert result.outcome == "approved"
    assert result.approval_id == APPROVAL_ID
    assert acts == [APPROVAL_ID]
    during = core.sent[before:]
    assert {(r.method, r.url.path) for r in during} == {("GET", APPROVAL_PATH)}
    # The customer comes from the paused ticket's state; resume_ticket was given only the id.
    assert {r.headers["X-Customer-Id"] for r in during} == {str(PRIYA)}


@pytest.mark.parametrize("status", ["APPROVED", "REJECTED", "EXPIRED", "PENDING"])
def test_resume_never_requests_another_approval(status: str, acts: list[UUID]) -> None:
    core = FakeCore()
    _, cp, _ = start(core)
    core.status = status

    resume(core, cp)

    assert len(core.approval_requests()) == 1  # the one made before the pause


def test_resuming_again_after_act_returns_the_stored_result(acts: list[UUID]) -> None:
    core = FakeCore()
    _, cp, _ = start(core)
    core.status = "APPROVED"
    first = resume(core, cp)
    before = len(core.sent)

    second = resume(core, cp)

    assert acts == [APPROVAL_ID]
    assert second.outcome == "approved"
    assert second.trace == first.trace
    assert core.sent[before:] == []  # answered from the checkpoint


def test_two_resumes_at_the_same_time_act_once(acts: list[UUID]) -> None:
    core = FakeCore()
    _, cp, _ = start(core)
    core.status = "APPROVED"
    reading = threading.Event()
    release = threading.Event()

    def hold_the_first_read() -> None:
        if not reading.is_set():
            reading.set()
            release.wait(5)

    core.on_get = hold_the_first_read
    results: dict[str, AgentResult] = {}
    first = threading.Thread(target=lambda: results.update(first=resume(core, cp)))
    first.start()
    assert reading.wait(5)

    results["second"] = resume(core, cp)  # while the first holds the ticket
    release.set()
    first.join(5)

    second = results["second"]
    assert second.outcome == "already_resuming"  # found the ticket busy, returned at once
    assert second.approval_id == APPROVAL_ID
    assert second.handoff_reason is None
    assert results["first"].outcome == "approved"
    assert acts == [APPROVAL_ID]


@pytest.mark.parametrize(
    ("status", "reason"), [("REJECTED", "approval_rejected"), ("EXPIRED", "approval_expired")]
)
def test_rejected_or_expired_approval_is_handed_off(
    status: str, reason: str, acts: list[UUID]
) -> None:
    core = FakeCore()
    _, cp, _ = start(core)
    core.status = status

    result = resume(core, cp)

    assert result.outcome == "handoff"
    assert result.handoff_reason == reason
    assert result.answer == HANDOFF_MESSAGE
    assert result.draft is None
    assert core.handoff_reasons() == [reason]
    assert acts == []


def test_pending_approval_past_its_expiry_is_handed_off_as_expired(acts: list[UUID]) -> None:
    # support-core's GET reports EXPIRED for a PENDING row past expires_at without changing the
    # row, so it was never decided: no decider. The agent trusts that status and never compares
    # expires_at with its own clock.
    core = FakeCore()
    _, cp, _ = start(core)
    core.get_body = {
        "approvalId": str(APPROVAL_ID),
        "ticketId": TICKET.ticket_id,
        "action": "issue_refund",
        "targetId": DUPLICATE_ORDER,
        "params": {"orderId": DUPLICATE_ORDER, "amountCents": 4900},
        "status": "EXPIRED",
        "reason": "duplicate charge",
        "policy": DUPLICATE_POLICY,
        "decidedBy": None,
        "decidedAt": None,
        "decisionNote": None,
        "expiresAt": "2026-12-03T09:00:00Z",
        "createdAt": "2026-11-30T09:00:00Z",
    }

    result = resume(core, cp)

    assert result.handoff_reason == "approval_expired"
    assert acts == []


def test_still_pending_stays_paused_with_the_same_approval(acts: list[UUID]) -> None:
    core = FakeCore()
    _, cp, _ = start(core)
    config = graph._config(TICKET.ticket_id)
    checkpoints = len(list(cp.saver.list(config)))

    result = resume(core, cp)

    assert result.outcome == "awaiting_approval"
    assert result.approval_id == APPROVAL_ID
    assert len(core.approval_requests()) == 1
    assert len(list(cp.saver.list(config))) == checkpoints  # the run was not resumed
    assert acts == []
    core.status = "APPROVED"  # a person decides later; the same pause resumes
    assert resume(core, cp).outcome == "approved"
    assert acts == [APPROVAL_ID]


def test_resume_takes_only_the_ticket_id() -> None:
    assert list(inspect.signature(resume_ticket).parameters) == [
        "ticket_id",
        "client",
        "checkpointing",
    ]
    with pytest.raises(TypeError):
        resume_ticket(  # type: ignore[call-arg]
            TICKET.ticket_id,
            FakeCore().client(),
            checkpointing=memory_checkpointing(),
            decision="APPROVED",
        )


def test_a_decision_sent_as_the_resume_value_is_ignored(acts: list[UUID]) -> None:
    core = FakeCore()
    _, cp, _ = start(core)
    core.status = "REJECTED"
    config = graph._config(TICKET.ticket_id)

    paused = graph._graph_for(TICKET.ticket_id, core.client(), cp)
    paused.invoke(Command(resume={"status": "APPROVED"}), config)

    assert paused.get_state(config).values["handoff_reason"] == "approval_rejected"
    assert acts == []


def test_approval_of_another_ticket_is_refused(acts: list[UUID]) -> None:
    core = FakeCore()
    _, cp, _ = start(core)
    core.status = "APPROVED"
    core.ticket_id = "T-OTHER"  # support-core answers with someone else's approval

    result = resume(core, cp)

    assert result.handoff_reason == "tool_not_found"
    assert acts == []


def test_resuming_an_unknown_ticket_raises() -> None:
    with pytest.raises(LookupError):
        resume(FakeCore(), memory_checkpointing(), ticket_id="T-NEVER-RUN")


def test_blank_action_reason_falls_back_to_the_findings(acts: list[UUID]) -> None:
    # support-core refuses a blank reason (422); the approver sees the findings instead.
    core = FakeCore()

    start(core, [REFUND.model_copy(update={"reason": "  "})])

    [request] = core.approval_requests()
    assert json.loads(request.content)["reason"] == CLEAN_DRAFT.findings


def test_a_resume_that_died_inside_act_runs_act_again(monkeypatch: pytest.MonkeyPatch) -> None:
    # The checkpoint only records act once it finished. If the process dies inside act, the next
    # resume runs it again, so the write itself must be idempotent (its key is ticket + action +
    # target, and a repeat is a replay). This is the one case that relies on that key.
    attempts: list[UUID] = []

    def dies_once(writes: object, action: RecommendedAction, approval_id: UUID) -> graph.Acted:
        attempts.append(approval_id)
        if len(attempts) == 1:
            raise RuntimeError("process died inside act")
        return graph.Acted(entry="act:done", answer="acted")

    monkeypatch.setattr(graph, "_act", dies_once)
    core = FakeCore()
    _, cp, _ = start(core)
    core.status = "APPROVED"
    with pytest.raises(RuntimeError):
        resume(core, cp)

    result = resume(core, cp)

    assert result.outcome == "approved"
    assert attempts == [APPROVAL_ID, APPROVAL_ID]
    assert result.trace.count("approval:approved") == 1  # the decision was read once
    assert len(core.approval_requests()) == 1
