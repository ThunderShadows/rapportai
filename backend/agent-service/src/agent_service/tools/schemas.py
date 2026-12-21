"""Tool inputs (what the model may fill) and outputs (what support-core returns)."""

from datetime import datetime
from typing import Literal
from uuid import UUID

from pydantic import AwareDatetime, BaseModel, ConfigDict, Field
from pydantic.alias_generators import to_camel

# --- Inputs: the model fills these. There is deliberately no customer field anywhere. ---


class ToolInput(BaseModel):
    # Any field not declared here (for example a customer ID) is rejected, not ignored.
    model_config = ConfigDict(extra="forbid", frozen=True)


class GetCustomerInput(ToolInput):
    """Look up the account holder of the current ticket. Takes no arguments."""


class GetSubscriptionsInput(ToolInput):
    subscription_id: UUID | None = Field(
        default=None,
        description=(
            "One subscription to fetch. Omit to list all subscriptions on this ticket's account."
        ),
    )


class GetOrdersInput(ToolInput):
    order_id: UUID | None = Field(
        default=None,
        description=(
            "One order (charge) to fetch. Omit to list all orders on this ticket's account."
        ),
    )


class SearchKbInput(ToolInput):
    # Only the question. How many documents come back (k) is fixed in code, not by the model.
    query: str = Field(
        min_length=1,
        max_length=500,
        description="A short question about support policy, e.g. 'refund for a duplicate charge'.",
    )


# Every reason the agent hands a ticket off with. Must match support-core's list (the CHECK in
# V10__handoff_approval_reasons.sql and HandoffReasons.java); a new reason needs a migration there.
HandoffReason = Literal[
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
]

HANDOFF_SUMMARY_MAX_CHARS = 1000  # code points, the unit support-core counts
APPROVAL_REASON_MAX_CHARS = 1000  # code points; ApprovalRequest.MAX_REASON_CHARS in support-core


class EscalateInput(ToolInput):
    """Filled by the graph's code, never by the model. Sent to support-core as camelCase."""

    reason: HandoffReason
    summary: str = Field(min_length=1, max_length=HANDOFF_SUMMARY_MAX_CHARS, pattern=r"\S")


# --- Outputs: parsed from support-core's JSON (camelCase on the wire). ---


class ApiModel(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, frozen=True)


class Customer(ApiModel):
    id: UUID
    email: str
    name: str
    created_at: datetime


class PendingPlanChange(ApiModel):
    """A plan change waiting for the period end (SCHEDULED). It has not happened yet."""

    plan_change_id: UUID
    to_plan_code: str
    to_plan_name: str = Field(min_length=1)
    direction: Literal["DOWNGRADE", "SAME_PRICE"]  # an upgrade is never scheduled
    effective_at: AwareDatetime


class Subscription(ApiModel):
    id: UUID
    plan_code: str
    plan_name: str
    price_cents: int
    currency: str
    billing_interval: str
    status: str
    current_period_end: AwareDatetime  # decide compares it; an offset-less value is refused
    pending_plan_change: PendingPlanChange | None = None


class Order(ApiModel):
    id: UUID
    subscription_id: UUID | None
    amount_cents: int
    currency: str
    status: str
    created_at: AwareDatetime  # decide compares it; an offset-less value is refused


class KbHit(ApiModel):
    """One policy document from search_kb. The slug is what a draft cites."""

    slug: str
    title: str
    body: str
    score: float


# PENDING past expires_at is reported as EXPIRED by support-core's GET; the agent never computes it.
ApprovalStatus = Literal["PENDING", "APPROVED", "REJECTED", "EXPIRED", "EXECUTED"]


class Approval(ApiModel):
    """An approval request in support-core. An unknown status fails parsing (fail closed)."""

    approval_id: UUID
    ticket_id: str
    action: str
    target_id: str
    status: ApprovalStatus


class Handoff(ApiModel):
    """A recorded handoff in support-core's queue."""

    handoff_id: UUID
    ticket_id: str
    reason: str
    created_at: datetime


class Plan(ApiModel):
    """One plan from support-core's catalog. decide compares its price with the current plan's."""

    code: str
    name: str
    price_cents: int
    currency: str
    billing_interval: str


class Refund(ApiModel):
    """A carried-out refund. support-core records only SUCCEEDED; anything else fails parsing."""

    refund_id: UUID
    ticket_id: str
    approval_id: UUID
    order_id: UUID
    amount_cents: int
    status: Literal["SUCCEEDED"]
    created_at: datetime


class PlanChange(ApiModel):
    """A carried-out plan change. An unknown direction or status fails parsing (fail closed)."""

    plan_change_id: UUID
    ticket_id: str
    approval_id: UUID | None  # null when no approval was needed (a downgrade or same price)
    subscription_id: UUID
    from_plan_code: str
    to_plan_code: str
    to_plan_name: str | None = Field(default=None, min_length=1)  # absent in older stored responses
    direction: Literal["UPGRADE", "DOWNGRADE", "SAME_PRICE"]
    status: Literal["APPLIED", "SCHEDULED"]
    effective_at: AwareDatetime
    proration_cents: int
    order_id: UUID | None
    created_at: datetime
