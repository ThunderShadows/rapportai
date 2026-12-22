"""decide's rules for money and plan writes: typed account data in, a decision out."""

from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import UUID

import pytest
from pydantic import ValidationError

from agent_service.agent.llm import RecommendedAction
from agent_service.agent.policy_rules import (
    DUPLICATE_POLICY,
    DUPLICATE_WINDOW_HOURS,
    REFUND_POLICY,
    REFUND_WINDOW_DAYS,
    check_plan_change,
    check_refund,
)
from agent_service.tools import Order, Plan, Subscription
from agent_service.tools.schemas import PendingPlanChange

SUB = UUID("00000000-0000-4000-8000-000000000301")
FIRST = UUID("00000000-0000-4000-8000-000000000401")
SECOND = UUID("00000000-0000-4000-8000-000000000402")
CHARGED = datetime(2026, 11, 29, 10, 0, tzinfo=UTC)

POLICY_SQL = (
    Path(__file__).resolve().parents[2]
    / "support-core/src/main/resources/db/migration/V4__kb_documents.sql"
)


def order(
    id: UUID = SECOND,
    amount: int = 4900,
    status: str = "PAID",
    at: datetime = CHARGED,
    sub: UUID | None = SUB,
) -> Order:
    return Order(
        id=id,
        subscription_id=sub,
        amount_cents=amount,
        currency="USD",
        status=status,
        created_at=at,
    )


def refund(policy: str, amount: int = 4900, order_id: UUID = SECOND) -> RecommendedAction:
    return RecommendedAction(
        action="issue_refund", amount_cents=amount, order_id=str(order_id), policy=policy
    )


# --- refund-policy: PAID, within the window, at most the charge ---


@pytest.mark.parametrize(
    ("age", "reason"),
    [
        (timedelta(days=REFUND_WINDOW_DAYS), None),  # day 14: still inside
        (timedelta(days=REFUND_WINDOW_DAYS, seconds=1), "refund_out_of_window"),
        (timedelta(days=REFUND_WINDOW_DAYS + 1), "refund_out_of_window"),  # day 15
    ],
)
def test_refund_window_boundary(age: timedelta, reason: str | None) -> None:
    target = order()

    decision = check_refund(refund(REFUND_POLICY), target, [target], now=CHARGED + age)

    assert decision.handoff_reason == reason
    assert decision.needs_approval is (reason is None)


@pytest.mark.parametrize(("amount", "reason"), [(4900, None), (4901, "refund_exceeds_charge")])
def test_refund_amount_is_at_most_the_charge(amount: int, reason: str | None) -> None:
    target = order()

    decision = check_refund(refund(REFUND_POLICY, amount), target, [target], now=CHARGED)

    assert decision.handoff_reason == reason


@pytest.mark.parametrize("amount", [0, -100])
def test_refund_amount_must_be_positive(amount: int) -> None:
    target = order()

    decision = check_refund(refund(REFUND_POLICY, amount), target, [target], now=CHARGED)

    assert decision.handoff_reason == "tool_invalid_input"


def test_failed_charge_is_never_refunded() -> None:
    # No money was taken, so any refund exceeds what was paid.
    target = order(status="FAILED")

    decision = check_refund(refund(REFUND_POLICY), target, [target], now=CHARGED)

    assert decision.handoff_reason == "refund_exceeds_charge"


# --- duplicate-charge-policy: a later PAID charge, same subscription and amount, within 24 h ---


@pytest.mark.parametrize(
    ("gap", "reason"),
    [
        (timedelta(minutes=3), None),
        (timedelta(hours=DUPLICATE_WINDOW_HOURS), None),  # exactly 24 h: still a duplicate
        (timedelta(hours=DUPLICATE_WINDOW_HOURS, seconds=1), "not_a_duplicate"),
        (timedelta(hours=25), "not_a_duplicate"),
    ],
)
def test_duplicate_window_boundary(gap: timedelta, reason: str | None) -> None:
    first = order(id=FIRST, at=CHARGED)
    second = order(id=SECOND, at=CHARGED + gap)

    decision = check_refund(refund(DUPLICATE_POLICY), second, [first, second], now=CHARGED)

    assert decision.handoff_reason == reason


def test_duplicate_has_no_14_day_window() -> None:
    first = order(id=FIRST, at=CHARGED)
    second = order(id=SECOND, at=CHARGED + timedelta(minutes=3))
    much_later = CHARGED + timedelta(days=60)

    decision = check_refund(refund(DUPLICATE_POLICY), second, [first, second], now=much_later)

    assert decision.handoff_reason is None


def test_refunding_the_first_of_two_charges_is_not_a_duplicate() -> None:
    first = order(id=FIRST, at=CHARGED)
    second = order(id=SECOND, at=CHARGED + timedelta(minutes=3))

    decision = check_refund(
        refund(DUPLICATE_POLICY, order_id=FIRST), first, [first, second], now=CHARGED
    )

    assert decision.handoff_reason == "not_a_duplicate"


@pytest.mark.parametrize(
    "other",
    [
        order(id=FIRST, amount=9900),  # different amount
        order(id=FIRST, sub=UUID("00000000-0000-4000-8000-000000000399")),  # other subscription
        order(id=FIRST, status="FAILED"),  # the earlier charge took no money
    ],
)
def test_duplicate_needs_same_subscription_amount_and_a_paid_earlier_charge(other: Order) -> None:
    earlier = other.model_copy(update={"created_at": CHARGED})
    second = order(id=SECOND, at=CHARGED + timedelta(minutes=3))

    decision = check_refund(refund(DUPLICATE_POLICY), second, [earlier, second], now=CHARGED)

    assert decision.handoff_reason == "not_a_duplicate"


def test_refund_citing_a_non_refund_policy_is_handed_off() -> None:
    target = order()

    decision = check_refund(refund("plan-change-policy"), target, [target], now=CHARGED)

    assert decision.handoff_reason == "no_policy"


# --- change_plan (PR 1: always needs approval; support-core decides direction later) ---


def subscription(
    plan: str = "pro-monthly", status: str = "ACTIVE", pending: PendingPlanChange | None = None
) -> Subscription:
    return Subscription(
        id=SUB,
        plan_code=plan,
        plan_name="Pro",
        price_cents=4900,
        currency="USD",
        billing_interval="MONTH",
        status=status,
        current_period_end=CHARGED,
        pending_plan_change=pending,
    )


def plan_change(plan_code: str) -> RecommendedAction:
    return RecommendedAction(
        action="change_plan",
        subscription_id=str(SUB),
        plan_code=plan_code,
        policy="plan-change-policy",
    )


def catalog_plan(
    code: str, cents: int, currency: str = "USD", interval: str = "MONTH", name: str = "Plan"
) -> Plan:
    return Plan(
        code=code, name=name, price_cents=cents, currency=currency, billing_interval=interval
    )


TEAM = catalog_plan("team-monthly", 9900)


def test_plan_change_needs_approval() -> None:
    decision = check_plan_change(plan_change("team-monthly"), subscription(), TEAM)

    assert decision.handoff_reason is None
    assert decision.needs_approval is True
    assert decision.automatic is False


@pytest.mark.parametrize(("code", "cents"), [("basic-monthly", 900), ("pro-plus-monthly", 4900)])
def test_a_cheaper_or_same_price_plan_is_automatic(code: str, cents: int) -> None:
    decision = check_plan_change(plan_change(code), subscription(), catalog_plan(code, cents))

    assert decision.handoff_reason is None
    assert decision.needs_approval is False
    assert decision.automatic is True


def test_one_cent_more_needs_approval() -> None:
    decision = check_plan_change(
        plan_change("pro-plus-monthly"), subscription(), catalog_plan("pro-plus-monthly", 4901)
    )

    assert decision.needs_approval is True
    assert decision.automatic is False


@pytest.mark.parametrize(
    "target",
    [
        catalog_plan("basic-eur", 900, currency="EUR"),
        catalog_plan("basic-yearly", 900, interval="YEAR"),
    ],
)
def test_a_plan_with_another_currency_or_interval_is_not_allowed(target: Plan) -> None:
    decision = check_plan_change(plan_change(target.code), subscription(), target)

    assert decision.handoff_reason == "plan_not_allowed"
    assert decision.automatic is False


@pytest.mark.parametrize(
    ("plan", "status"), [("pro-monthly", "ACTIVE"), ("team-monthly", "CANCELED")]
)
def test_plan_change_to_the_same_plan_or_on_a_canceled_subscription_is_not_allowed(
    plan: str, status: str
) -> None:
    target = catalog_plan(plan, 9900 if plan == "team-monthly" else 4900)
    decision = check_plan_change(plan_change(plan), subscription(status=status), target)

    assert decision.handoff_reason == "plan_not_allowed"


# A downgrade to basic-monthly is already scheduled for the period end.
PENDING = PendingPlanChange(
    plan_change_id=UUID("00000000-0000-4000-8000-000000000501"),
    to_plan_code="basic-monthly",
    to_plan_name="Basic",
    direction="DOWNGRADE",
    effective_at=CHARGED,
)


def test_an_upgrade_while_a_change_is_pending_is_not_allowed() -> None:
    decision = check_plan_change(plan_change("team-monthly"), subscription(pending=PENDING), TEAM)

    assert decision.handoff_reason == "plan_not_allowed"
    assert decision.needs_approval is False


@pytest.mark.parametrize(("code", "cents"), [("starter-monthly", 1900), ("pro-plus-monthly", 4900)])
def test_a_cheaper_or_same_price_change_while_one_is_pending_is_not_allowed(
    code: str, cents: int
) -> None:
    decision = check_plan_change(
        plan_change(code), subscription(pending=PENDING), catalog_plan(code, cents)
    )

    assert decision.handoff_reason == "plan_not_allowed"
    assert decision.automatic is False


def test_asking_again_for_the_pending_target_is_not_allowed() -> None:
    target = catalog_plan("basic-monthly", 900)
    decision = check_plan_change(
        plan_change("basic-monthly"), subscription(pending=PENDING), target
    )

    assert decision.handoff_reason == "plan_not_allowed"
    assert decision.automatic is False


# --- The numbers in code must match the policy text word for word ---


def test_refund_and_duplicate_windows_match_the_policy_text() -> None:
    text = POLICY_SQL.read_text()

    assert f"if they ask within {REFUND_WINDOW_DAYS} days of the charge date." in text
    assert f"for the same amount, within {DUPLICATE_WINDOW_HOURS} hours of the first." in text
    assert f"('{REFUND_POLICY}', " in text
    assert f"('{DUPLICATE_POLICY}', " in text


# --- Time zones: both sides of every comparison are aware UTC; a naive value fails loudly ---


def test_support_core_timestamps_parse_as_aware_utc() -> None:
    parsed = Order.model_validate(
        {
            "id": str(SECOND),
            "subscriptionId": str(SUB),
            "amountCents": 4900,
            "currency": "USD",
            "status": "PAID",
            "createdAt": "2026-11-29T10:03:00Z",  # Java Instant serialises with Z
        }
    )

    assert parsed.created_at.utcoffset() == timedelta(0)


def test_a_naive_clock_fails_loudly_instead_of_comparing_wrong() -> None:
    target = order()

    with pytest.raises(TypeError):
        check_refund(refund(REFUND_POLICY), target, [target], now=datetime(2026, 11, 30, 9, 0))


def test_an_order_with_a_naive_timestamp_cannot_exist() -> None:
    # So the rules never see one: comparisons are always aware against aware.
    with pytest.raises(ValidationError):
        order(id=FIRST, at=datetime(2026, 11, 29, 10, 0))


def test_an_offset_less_support_core_timestamp_is_refused_at_parse_time() -> None:
    with pytest.raises(ValidationError):
        Order.model_validate(
            {
                "id": str(SECOND),
                "subscriptionId": str(SUB),
                "amountCents": 4900,
                "currency": "USD",
                "status": "PAID",
                "createdAt": "2026-11-29T10:03:00",
            }
        )
