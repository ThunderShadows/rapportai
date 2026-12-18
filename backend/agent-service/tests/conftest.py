from uuid import UUID

import pytest

from agent_service.agent import graph
from agent_service.agent.llm import RecommendedAction
from agent_service.tools import WriteTools


@pytest.fixture
def acts(monkeypatch: pytest.MonkeyPatch) -> list[UUID | None]:
    """Records every run of the act step (the approval id it acted on) instead of acting."""
    calls: list[UUID | None] = []

    def record(
        writes: WriteTools, action: RecommendedAction, approval_id: UUID | None
    ) -> graph.Acted:
        calls.append(approval_id)
        return graph.Acted(entry=f"act:{action.action}", answer="acted")

    monkeypatch.setattr(graph, "_act", record)
    return calls
