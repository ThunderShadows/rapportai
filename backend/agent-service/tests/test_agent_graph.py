"""Agent v1 graph, offline: a fake model and a fake support-core."""

from collections.abc import Callable, Sequence
from uuid import UUID

import httpx
from langchain_core.messages import BaseMessage

from agent_service.agent.graph import HANDOFF_MESSAGE, MAX_INVESTIGATE_STEPS, Ticket, run_ticket
from agent_service.agent.llm import ModelTurn, RetryPolicy, ToolCallRequest, TriageResult
from agent_service.support_core import SupportCoreClient, SupportCoreSettings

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
    ) -> None:
        self._triage = list(triage)
        self._turns = list(turns)
        self.triage_prompts: list[str] = []
        self.turn_inputs: list[list[BaseMessage]] = []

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


def ok(_: httpx.Request) -> httpx.Response:
    return httpx.Response(200, json=ORDERS_JSON)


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
    assert result.answer == ANSWER.text
    assert result.handoff_reason is None
    assert [r.url.path for r in sent] == ["/api/v1/me/orders"]
    assert sent[0].headers["X-Customer-Id"] == str(PRIYA)
    assert result.trace == ["intake", "triage:billing", "tool:get_orders", "respond"]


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
    assert sent == []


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
