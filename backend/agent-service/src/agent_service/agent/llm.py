"""LLM access for the agent: provider factory, retry policy, and the narrow port the graph uses."""

from __future__ import annotations

import random
import time
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass
from typing import Any, Literal, Protocol

from langchain_core.language_models import BaseChatModel
from langchain_core.messages import BaseMessage, HumanMessage
from pydantic import BaseModel, Field, SecretStr

# --- Provider factory -------------------------------------------------------------------------


def get_chat_model(environ: Mapping[str, str]) -> BaseChatModel:
    """Return the configured chat model. Fail closed: no default provider, model or key.

    A fallback model (for example an LLM_FALLBACK_MODEL setting) could be added here later
    without touching the graph; it is deliberately not built yet.
    """
    provider = environ.get("LLM_PROVIDER", "").strip()
    model = environ.get("LLM_MODEL", "").strip()
    if not provider or not model:
        raise RuntimeError("LLM_PROVIDER and LLM_MODEL must be set")

    if provider == "google":
        api_key = environ.get("GOOGLE_API_KEY", "").strip()
        if not api_key:
            raise RuntimeError("GOOGLE_API_KEY must be set when LLM_PROVIDER=google")
        from langchain_google_genai import ChatGoogleGenerativeAI

        # max_retries=0: the library's own retries are off, so RetryPolicy is the only retry layer.
        return ChatGoogleGenerativeAI(model=model, api_key=api_key, max_retries=0, temperature=0)

    if provider == "xai":
        api_key = environ.get("XAI_API_KEY", "").strip()
        if not api_key:
            raise RuntimeError("XAI_API_KEY must be set when LLM_PROVIDER=xai")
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

    raise RuntimeError(f"Unsupported LLM_PROVIDER: {provider}")


# Per-request timeout (seconds) for providers whose client defaults are long.
LLM_REQUEST_TIMEOUT_S = 30.0


# --- Retry policy -----------------------------------------------------------------------------

RETRYABLE_STATUS = frozenset({429, 503})  # rate limited / overloaded: worth waiting for
MAX_LLM_RETRIES = 2
LLM_BACKOFF_BASE_S = 1.0
LLM_RETRY_BUDGET_S = 20.0

LlmFailure = Literal["llm_unavailable", "llm_error"]


class LlmUnavailable(Exception):
    def __init__(self, reason: LlmFailure, message: str) -> None:
        super().__init__(message)
        self.reason: LlmFailure = reason


@dataclass(frozen=True)
class RetryPolicy:
    max_retries: int = MAX_LLM_RETRIES
    base_delay_s: float = LLM_BACKOFF_BASE_S
    budget_s: float = LLM_RETRY_BUDGET_S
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


def call_with_retries[T](call: Callable[[], T], policy: RetryPolicy) -> T:
    """Retry only 429/503, with exponential backoff and full jitter, inside a time budget.

    Anything else (400/401/403/404, unknown errors) is not retried. Every failure becomes
    LlmUnavailable, which the graph turns into a polite handoff; nothing here guesses an answer.
    """
    started = policy.clock()
    attempt = 0
    while True:
        try:
            return call()
        except Exception as exc:
            status = provider_status(exc)
            if status not in RETRYABLE_STATUS:
                raise LlmUnavailable("llm_error", f"model call failed (status {status})") from exc
            if attempt >= policy.max_retries:
                raise LlmUnavailable("llm_unavailable", "model unavailable after retries") from exc
            delay = policy.rand() * policy.base_delay_s * (2**attempt)
            if policy.clock() - started + delay > policy.budget_s:
                raise LlmUnavailable("llm_unavailable", "retry time budget exhausted") from exc
            policy.sleep(delay)
            attempt += 1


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
    reason: str = ""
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
