"""Code rules for refunds and plan changes, checked before either is offered for approval.

The model proposes an action; these rules decide whether it goes to a person for approval or
is handed off with a specific reason. Inputs are account data support-core returned, never
numbers from the conversation. The limits are copies of the seeded policy text (V4), and a test
fails if the two drift apart.
"""

from dataclasses import dataclass
from datetime import datetime, timedelta

from agent_service.agent.llm import RecommendedAction
from agent_service.tools import Order, Plan, Subscription

REFUND_POLICY = "refund-policy"
DUPLICATE_POLICY = "duplicate-charge-policy"
REFUND_WINDOW_DAYS = 14  # refund-policy: "within 14 days of the charge date"
DUPLICATE_WINDOW_HOURS = 24  # duplicate-charge-policy: "within 24 hours of the first"


@dataclass(frozen=True)
class Decision:
    """A person must approve the action, it may go ahead without one (automatic), or the ticket
    is handed off with a reason."""

    needs_approval: bool
    handoff_reason: str | None = None
    automatic: bool = False


APPROVAL = Decision(needs_approval=True)
AUTOMATIC = Decision(needs_approval=False, automatic=True)


def _handoff(reason: str) -> Decision:
    return Decision(needs_approval=False, handoff_reason=reason)


def check_refund(
    action: RecommendedAction, target: Order, orders: list[Order], *, now: datetime
) -> Decision:
    """`target` is the order being refunded; `orders` are all of the customer's orders."""
    amount = action.amount_cents
    if amount is None or amount <= 0:
        return _handoff("tool_invalid_input")
    paid = target.amount_cents if target.status == "PAID" else 0
    if amount > paid:
        return _handoff("refund_exceeds_charge")
    if action.policy == REFUND_POLICY:
        if now - target.created_at > timedelta(days=REFUND_WINDOW_DAYS):
            return _handoff("refund_out_of_window")
        return APPROVAL
    if action.policy == DUPLICATE_POLICY:
        return APPROVAL if _is_duplicate(target, orders) else _handoff("not_a_duplicate")
    return _handoff("no_policy")


def _is_duplicate(target: Order, orders: list[Order]) -> bool:
    """A later PAID charge on the same subscription, same amount, within 24 h of an earlier one."""
    if target.subscription_id is None:
        return False
    window = timedelta(hours=DUPLICATE_WINDOW_HOURS)
    return any(
        earlier.id != target.id
        and earlier.status == "PAID"
        and earlier.subscription_id == target.subscription_id
        and earlier.amount_cents == target.amount_cents
        and earlier.created_at < target.created_at <= earlier.created_at + window
        for earlier in orders
    )


def check_plan_change(
    action: RecommendedAction, subscription: Subscription, target: Plan | None
) -> Decision:
    """A cheaper or same-price plan is automatic (the plan-change policy); a more expensive one
    needs approval. `target` is the plan read from support-core, None only without a plan code.
    A subscription with a scheduled change takes no other change until that one is applied.
    support-core checks the direction again from its own prices when the change is carried out."""
    if action.plan_code is None or target is None:
        return _handoff("tool_invalid_input")
    if subscription.status == "CANCELED" or action.plan_code == subscription.plan_code:
        return _handoff("plan_not_allowed")
    if subscription.pending_plan_change is not None:
        return _handoff("plan_not_allowed")  # before the price check: never reaches an approval
    if (target.currency, target.billing_interval) != (
        subscription.currency,
        subscription.billing_interval,
    ):
        return _handoff("plan_not_allowed")
    if target.price_cents > subscription.price_cents:
        return APPROVAL
    return AUTOMATIC
