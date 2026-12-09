"""LLM access for the agent: provider factory, retry policy, and the narrow port the graph uses."""

from __future__ import annotations

import logging
import random
import time
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass
from typing import Any, Literal, Protocol

from langchain_core.language_models import BaseChatModel
from langchain_core.messages import BaseMessage, HumanMessage
from pydantic import BaseModel, Field, SecretStr

logger = logging.getLogger(__name__)

# --- Provider factory -------------------------------------------------------------------------


# One limit per LLM call, for every provider, well under the budget for one graph step:
# a primary call plus a fallback call (and backoff) must fit inside the step budget.
LLM_REQUEST_TIMEOUT_S = 15.0
LLM_STEP_BUDGET_S = 40.0


def get_chat_model(environ: Mapping[str, str]) -> BaseChatModel:
    """Return the primary chat model. Fail closed: no default provider, model or key."""
    provider = environ.get("LLM_PROVIDER", "").strip()
    model = environ.get("LLM_MODEL", "").strip()
    if not provider or not model:
        raise RuntimeError("LLM_PROVIDER and LLM_MODEL must be set")
    return _build_model(provider, model, environ)


def get_fallback_chat_model(environ: Mapping[str, str]) -> tuple[BaseChatModel, str] | None:
    """The optional fallback model and its "provider/model" name, or None if not configured."""
    provider = environ.get("LLM_FALLBACK_PROVIDER", "").strip()
    model = environ.get("LLM_FALLBACK_MODEL", "").strip()
    if not provider and not model:
        return None
    if not provider or not model:
        raise RuntimeError("Set both LLM_FALLBACK_PROVIDER and LLM_FALLBACK_MODEL, or neither")
    return _build_model(provider, model, environ), f"{provider}/{model}"


def _build_model(provider: str, model: str, environ: Mapping[str, str]) -> BaseChatModel:
    if provider == "google":
        api_key = environ.get("GOOGLE_API_KEY", "").strip()
        if not api_key:
            raise RuntimeError("GOOGLE_API_KEY must be set to use provider google")
        from langchain_google_genai import ChatGoogleGenerativeAI

        # The library's own retries are off (it defaults to 6), so RetryPolicy is the only
        # retry layer; request_timeout is the keyword for its `timeout` field.
        return ChatGoogleGenerativeAI(
            model=model,
            api_key=api_key,
            max_retries=0,
            request_timeout=LLM_REQUEST_TIMEOUT_S,
            temperature=0,
        )

    if provider == "xai":
        api_key = environ.get("XAI_API_KEY", "").strip()
        if not api_key:
            raise RuntimeError("XAI_API_KEY must be set to use provider xai")
        from langchain_xai import ChatXAI

        # ChatXAI defaults: model="grok-4", max_retries=None (the OpenAI client's own retries),
        # timeout=None (the client's long default). Override all three explicitly.
        return ChatXAI(
            model=model,
            api_key=SecretStr(api_key),  # masked in logs and repr
            max_retries=0,
            timeout=LLM_REQUEST_TIMEOUT_S,
            temperature=0,
        )

    raise RuntimeError(f"Unsupported LLM provider: {provider}")


# --- Retry policy -----------------------------------------------------------------------------

# Transient: rate limit / quota (429) and gateway trouble (502, 503, 504), plus timeouts.
# These are retried, or trigger the fallback model. 500 and 4xx are not transient.
TRANSIENT_STATUS = frozenset({429, 502, 503, 504})
_TIMEOUT_CLASS_NAMES = frozenset({"TimeoutError", "TimeoutException", "APITimeoutError"})
MAX_LLM_RETRIES = 2
LLM_BACKOFF_BASE_S = 1.0

LlmFailure = Literal["llm_unavailable", "llm_error"]


class LlmUnavailable(Exception):
    def __init__(self, reason: LlmFailure, message: str) -> None:
        super().__init__(message)
        self.reason: LlmFailure = reason


@dataclass(frozen=True)
class RetryPolicy:
    max_retries: int = MAX_LLM_RETRIES
    base_delay_s: float = LLM_BACKOFF_BASE_S
    budget_s: float = LLM_STEP_BUDGET_S
    sleep: Callable[[float], None] = time.sleep
    clock: Callable[[], float] = time.monotonic
    rand: Callable[[], float] = random.random


def provider_status(exc: BaseException) -> int | None:
    """Find an HTTP-like status on the exception or anything it wraps."""
    seen: set[int] = set()
    current: BaseException | None = exc
    while current is not None and id(current) not in seen:
        seen.add(id(current))
        for attr in ("code", "status_code"):
            value = getattr(current, attr, None)
            if isinstance(value, int) and not isinstance(value, bool):
                return value
        status = getattr(getattr(current, "response", None), "status_code", None)
        if isinstance(status, int):
            return status
        current = current.__cause__ or current.__context__
    return None


def _is_timeout(exc: BaseException) -> bool:
    """A timeout from any provider client (httpx, httpx2, openai) or plain TimeoutError."""
    current: BaseException | None = exc
    seen: set[int] = set()
    while current is not None and id(current) not in seen:
        seen.add(id(current))
        if any(cls.__name__ in _TIMEOUT_CLASS_NAMES for cls in type(current).__mro__):
            return True
        current = current.__cause__ or current.__context__
    return False


def failure_outcome(exc: BaseException) -> str:
    """'429' / '502' / '503' / '504' / 'timeout' for transient failures, else 'error'."""
    status = provider_status(exc)
    if status in TRANSIENT_STATUS:
        return str(status)
    return "timeout" if _is_timeout(exc) else "error"


def call_with_retries[T](
    call: Callable[[], T],
    policy: RetryPolicy,
    *,
    max_retries: int | None = None,
    started: float | None = None,
    on_attempt: Callable[[str], None] | None = None,
) -> T:
    """Retry transient failures with exponential backoff and full jitter, inside the step budget.

    Anything else (400/401/403/404, 500, unknown errors) is not retried. Every failure becomes
    LlmUnavailable, which the graph turns into a polite handoff; nothing here guesses an answer.
    """
    started = policy.clock() if started is None else started
    retries = policy.max_retries if max_retries is None else max_retries
    attempt = 0
    while True:
        try:
            result = call()
        except Exception as exc:
            outcome = failure_outcome(exc)
            if on_attempt:
                on_attempt(outcome)
            if outcome == "error":
                # Class and HTTP status only: provider messages can echo request data.
                logger.warning(
                    "model call failed (not retried, no fallback): %s status=%s",
                    type(exc).__name__,
                    provider_status(exc),
                )
                raise LlmUnavailable(
                    "llm_error", f"model call failed ({type(exc).__name__})"
                ) from exc
            if attempt >= retries:
                raise LlmUnavailable("llm_unavailable", f"model unavailable ({outcome})") from exc
            delay = policy.rand() * policy.base_delay_s * (2**attempt)
            if policy.clock() - started + delay > policy.budget_s:
                raise LlmUnavailable("llm_unavailable", "step time budget exhausted") from exc
            policy.sleep(delay)
            attempt += 1
        else:
            if on_attempt:
                on_attempt("ok")
            return result


class LlmCall(BaseModel):
    """One model call, for the trace: which step, which "provider/model", and how it went."""

    step: str
    model: str
    outcome: str
    seconds: float = 0.0  # time spent in the model call itself (not backoff waits)


class LlmRouter:
    """Runs each LLM step on the primary model, or on the fallback once the ticket switched.

    With a fallback configured: the primary gets one call per step; on a transient failure the
    ticket switches to the fallback for the rest of the ticket (one call plus one retry per step).
    Without a fallback: the primary keeps the full retry policy, as before.
    """

    def __init__(
        self,
        primary: LlmPort,
        policy: RetryPolicy,
        *,
        primary_name: str = "primary",
        fallback: LlmPort | None = None,
        fallback_name: str = "fallback",
    ) -> None:
        self._primary = primary
        self._primary_name = primary_name
        self._fallback = fallback
        self._fallback_name = fallback_name
        self._policy = policy
        self._on_fallback = False
        self._events: list[str] = []
        self.calls: list[LlmCall] = []

    def run[T](self, step: str, fn: Callable[[LlmPort], T]) -> T:
        started = self._policy.clock()
        fallback = self._fallback
        if fallback is None:
            return self._attempt(step, self._primary, self._primary_name, fn, started, None)
        if not self._on_fallback:
            try:
                return self._attempt(step, self._primary, self._primary_name, fn, started, 0)
            except LlmUnavailable as exc:
                if exc.reason != "llm_unavailable":
                    raise  # 4xx / 500 / unknown: a different model won't fix it
                self._on_fallback = True
                self._events.append(
                    f"llm:fallback({self._primary_name} -> {self._fallback_name}, "
                    f"reason={self.calls[-1].outcome})"
                )
        return self._attempt(step, fallback, self._fallback_name, fn, started, 1)

    def take_events(self) -> list[str]:
        events, self._events = self._events, []
        return events

    def _attempt[T](
        self,
        step: str,
        model: LlmPort,
        name: str,
        fn: Callable[[LlmPort], T],
        started: float,
        max_retries: int | None,
    ) -> T:
        last_call_s = 0.0

        def timed() -> T:
            nonlocal last_call_s
            began = self._policy.clock()
            try:
                return fn(model)
            finally:
                last_call_s = self._policy.clock() - began

        def record(outcome: str) -> None:
            self.calls.append(
                LlmCall(step=step, model=name, outcome=outcome, seconds=round(last_call_s, 2))
            )

        return call_with_retries(
            timed,
            self._policy,
            max_retries=max_retries,
            started=started,
            on_attempt=record,
        )


# --- The port the graph depends on ------------------------------------------------------------


class TriageResult(BaseModel):
    category: Literal["billing", "account", "product", "other"]
    summary: str = Field(description="One sentence: what the customer is asking for.")


class ToolCallRequest(BaseModel):
    id: str
    name: str
    args: dict[str, Any] = Field(default_factory=dict)


class ModelTurn(BaseModel):
    """One investigate step: either tool calls, or (with none) the final draft answer."""

    tool_calls: list[ToolCallRequest] = Field(default_factory=list)
    text: str = ""


ActionName = Literal[
    "issue_refund", "change_plan", "cancel_subscription", "add_note", "escalate_to_human"
]


class RecommendedAction(BaseModel):
    """Something a human should do. The agent has not done it."""

    action: ActionName
    amount_cents: int | None = None
    order_id: str | None = None
    subscription_id: str | None = None
    plan_code: str | None = Field(default=None, description="Target plan for change_plan.")
    reason: str = ""
    policy: str | None = Field(
        default=None, description="Slug of the search_kb policy document this action relies on."
    )
    needs_approval: bool = True


class DraftResponse(BaseModel):
    """An internal draft for a human support agent, not a message sent to the customer."""

    findings: str = Field(description="What the account data shows: amounts, dates, statuses.")
    recommended_actions: list[RecommendedAction] = Field(
        default_factory=list, description="Actions a human should consider. None were taken."
    )
    customer_reply: str = Field(
        description="A suggested reply the human may send. It must not say any action was "
        "taken, submitted or is in progress."
    )
    cited_policies: list[str] = Field(
        default_factory=list,
        description="Slugs of every search_kb policy document this draft relies on. Only use "
        "slugs that search_kb returned.",
    )


class LlmPort(Protocol):
    def triage(self, ticket_prompt: str) -> TriageResult: ...

    def investigate_turn(self, messages: Sequence[BaseMessage]) -> ModelTurn: ...

    def draft(self, messages: Sequence[BaseMessage]) -> DraftResponse: ...


class ChatModelLlm:
    """LlmPort backed by a LangChain chat model (Gemini today, swappable via get_chat_model)."""

    def __init__(self, model: BaseChatModel, tool_specs: Sequence[dict[str, Any]]) -> None:
        self._triage = model.with_structured_output(TriageResult)
        self._investigator = model.bind_tools(list(tool_specs))
        self._drafter = model.with_structured_output(DraftResponse)

    def draft(self, messages: Sequence[BaseMessage]) -> DraftResponse:
        return DraftResponse.model_validate(self._drafter.invoke(list(messages)))

    def triage(self, ticket_prompt: str) -> TriageResult:
        result = self._triage.invoke([HumanMessage(ticket_prompt)])
        return TriageResult.model_validate(result)

    def investigate_turn(self, messages: Sequence[BaseMessage]) -> ModelTurn:
        reply = self._investigator.invoke(list(messages))
        calls = [
            ToolCallRequest(id=call.get("id") or f"call-{i}", name=call["name"], args=call["args"])
            for i, call in enumerate(getattr(reply, "tool_calls", []) or [])
        ]
        return ModelTurn(tool_calls=calls, text=reply.text)
