"""Agent v1 graph, offline: a fake model and a fake support-core."""

import json
from collections.abc import Callable, Sequence
from uuid import UUID

import httpx
import pytest
from langchain_core.messages import BaseMessage

from agent_service.agent.claims import find_unsupported_claims
from agent_service.agent.graph import (
    HANDOFF_MESSAGE,
    MAX_INVESTIGATE_STEPS,
    TOOL_SPECS,
    TRIAGE_MISSING_SUMMARY,
    Ticket,
    _record_handoff,
    run_ticket,
)
from agent_service.agent.llm import (
    DraftResponse,
    ModelTurn,
    RecommendedAction,
    RetryPolicy,
    ToolCallRequest,
    TriageResult,
)
from agent_service.support_core import SupportCoreClient, SupportCoreSettings
from agent_service.tools import TicketContext, WriteTools

PRIYA = UUID("00000000-0000-4000-8000-000000000101")
TICKET = Ticket(
    ticket_id="T-DEMO-1",
    customer_id=PRIYA,
    text="I was charged twice for my Pro plan this month. Please fix it.",
)
ORDERS_JSON = [
    {
        "id": "00000000-0000-4000-8000-000000000402",
        "subscriptionId": "00000000-0000-4000-8000-000000000301",
        "amountCents": 4900,
        "currency": "USD",
        "status": "PAID",
        "createdAt": "2026-11-29T10:03:00Z",
    }
]
BILLING = TriageResult(category="billing", summary="Possible duplicate charge")
DUPLICATE_ORDER = "00000000-0000-4000-8000-000000000402"
DUPLICATE_POLICY = "duplicate-charge-policy"
# Recommends only a note, which needs no policy, so the general flow tests need no search_kb call.
CLEAN_DRAFT = DraftResponse(
    findings="Two PAID $49.00 orders three minutes apart on the same Pro renewal.",
    recommended_actions=[
        RecommendedAction(action="add_note", reason="possible duplicate charge"),
    ],
    customer_reply="Thanks for flagging this. Our team will review the duplicate charge "
    "and follow up with you.",
)
REFUND = RecommendedAction(
    action="issue_refund",
    amount_cents=4900,
    order_id=DUPLICATE_ORDER,
    reason="duplicate charge",
    policy=DUPLICATE_POLICY,
    needs_approval=False,  # the model's opinion; code must override it
)
# Cites the policy only on the action; code adds it to cited_policies.
REFUND_DRAFT = CLEAN_DRAFT.model_copy(update={"recommended_actions": [REFUND]})
KB_JSON = [
    {
        "slug": DUPLICATE_POLICY,
        "title": "Duplicate charges",
        "body": "Example policy for a demo SaaS. ...",
        "score": 0.49,
    }
]
T_DEMO_1_DRAFT = CLEAN_DRAFT.model_copy(
    update={
        "customer_reply": "I am submitting a request for approval to issue a $49.00 refund "
        "for the duplicate charge."
    }
)


class ProviderError(Exception):
    def __init__(self, code: int) -> None:
        super().__init__(f"provider returned {code}")
        self.code = code


class FakeLlm:
    """Scripted model. The last scripted turn repeats, so a looping model can be simulated."""

    def __init__(
        self,
        turns: Sequence[ModelTurn | Exception] = (),
        triage: Sequence[TriageResult | Exception] = (BILLING,),
        drafts: Sequence[DraftResponse | Exception] = (CLEAN_DRAFT,),
    ) -> None:
        self._triage = list(triage)
        self._turns = list(turns)
        self._drafts = list(drafts)
        self.triage_prompts: list[str] = []
        self.turn_inputs: list[list[BaseMessage]] = []
        self.draft_inputs: list[list[BaseMessage]] = []

    def draft(self, messages: Sequence[BaseMessage]) -> DraftResponse:
        self.draft_inputs.append(list(messages))
        result = self._drafts.pop(0) if len(self._drafts) > 1 else self._drafts[0]
        if isinstance(result, Exception):
            raise result
        return result

    def triage(self, ticket_prompt: str) -> TriageResult:
        self.triage_prompts.append(ticket_prompt)
        result = self._triage.pop(0) if len(self._triage) > 1 else self._triage[0]
        if isinstance(result, Exception):
            raise result
        return result

    def investigate_turn(self, messages: Sequence[BaseMessage]) -> ModelTurn:
        self.turn_inputs.append(list(messages))
        turn = self._turns.pop(0) if len(self._turns) > 1 else self._turns[0]
        if isinstance(turn, Exception):
            raise turn
        return turn


def call(name: str, **args: object) -> ModelTurn:
    return ModelTurn(tool_calls=[ToolCallRequest(id=f"call-{name}", name=name, args=dict(args))])


ANSWER = ModelTurn(
    text="You were charged $49.00 twice on the same renewal; a refund needs approval."
)


def client(
    handler: Callable[[httpx.Request], httpx.Response], sent: list[httpx.Request]
) -> SupportCoreClient:
    def recording(request: httpx.Request) -> httpx.Response:
        sent.append(request)
        return handler(request)

    return SupportCoreClient(
        SupportCoreSettings(base_url="http://support-core", service_key="test-service-key"),
        transport=httpx.MockTransport(recording),
    )


KB_PATH = "/api/v1/kb/search"
HANDOFFS_PATH = "/api/v1/me/handoffs"
HANDOFF_ID = UUID("00000000-0000-4000-8000-000000000901")


def handoff_recorded(request: httpx.Request, replayed: bool = False) -> httpx.Response:
    reason = json.loads(request.content)["reason"]
    body = {
        "handoffId": str(HANDOFF_ID),
        "ticketId": TICKET.ticket_id,
        "reason": reason,
        "createdAt": "2026-12-09T10:00:00Z",
    }
    headers = {"Idempotent-Replayed": "true"} if replayed else {}
    return httpx.Response(201, json=body, headers=headers)


def ok(request: httpx.Request) -> httpx.Response:
    if request.method == "POST" and request.url.path == HANDOFFS_PATH:
        return handoff_recorded(request)
    if request.url.path == KB_PATH:
        return httpx.Response(200, json=KB_JSON)
    return httpx.Response(200, json=ORDERS_JSON)


SEARCH = call("search_kb", query="duplicate charge refund")


class NoSleep:
    def __init__(self) -> None:
        self.sleeps: list[float] = []

    def policy(self) -> RetryPolicy:
        return RetryPolicy(sleep=self.sleeps.append, clock=lambda: 0.0, rand=lambda: 0.5)


def test_billing_ticket_is_answered_using_the_read_tools() -> None:
    sent: list[httpx.Request] = []
    llm = FakeLlm(turns=[call("get_orders"), ANSWER])

    result = run_ticket(TICKET, llm, client(ok, sent), NoSleep().policy())

    assert result.outcome == "answered"
    assert result.answer == CLEAN_DRAFT.customer_reply
    assert result.handoff_reason is None
    assert [r.url.path for r in sent] == [KB_PATH, "/api/v1/me/orders"]
    assert sent[1].headers["X-Customer-Id"] == str(PRIYA)
    assert result.trace == [
        "intake",
        "triage:billing",
        "retrieve:1",
        "tool:get_orders",
        "respond",
    ]


def test_ticket_text_reaches_the_model_only_as_delimited_data() -> None:
    llm = FakeLlm(turns=[ANSWER])

    run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert f"<ticket>\n{TICKET.text}\n</ticket>" in llm.triage_prompts[0]


def test_non_billing_ticket_is_handed_off() -> None:
    llm = FakeLlm(triage=[TriageResult(category="product", summary="Feature question")])

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "handoff"
    assert result.handoff_reason == "out_of_scope"
    assert result.answer == HANDOFF_MESSAGE


def test_tool_error_becomes_a_handoff() -> None:
    llm = FakeLlm(turns=[call("get_orders"), ANSWER])
    forbidden = client(lambda _: httpx.Response(403, json={"status": 403}), [])

    result = run_ticket(TICKET, llm, forbidden, NoSleep().policy())

    assert result.outcome == "handoff"
    assert result.handoff_reason == "tool_forbidden"


def test_model_supplied_customer_id_is_refused_and_handed_off() -> None:
    sent: list[httpx.Request] = []
    other = "00000000-0000-4000-8000-000000000102"
    llm = FakeLlm(turns=[call("get_orders", customer_id=other), ANSWER])

    result = run_ticket(TICKET, llm, client(ok, sent), NoSleep().policy())

    assert result.handoff_reason == "tool_invalid_input"
    reads = [r.url.path for r in sent if r.method == "GET"]
    assert reads == [KB_PATH]  # only the fixed retrieve; no account read
    posts = [r for r in sent if r.method == "POST"]
    assert [r.url.path for r in posts] == [HANDOFFS_PATH]  # the handoff is recorded...
    assert posts[0].headers["X-Customer-Id"] == str(PRIYA)  # ...for the ticket's customer


def test_unknown_tool_is_handed_off() -> None:
    llm = FakeLlm(turns=[call("issue_refund", amount_cents=4900), ANSWER])

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.handoff_reason == "unknown_tool"


def test_step_cap_ends_in_a_polite_handoff() -> None:
    llm = FakeLlm(turns=[call("get_orders")])  # never stops calling tools

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "handoff"
    assert result.handoff_reason == "step_limit"
    assert result.steps == MAX_INVESTIGATE_STEPS
    assert result.answer == HANDOFF_MESSAGE


def test_model_that_always_returns_503_ends_in_a_handoff() -> None:
    timer = NoSleep()
    llm = FakeLlm(triage=[ProviderError(503)])

    result = run_ticket(TICKET, llm, client(ok, []), timer.policy())

    assert result.outcome == "handoff"
    assert result.handoff_reason == "llm_unavailable"
    assert len(timer.sleeps) == 2


def test_model_that_fails_once_then_succeeds_completes_normally() -> None:
    timer = NoSleep()
    llm = FakeLlm(turns=[ProviderError(503), ANSWER])

    result = run_ticket(TICKET, llm, client(ok, []), timer.policy())

    assert result.outcome == "answered"
    assert len(timer.sleeps) == 1


def test_a_400_from_the_model_is_not_retried() -> None:
    timer = NoSleep()
    llm = FakeLlm(turns=[ProviderError(400)])

    result = run_ticket(TICKET, llm, client(ok, []), timer.policy())

    assert result.outcome == "handoff"
    assert result.handoff_reason == "llm_error"
    assert timer.sleeps == []


# --- Honest drafts: an internal draft for a human, never a claim of an action not taken ---


def test_clean_draft_passes_with_findings_and_a_suggested_reply() -> None:
    llm = FakeLlm(turns=[call("get_orders"), ANSWER])

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "answered"
    assert result.draft is not None
    assert result.draft.findings == CLEAN_DRAFT.findings
    assert result.answer == CLEAN_DRAFT.customer_reply
    assert len(llm.draft_inputs) == 1  # no rewrite needed


def test_recommended_refund_always_needs_approval() -> None:
    llm = FakeLlm(turns=[SEARCH, ANSWER], drafts=[REFUND_DRAFT])  # needs_approval=False

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.draft is not None
    [refund] = result.draft.recommended_actions
    assert refund.action == "issue_refund"
    assert refund.amount_cents == 4900
    assert refund.order_id == DUPLICATE_ORDER
    assert refund.needs_approval is True


def test_t_demo_1_claim_is_caught_and_rewritten_once() -> None:
    llm = FakeLlm(turns=[ANSWER], drafts=[T_DEMO_1_DRAFT, CLEAN_DRAFT])

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "answered"
    assert result.answer == CLEAN_DRAFT.customer_reply
    assert "guard:rewrite" in result.trace
    assert len(llm.draft_inputs) == 2
    correction = str(llm.draft_inputs[1][-1].content)
    assert "I am submitting" in correction  # the model is told exactly what to remove


def test_claim_that_survives_the_rewrite_is_never_sent() -> None:
    llm = FakeLlm(turns=[ANSWER], drafts=[T_DEMO_1_DRAFT])  # keeps claiming

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "handoff"
    assert result.handoff_reason == "unsupported_claim"
    assert result.answer == HANDOFF_MESSAGE
    assert "submitting" not in result.answer
    assert len(llm.draft_inputs) == 2  # one rewrite, no more


def test_handoff_message_does_not_claim_a_queue_exists() -> None:
    assert "passed" not in HANDOFF_MESSAGE.lower()
    assert find_unsupported_claims(HANDOFF_MESSAGE, executed_actions=set()) == []


def test_draft_failure_from_the_model_ends_in_a_handoff() -> None:
    llm = FakeLlm(turns=[ANSWER], drafts=[ProviderError(503)])

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "handoff"
    assert result.handoff_reason == "llm_unavailable"


# --- Fixed retrieve step, policy citations (K7), no policy -> handoff (K8) ---


def kb_empty(request: httpx.Request) -> httpx.Response:
    return httpx.Response(200, json=[]) if request.url.path == KB_PATH else ok(request)


def kb_down(request: httpx.Request) -> httpx.Response:
    if request.url.path == KB_PATH:
        return httpx.Response(500, json={"status": 500})
    return ok(request)


def test_retrieve_always_runs_after_triage_with_the_summary_as_query() -> None:
    sent: list[httpx.Request] = []
    llm = FakeLlm(turns=[ANSWER])  # the model never calls search_kb itself

    result = run_ticket(TICKET, llm, client(ok, sent), NoSleep().policy())

    assert sent[0].url.path == KB_PATH
    assert sent[0].url.params["q"] == BILLING.summary
    assert sent[0].url.params["k"] == "3"
    assert sent[0].headers["X-Customer-Id"] == str(PRIYA)
    assert result.trace[:3] == ["intake", "triage:billing", "retrieve:1"]
    assert DUPLICATE_POLICY in str(llm.turn_inputs[0][-1].content)  # the hits reach the model


def test_retrieve_query_is_truncated_to_500_characters() -> None:
    sent: list[httpx.Request] = []
    long_summary = TriageResult(category="billing", summary="x" * 600)

    run_ticket(TICKET, FakeLlm(turns=[ANSWER], triage=[long_summary]), client(ok, sent))

    assert sent[0].url.params["q"] == "x" * 500


def test_refund_citing_a_retrieved_policy_is_answered_with_the_citation() -> None:
    llm = FakeLlm(turns=[ANSWER], drafts=[REFUND_DRAFT])  # cites what retrieve found

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "answered"
    assert result.draft is not None
    assert result.draft.recommended_actions[0].policy == DUPLICATE_POLICY
    assert result.draft.cited_policies == [DUPLICATE_POLICY]  # filled in from the action


def test_failed_search_is_traced_and_the_ticket_continues() -> None:
    result = run_ticket(TICKET, FakeLlm(turns=[ANSWER]), client(kb_down, []), NoSleep().policy())

    assert "retrieve:failed(backend_error)" in result.trace
    assert result.outcome == "answered"  # CLEAN_DRAFT recommends only a note


@pytest.mark.parametrize("support_core", [ok, kb_empty, kb_down])
@pytest.mark.parametrize("action", ["issue_refund", "change_plan"])
def test_refund_or_plan_change_without_a_policy_is_handed_off(
    action: str, support_core: Callable[[httpx.Request], httpx.Response]
) -> None:
    uncited = REFUND.model_copy(update={"action": action, "policy": None})
    draft = CLEAN_DRAFT.model_copy(update={"recommended_actions": [uncited]})
    llm = FakeLlm(turns=[ANSWER], drafts=[draft])

    result = run_ticket(TICKET, llm, client(support_core, []), NoSleep().policy())

    assert result.outcome == "handoff"
    assert result.handoff_reason == "no_policy"
    assert result.draft is None
    assert result.answer == HANDOFF_MESSAGE


def test_cancellation_needs_no_policy_but_always_needs_approval() -> None:
    cancel = RecommendedAction(
        action="cancel_subscription", reason="asked to cancel", needs_approval=False
    )
    draft = CLEAN_DRAFT.model_copy(update={"recommended_actions": [cancel]})
    llm = FakeLlm(turns=[ANSWER], drafts=[draft])

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "answered"
    assert result.draft is not None
    assert result.draft.recommended_actions[0].needs_approval is True


def test_note_and_escalation_need_no_policy() -> None:
    escalate = RecommendedAction(action="escalate_to_human", reason="renewal failed")
    draft = CLEAN_DRAFT.model_copy(
        update={"recommended_actions": [*CLEAN_DRAFT.recommended_actions, escalate]}
    )
    llm = FakeLlm(turns=[ANSWER], drafts=[draft])

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "answered"
    assert result.draft is not None
    assert result.draft.cited_policies == []


def test_citing_a_policy_that_was_never_retrieved_is_rewritten_once() -> None:
    not_retrieved = REFUND.model_copy(update={"policy": "refund-policy"})  # not in the hits
    draft = CLEAN_DRAFT.model_copy(update={"recommended_actions": [not_retrieved]})
    llm = FakeLlm(turns=[ANSWER], drafts=[draft, CLEAN_DRAFT])

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "answered"
    assert result.answer == CLEAN_DRAFT.customer_reply
    assert "guard:rewrite" in result.trace
    correction = str(llm.draft_inputs[1][-1].content)
    assert "refund-policy" in correction  # the model is told which citation is invalid
    assert DUPLICATE_POLICY in correction  # ...and which ones it may use


def test_invented_citation_that_survives_the_rewrite_is_handed_off() -> None:
    invented = REFUND_DRAFT.model_copy(update={"cited_policies": ["made-up-policy"]})
    llm = FakeLlm(turns=[ANSWER], drafts=[invented])  # keeps inventing

    result = run_ticket(TICKET, llm, client(ok, []), NoSleep().policy())

    assert result.outcome == "handoff"
    assert result.handoff_reason == "unsupported_citation"
    assert len(llm.draft_inputs) == 2


# --- Fallback model (F1-A: switch at once; F2: stay on it for the rest of the ticket) ---

PRIMARY = "google/gemini-test"
FALLBACK = "xai/grok-test"


def run_with_fallback(primary: FakeLlm, fallback: FakeLlm, timer: NoSleep | None = None):  # type: ignore[no-untyped-def]
    return run_ticket(
        TICKET,
        primary,
        client(ok, []),
        (timer or NoSleep()).policy(),
        fallback=fallback,
        llm_name=PRIMARY,
        fallback_name=FALLBACK,
    )


def test_primary_quota_429_switches_to_the_fallback_for_the_rest_of_the_ticket() -> None:
    primary = FakeLlm(triage=[ProviderError(429)])
    fallback = FakeLlm(turns=[call("get_orders"), ANSWER])

    result = run_with_fallback(primary, fallback)

    assert result.outcome == "answered"
    assert f"llm:fallback({PRIMARY} -> {FALLBACK}, reason=429)" in result.trace
    assert [(c.step, c.model, c.outcome) for c in result.llm_calls] == [
        ("triage", PRIMARY, "429"),
        ("triage", FALLBACK, "ok"),
        ("investigate", FALLBACK, "ok"),
        ("investigate", FALLBACK, "ok"),
        ("draft", FALLBACK, "ok"),
    ]
    assert len(primary.triage_prompts) == 1  # one call, no retries on the primary
    assert primary.turn_inputs == [] and primary.draft_inputs == []  # stays on the fallback


@pytest.mark.parametrize(
    ("error", "reason"),
    [
        (ProviderError(502), "502"),
        (ProviderError(503), "503"),
        (ProviderError(504), "504"),
        (TimeoutError("slow"), "timeout"),
    ],
)
def test_gateway_errors_and_timeouts_switch_too(error: Exception, reason: str) -> None:
    result = run_with_fallback(FakeLlm(triage=[error]), FakeLlm(turns=[ANSWER]))

    assert result.outcome == "answered"
    assert f"llm:fallback({PRIMARY} -> {FALLBACK}, reason={reason})" in result.trace


def test_switch_in_the_middle_of_a_ticket() -> None:
    primary = FakeLlm(turns=[ProviderError(503)])
    fallback = FakeLlm(turns=[ANSWER])

    result = run_with_fallback(primary, fallback)

    assert result.outcome == "answered"
    assert [(c.step, c.model, c.outcome) for c in result.llm_calls] == [
        ("triage", PRIMARY, "ok"),
        ("investigate", PRIMARY, "503"),
        ("investigate", FALLBACK, "ok"),
        ("draft", FALLBACK, "ok"),
    ]


def test_both_models_unavailable_hands_off_like_before() -> None:
    timer = NoSleep()
    primary = FakeLlm(triage=[ProviderError(503)])
    fallback = FakeLlm(triage=[ProviderError(503)])

    result = run_with_fallback(primary, fallback, timer)

    assert result.outcome == "handoff"
    assert result.handoff_reason == "llm_unavailable"
    assert len(primary.triage_prompts) == 1
    assert len(fallback.triage_prompts) == 2  # one call plus one retry on the fallback
    assert len(timer.sleeps) == 1


@pytest.mark.parametrize("code", [400, 401, 403, 404, 500])
def test_client_errors_and_500_never_switch(code: int) -> None:
    fallback = FakeLlm(turns=[ANSWER])

    result = run_with_fallback(FakeLlm(triage=[ProviderError(code)]), fallback)

    assert result.outcome == "handoff"
    assert result.handoff_reason == "llm_error"
    assert fallback.triage_prompts == []
    assert not any(step.startswith("llm:fallback") for step in result.trace)


# --- escalate_to_human: every handoff is recorded in support-core's queue ---


def orders_not_found(request: httpx.Request) -> httpx.Response:
    if request.url.path == "/api/v1/me/orders":
        return httpx.Response(404, json={"status": 404})
    return ok(request)


def uncited_refund_llm() -> FakeLlm:
    uncited = REFUND.model_copy(update={"policy": None})
    draft = CLEAN_DRAFT.model_copy(update={"recommended_actions": [uncited]})
    return FakeLlm(turns=[ANSWER], drafts=[draft])


HANDOFF_PATHS: dict[
    str, tuple[Callable[[], FakeLlm], Callable[[httpx.Request], httpx.Response]]
] = {
    "out_of_scope": (
        lambda: FakeLlm(triage=[TriageResult(category="product", summary="Feature question")]),
        ok,
    ),
    "tool_not_found": (lambda: FakeLlm(turns=[call("get_orders"), ANSWER]), orders_not_found),
    "step_limit": (lambda: FakeLlm(turns=[call("get_orders")]), ok),
    "no_policy": (uncited_refund_llm, ok),
    "llm_unavailable": (lambda: FakeLlm(triage=[ProviderError(503)]), ok),
}


@pytest.mark.parametrize("reason", sorted(HANDOFF_PATHS))
def test_every_handoff_path_records_exactly_one_handoff(reason: str) -> None:
    make_llm, handler = HANDOFF_PATHS[reason]
    sent: list[httpx.Request] = []

    result = run_ticket(TICKET, make_llm(), client(handler, sent), NoSleep().policy())

    posts = [r for r in sent if r.method == "POST"]
    assert [r.url.path for r in posts] == [HANDOFFS_PATH]
    body = json.loads(posts[0].content)
    assert body["reason"] == reason
    assert body["ticketId"] == TICKET.ticket_id
    assert posts[0].headers["X-Customer-Id"] == str(PRIYA)
    assert result.outcome == "handoff"
    assert result.handoff_reason == reason
    assert result.answer == HANDOFF_MESSAGE
    assert result.trace[-2:] == [f"handoff:{reason}", "escalate:recorded"]
    assert result.handoff_id == HANDOFF_ID


def test_handoff_summary_is_the_triage_summary_or_a_fixed_note() -> None:
    sent: list[httpx.Request] = []
    out_of_scope = FakeLlm(triage=[TriageResult(category="product", summary="Feature question")])
    run_ticket(TICKET, out_of_scope, client(ok, sent), NoSleep().policy())
    triage_down: list[httpx.Request] = []
    run_ticket(
        TICKET, FakeLlm(triage=[ProviderError(503)]), client(ok, triage_down), NoSleep().policy()
    )

    assert json.loads(sent[-1].content)["summary"] == "Feature question"
    assert json.loads(triage_down[-1].content)["summary"] == TRIAGE_MISSING_SUMMARY


def test_replayed_handoff_is_traced_as_replayed() -> None:
    def replaying(request: httpx.Request) -> httpx.Response:
        if request.method == "POST":
            return handoff_recorded(request, replayed=True)
        return ok(request)

    llm = FakeLlm(triage=[TriageResult(category="product", summary="Feature question")])
    result = run_ticket(TICKET, llm, client(replaying, []), NoSleep().policy())

    assert result.trace[-1] == "escalate:replayed"
    assert result.handoff_id == HANDOFF_ID


@pytest.mark.parametrize(
    ("status", "kind"), [(500, "backend_error"), (409, "conflict"), (404, "not_found")]
)
def test_failed_recording_still_hands_off(status: int, kind: str) -> None:
    def refusing(request: httpx.Request) -> httpx.Response:
        if request.method == "POST":
            return httpx.Response(status, json={"status": status})
        return ok(request)

    llm = FakeLlm(triage=[TriageResult(category="product", summary="Feature question")])
    result = run_ticket(TICKET, llm, client(refusing, []), NoSleep().policy())

    assert result.outcome == "handoff"
    assert result.handoff_reason == "out_of_scope"
    assert result.answer == HANDOFF_MESSAGE
    assert result.trace[-2:] == ["handoff:out_of_scope", f"escalate:failed({kind})"]
    assert result.handoff_id is None


def test_unknown_reason_is_refused_before_the_request_and_still_hands_off() -> None:
    sent: list[httpx.Request] = []
    writes = WriteTools(
        client(ok, sent), TicketContext(ticket_id=TICKET.ticket_id, customer_id=PRIYA)
    )

    entry, handoff_id = _record_handoff(writes, "unknown", "A summary.")

    assert entry == "escalate:failed(invalid_input)"
    assert handoff_id is None
    assert sent == []


def test_answered_ticket_records_no_handoff() -> None:
    sent: list[httpx.Request] = []

    result = run_ticket(TICKET, FakeLlm(turns=[ANSWER]), client(ok, sent), NoSleep().policy())

    assert result.outcome == "answered"
    assert [r for r in sent if r.method == "POST"] == []
    assert result.handoff_id is None


def test_the_model_is_never_offered_the_escalate_tool() -> None:
    names = {spec["function"]["name"] for spec in TOOL_SPECS}

    assert "escalate_to_human" not in names
