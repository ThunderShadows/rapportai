"""Customer replies after an approved action, filled only from support-core's response.

The model wrote its draft before the decision; these replies state what actually happened. Money
is formatted from integer cents, never through floats.
"""

from datetime import UTC

from agent_service.tools import PlanChange, Refund

_MONTHS = ("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")


def cents_text(cents: int) -> str:
    """4900 -> "49.00". Integer division only."""
    return f"{cents // 100}.{cents % 100:02d}"


def refund_reply(refund: Refund, currency: str) -> str:
    return f"Your refund of {cents_text(refund.amount_cents)} {currency} has been issued."


def plan_change_reply(change: PlanChange, currency: str) -> str:
    # A response stored before support-core returned plan names is replayed without one.
    plan = change.to_plan_name or change.to_plan_code
    if change.status == "APPLIED":
        reply = f"Your plan is now {plan}."
        if change.proration_cents > 0:
            reply += (
                f" We charged {cents_text(change.proration_cents)} {currency}"
                " for the rest of this billing period."
            )
        return reply
    day = change.effective_at.astimezone(UTC)
    when = f"{day.day} {_MONTHS[day.month - 1]} {day.year}"
    return f"Your plan will change to {plan} on {when}."
