"""Write tools bound to one ticket. Called by the graph's code, never offered to the model.

The customer and the ticket come from the TicketContext; the code supplies the rest.
"""

from dataclasses import dataclass
from typing import Any

from agent_service.errors import ToolError
from agent_service.support_core import SupportCoreClient
from agent_service.tools.read_tools import TicketContext, _parse_args, _parse_response
from agent_service.tools.schemas import (
    HANDOFF_SUMMARY_MAX_CHARS,
    Approval,
    EscalateInput,
    Handoff,
)

HANDOFFS_PATH = "/api/v1/me/handoffs"
APPROVALS_PATH = "/api/v1/me/approvals"


@dataclass(frozen=True)
class EscalationResult:
    handoff: Handoff
    replayed: bool  # support-core returned the handoff stored by an earlier identical request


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
