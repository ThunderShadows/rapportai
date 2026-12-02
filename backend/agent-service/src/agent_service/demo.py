"""Run the demo tickets end to end against a running support-core and the configured LLM.

    uv run python -m agent_service.demo [path/to/tickets.json]

Needs SUPPORT_CORE_URL, SUPPORT_CORE_SERVICE_API_KEY, LLM_PROVIDER, LLM_MODEL and the provider key.
"""

import json
import os
import sys
from pathlib import Path

from agent_service.agent.graph import TOOL_SPECS, Ticket, run_ticket
from agent_service.agent.llm import ChatModelLlm, get_chat_model
from agent_service.support_core import SupportCoreClient, SupportCoreSettings

DEFAULT_TICKETS = Path(__file__).resolve().parents[2] / "demo" / "tickets.json"


def main(argv: list[str]) -> int:
    path = Path(argv[1]) if len(argv) > 1 else DEFAULT_TICKETS
    client = SupportCoreClient(SupportCoreSettings.from_env(os.environ))
    llm = ChatModelLlm(get_chat_model(os.environ), TOOL_SPECS)
    try:
        for raw in json.loads(path.read_text()):
            ticket = Ticket.model_validate(raw)
            result = run_ticket(ticket, llm, client)
            print(
                f"\n=== {ticket.ticket_id} -> {result.outcome}"
                + (f" ({result.handoff_reason})" if result.handoff_reason else "")
            )
            print("trace:", " -> ".join(result.trace))
            if result.draft is not None:
                print("findings:", result.draft.findings)
                for action in result.draft.recommended_actions:
                    print("recommended:", action.model_dump_json(exclude_none=True))
                print("suggested reply (for a human to send):", result.draft.customer_reply)
            else:
                print("customer message:", result.answer)
    finally:
        client.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
