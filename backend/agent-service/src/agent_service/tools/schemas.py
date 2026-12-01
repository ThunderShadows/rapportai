"""Tool inputs (what the model may fill) and outputs (what support-core returns)."""

from datetime import datetime
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field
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


# --- Outputs: parsed from support-core's JSON (camelCase on the wire). ---


class ApiModel(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True, frozen=True)


class Customer(ApiModel):
    id: UUID
    email: str
    name: str
    created_at: datetime


class Subscription(ApiModel):
    id: UUID
    plan_code: str
    plan_name: str
    price_cents: int
    currency: str
    billing_interval: str
    status: str
    current_period_end: datetime


class Order(ApiModel):
    id: UUID
    subscription_id: UUID | None
    amount_cents: int
    currency: str
    status: str
    created_at: datetime
