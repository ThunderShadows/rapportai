"""Run the demo tickets end to end against a running support-core and the configured LLM.

    uv run python -m agent_service.demo [path/to/tickets.json]

Needs SUPPORT_CORE_URL, SUPPORT_CORE_SERVICE_API_KEY, LLM_PROVIDER, LLM_MODEL, the provider key,
and AGENT_CHECKPOINTER (plus AGENT_DB_URL for postgres).
"""

import json
import os
import sys
import time
from pathlib import Path

from agent_service.agent.checkpoint import open_checkpointing
from agent_service.agent.graph import TOOL_SPECS, Ticket, run_ticket
from agent_service.agent.llm import ChatModelLlm, get_chat_model, get_fallback_chat_model
from agent_service.support_core import SupportCoreClient, SupportCoreSettings

DEFAULT_TICKETS = Path(__file__).resolve().parents[2] / "demo" / "tickets.json"


def main(argv: list[str]) -> int:
    path = Path(argv[1]) if len(argv) > 1 else DEFAULT_TICKETS
    client = SupportCoreClient(SupportCoreSettings.from_env(os.environ))
    llm = ChatModelLlm(get_chat_model(os.environ), TOOL_SPECS)
    llm_name = f"{os.environ['LLM_PROVIDER']}/{os.environ['LLM_MODEL']}"
    configured = get_fallback_chat_model(os.environ)
    fallback = ChatModelLlm(configured[0], TOOL_SPECS) if configured else None
    fallback_name = configured[1] if configured else "none"
    print(f"primary: {llm_name} | fallback: {fallback_name}")
    try:
        with open_checkpointing(os.environ) as checkpointing:  # fails here, before any ticket
            for raw in json.loads(path.read_text()):
                ticket = Ticket.model_validate(raw)
                started = time.monotonic()
                result = run_ticket(
                    ticket,
                    llm,
                    client,
                    fallback=fallback,
                    llm_name=llm_name,
                    fallback_name=fallback_name,
                    checkpointing=checkpointing,
                )
                elapsed = time.monotonic() - started
                print(
                    f"\n=== {ticket.ticket_id} -> {result.outcome}"
                    + (f" ({result.handoff_reason})" if result.handoff_reason else "")
                    + f" in {elapsed:.1f} s"
                )
                print("trace:", " -> ".join(result.trace))
                for c in result.llm_calls:
                    print(f"llm_call: {c.step:<11} {c.model:<24} {c.outcome:<7} {c.seconds:5.2f} s")
                if result.draft is not None:
                    print("findings:", result.draft.findings)
                    print("cited policies:", ", ".join(result.draft.cited_policies) or "none")
                    for action in result.draft.recommended_actions:
                        print("recommended:", action.model_dump_json(exclude_none=True))
                    print("suggested reply (for a human to send):", result.draft.customer_reply)
                if result.outcome == "awaiting_approval":
                    print("waiting for approval:", result.approval_id)
                if result.draft is None:
                    print("handoff id:", result.handoff_id or "not recorded")
                    print("customer message:", result.answer)
    finally:
        client.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
