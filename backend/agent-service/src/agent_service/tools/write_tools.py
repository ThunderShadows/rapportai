"""Write tools bound to one ticket. Called by the graph's code, never offered to the model.

The customer and the ticket come from the TicketContext; the code supplies the rest.
"""

from dataclasses import dataclass
from typing import Any
from uuid import UUID

from agent_service.errors import ToolError
from agent_service.support_core import SupportCoreClient
from agent_service.tools.read_tools import ReadTools, TicketContext, _parse_args, _parse_response
from agent_service.tools.schemas import (
    HANDOFF_SUMMARY_MAX_CHARS,
    Approval,
    EscalateInput,
    Handoff,
    PlanChange,
    Refund,
)

HANDOFFS_PATH = "/api/v1/me/handoffs"
APPROVALS_PATH = "/api/v1/me/approvals"
REFUNDS_PATH = "/api/v1/me/refunds"
PLAN_CHANGES_PATH = "/api/v1/me/plan-changes"


@dataclass(frozen=True)
class EscalationResult:
    handoff: Handoff
    replayed: bool  # support-core returned the handoff stored by an earlier identical request


@dataclass(frozen=True)
class WriteResult[T]:
    value: T
    replayed: bool  # support-core returned the response stored by an earlier identical request


class WriteTools:
    def __init__(self, client: SupportCoreClient, context: TicketContext) -> None:
        self._client = client
        self._context = context

    def escalate_to_human(self, reason: str, summary: str) -> EscalationResult:
        """Record a handoff. An unknown reason or blank summary is refused before any request."""
        # Python slices by code points, the same unit support-core counts the limit in.
        parsed = _parse_args(
            EscalateInput, {"reason": reason, "summary": summary[:HANDOFF_SUMMARY_MAX_CHARS]}
        )
        body = {
            "ticketId": self._context.ticket_id,
            "reason": parsed.reason,
            "summary": parsed.summary,
        }
        result = self._client.post_json(HANDOFFS_PATH, self._context.customer_id, body)
        return EscalationResult(
            handoff=_parse_response(Handoff, result.body), replayed=result.replayed
        )

    @property
    def reads(self) -> ReadTools:
        """Read tools for the same ticket and customer."""
        return ReadTools(self._client, self._context)

    def issue_refund(
        self, approval_id: UUID, order_id: str, amount_cents: int
    ) -> WriteResult[Refund]:
        """Carry out an APPROVED refund. The body must be exactly what was approved."""
        body = {
            "ticketId": self._context.ticket_id,
            "approvalId": str(approval_id),
            "orderId": order_id,
            "amountCents": amount_cents,
        }
        result = self._client.post_json(REFUNDS_PATH, self._context.customer_id, body)
        refund = _parse_response(Refund, result.body)
        asked = (self._context.ticket_id, approval_id, order_id, amount_cents)
        got = (refund.ticket_id, refund.approval_id, str(refund.order_id), refund.amount_cents)
        if got != asked:
            raise ToolError("backend_error", "support-core returned a different refund")
        return WriteResult(refund, result.replayed)

    def change_plan(
        self, approval_id: UUID | None, subscription_id: str, plan_code: str
    ) -> WriteResult[PlanChange]:
        """Carry out a plan change. With an approval id, the body must be exactly what was
        approved. Without one (a downgrade or same price), the body has no approvalId at all and
        support-core refuses an upgrade."""
        body: dict[str, str] = {"ticketId": self._context.ticket_id}
        if approval_id is not None:
            body["approvalId"] = str(approval_id)
        body |= {"subscriptionId": subscription_id, "planCode": plan_code}
        result = self._client.post_json(PLAN_CHANGES_PATH, self._context.customer_id, body)
        change = _parse_response(PlanChange, result.body)
        asked = (self._context.ticket_id, approval_id, subscription_id, plan_code)
        got = (
            change.ticket_id,
            change.approval_id,
            str(change.subscription_id),
            change.to_plan_code,
        )
        if got != asked:
            raise ToolError("backend_error", "support-core returned a different plan change")
        return WriteResult(change, result.replayed)

    def request_approval(
        self, action: str, target_id: str, params: dict[str, Any], reason: str, policy: str | None
    ) -> Approval:
        """Ask a person to approve one refund or plan change. Changes no money or plan."""
        body = {
            "ticketId": self._context.ticket_id,
            "action": action,
            "targetId": target_id,
            "params": params,
            "reason": reason,
            "policy": policy,
        }
        result = self._client.post_json(APPROVALS_PATH, self._context.customer_id, body)
        approval = _parse_response(Approval, result.body)
        if (approval.ticket_id, approval.action, approval.target_id) != (
            self._context.ticket_id,
            action,
            target_id,
        ):
            raise ToolError("backend_error", "support-core returned a different approval")
        return approval
