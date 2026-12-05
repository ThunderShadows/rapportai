"""Deterministic stand-in for the chat model.

Same ticket text always produces the same tool calls and the same draft. It is the model
behind POST /api/v1/tickets/run when LLM_PROVIDER=fake, and tests can pass any other LlmPort
into that route instead. It never calls a network and never claims an action was taken.
"""

from __future__ import annotations

import json
import re
from collections.abc import Sequence
from typing import Any, cast

from langchain_core.messages import BaseMessage, ToolMessage

from agent_service.agent.llm import (
    DraftResponse,
    ModelTurn,
    RecommendedAction,
    ToolCallRequest,
    TriageResult,
)

_TICKET_BODY = re.compile(r"<ticket>\n(.*?)\n</ticket>", re.DOTALL)
_BILLING = re.compile(
    r"\b(charge|charged|charges|refund|subscription|renewal|renew|invoice|billing|"
    r"past due|upgrade|upgraded|plan|payment|receipt)\b",
    re.IGNORECASE,
)
_ACCOUNT = re.compile(r"\b(password|login|log in|sign in|locked)\b", re.IGNORECASE)

# Deliberately free of first-person action claims. The claim guard must not have to rewrite it.
_CUSTOMER_REPLY = (
    "Thanks for contacting support. A specialist will review the account data with you."
)


class DeterministicFakeLlm:
    """Scripted LlmPort. Billing tickets are read and drafted; everything else is out of scope."""

    def triage(self, ticket_prompt: str) -> TriageResult:
        # Classify the customer text only. The instructions around it mention "billing".
        body = _ticket_body(ticket_prompt)
        if _BILLING.search(body):
            return TriageResult(category="billing", summary="Billing request.")
        if _ACCOUNT.search(body):
            return TriageResult(category="account", summary="Account access request.")
        if body.strip():
            return TriageResult(category="product", summary="Product question.")
        return TriageResult(category="other", summary="Empty ticket.")

    def investigate_turn(self, messages: Sequence[BaseMessage]) -> ModelTurn:
        if not any(isinstance(message, ToolMessage) for message in messages):
            return ModelTurn(
                tool_calls=[
                    ToolCallRequest(id="call-orders", name="get_orders", args={}),
                    ToolCallRequest(id="call-subs", name="get_subscriptions", args={}),
                    ToolCallRequest(id="call-customer", name="get_customer", args={}),
                ]
            )
        return ModelTurn(text=_findings(messages))

    def draft(self, messages: Sequence[BaseMessage]) -> DraftResponse:
        actions: list[RecommendedAction] = []
        duplicate = _duplicate_order(_rows(messages, "call-orders"))
        if duplicate is not None:
            amount = _value(duplicate, "amount_cents", "amountCents")
            order_id = _value(duplicate, "id")
            # needs_approval is the model's opinion. The graph forces True for a refund.
            if type(amount) is int and isinstance(order_id, str):
                actions.append(
                    RecommendedAction(
                        action="issue_refund",
                        amount_cents=amount,
                        order_id=order_id,
                        reason="duplicate charge",
                        needs_approval=False,
                    )
                )
        return DraftResponse(
            findings=_findings(messages),
            recommended_actions=actions,
            customer_reply=_CUSTOMER_REPLY,
        )


def _ticket_body(prompt: str) -> str:
    match = _TICKET_BODY.search(prompt)
    return match.group(1) if match else ""


def _payload(messages: Sequence[BaseMessage], call_id: str) -> object | None:
    for message in messages:
        if isinstance(message, ToolMessage) and message.tool_call_id == call_id:
            content = message.content
            if not isinstance(content, str):
                return None
            try:
                return cast(object, json.loads(content))
            except json.JSONDecodeError:
                return None
    return None


def _value(row: dict[str, Any], *names: str) -> Any:
    """Tool JSON is snake_case after the graph; camelCase is what support-core sends raw."""
    for name in names:
        if name in row:
            return row[name]
    return None


def _rows(messages: Sequence[BaseMessage], call_id: str) -> list[dict[str, Any]]:
    payload = _payload(messages, call_id)
    if not isinstance(payload, list):
        return []
    return [item for item in payload if isinstance(item, dict)]


def _object(messages: Sequence[BaseMessage], call_id: str) -> dict[str, Any] | None:
    payload = _payload(messages, call_id)
    if isinstance(payload, dict):
        return payload
    return None


def _duplicate_order(orders: list[dict[str, Any]]) -> dict[str, Any] | None:
    """Return the newer of two PAID charges that share amount, currency, and subscription.

    support-core lists orders newest-first, so the first row of a matching pair is the later charge.
    """
    seen: dict[tuple[Any, Any, Any], dict[str, Any]] = {}
    for order in orders:
        if order.get("status") != "PAID":
            continue
        key = (
            _value(order, "amount_cents", "amountCents"),
            _value(order, "currency"),
            _value(order, "subscription_id", "subscriptionId"),
        )
        previous = seen.get(key)
        if previous is not None:
            return previous
        seen[key] = order
    return None


def _findings(messages: Sequence[BaseMessage]) -> str:
    sentences: list[str] = []
    customer = _object(messages, "call-customer")
    if customer is not None:
        name = customer.get("name")
        email = customer.get("email")
        if isinstance(name, str) and isinstance(email, str):
            sentences.append(f"Account holder {name} ({email}).")
    for subscription in _rows(messages, "call-subs"):
        plan = _value(subscription, "plan_code", "planCode")
        status = subscription.get("status")
        price = _value(subscription, "price_cents", "priceCents")
        currency = subscription.get("currency")
        if (
            isinstance(plan, str)
            and isinstance(status, str)
            and type(price) is int
            and isinstance(currency, str)
        ):
            sentences.append(f"Subscription {plan} is {status} at {price} {currency}.")
    for order in _rows(messages, "call-orders"):
        order_id = _value(order, "id")
        status = order.get("status")
        price = _value(order, "amount_cents", "amountCents")
        currency = order.get("currency")
        if (
            isinstance(order_id, str)
            and isinstance(status, str)
            and type(price) is int
            and isinstance(currency, str)
        ):
            sentences.append(f"Order {order_id} is {status} for {price} {currency}.")
    if _duplicate_order(_rows(messages, "call-orders")) is not None:
        sentences.append("Two PAID charges with the same amount and subscription are present.")
    if not sentences:
        return "No account rows were returned."
    return " ".join(sentences)
