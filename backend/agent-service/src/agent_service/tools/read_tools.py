"""Read tools bound to one ticket.

The customer comes from the TicketContext, never from the model.
"""

from collections.abc import Mapping
from typing import Any
from urllib.parse import quote
from uuid import UUID

from pydantic import BaseModel, ConfigDict, TypeAdapter, ValidationError

from agent_service.errors import ToolError
from agent_service.support_core import SupportCoreClient
from agent_service.tools.schemas import (
    Approval,
    Customer,
    GetCustomerInput,
    GetOrdersInput,
    GetSubscriptionsInput,
    KbHit,
    Order,
    Plan,
    SearchKbInput,
    Subscription,
)

KB_TOP_K = 3  # documents per search_kb call; the model cannot change it


class TicketContext(BaseModel):
    """Set by the service from the incoming ticket, before the model runs. Immutable."""

    model_config = ConfigDict(frozen=True)

    ticket_id: str
    customer_id: UUID


class ReadTools:
    def __init__(self, client: SupportCoreClient, context: TicketContext) -> None:
        self._client = client
        self._context = context

    def get_customer(self, args: Mapping[str, Any]) -> Customer:
        _parse_args(GetCustomerInput, args)
        return _parse_response(Customer, self._get("/api/v1/me/customer"))

    def get_subscriptions(self, args: Mapping[str, Any]) -> list[Subscription]:
        parsed = _parse_args(GetSubscriptionsInput, args)
        if parsed.subscription_id is None:
            return _parse_list(Subscription, self._get("/api/v1/me/subscriptions"))
        path = f"/api/v1/me/subscriptions/{parsed.subscription_id}"
        return [_parse_response(Subscription, self._get(path))]

    def get_orders(self, args: Mapping[str, Any]) -> list[Order]:
        parsed = _parse_args(GetOrdersInput, args)
        if parsed.order_id is None:
            return _parse_list(Order, self._get("/api/v1/me/orders"))
        return [_parse_response(Order, self._get(f"/api/v1/me/orders/{parsed.order_id}"))]

    def search_kb(self, args: Mapping[str, Any]) -> list[KbHit]:
        parsed = _parse_args(SearchKbInput, args)
        params: dict[str, str | int] = {"q": parsed.query, "k": KB_TOP_K}
        return _parse_list(KbHit, self._get("/api/v1/kb/search", params))

    def get_plan(self, code: str) -> Plan:
        """Read one plan from the catalog. Code calls it in decide; it is not a model tool.

        The code comes from the model's draft, so it is sent as one opaque path segment: every
        reserved character is percent-encoded, dots included, so `..` or `a/b` cannot reach
        another route (support-core refuses an encoded path with 400).
        """
        if not code.strip():
            raise ToolError("invalid_input", "blank plan code")
        segment = quote(code, safe="").replace(".", "%2E")
        return _parse_response(Plan, self._get(f"/api/v1/plans/{segment}"))

    def get_approval(self, approval_id: UUID) -> Approval:
        """Read a decision. Code calls it on resume; it is not a model tool."""
        approval = _parse_response(Approval, self._get(f"/api/v1/me/approvals/{approval_id}"))
        if approval.ticket_id != self._context.ticket_id:
            raise ToolError("not_found", "the approval belongs to another ticket")
        return approval

    def _get(self, path: str, params: Mapping[str, str | int] | None = None) -> Any:
        # The only place a customer ID enters a request: the ticket context.
        return self._client.get_json(path, self._context.customer_id, params)


def _parse_args[T: BaseModel](model: type[T], args: Mapping[str, Any]) -> T:
    """Validate model-supplied arguments before any request is sent."""
    try:
        return model.model_validate(args)
    except ValidationError as exc:
        raise ToolError("invalid_input", f"invalid arguments for {model.__name__}") from exc


def _parse_response[T: BaseModel](model: type[T], data: Any) -> T:
    """An unexpected shape from support-core is treated as a backend failure (fail closed)."""
    try:
        return model.model_validate(data)
    except ValidationError as exc:
        raise ToolError("backend_error", f"unexpected {model.__name__} response") from exc


def _parse_list[T: BaseModel](model: type[T], data: Any) -> list[T]:
    try:
        return TypeAdapter(list[model]).validate_python(data)  # type: ignore[valid-type]
    except ValidationError as exc:
        raise ToolError("backend_error", f"unexpected {model.__name__} list response") from exc
