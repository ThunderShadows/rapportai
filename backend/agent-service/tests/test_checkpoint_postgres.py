"""The Postgres checkpointer against a real agent database, connected as the agent role.

Runs when AGENT_DB_URL is set. CI also sets REQUIRE_DB_TESTS=1, which turns a missing URL into a
failure instead of a skip, so these tests cannot silently stop running.
"""

import os
from collections.abc import Mapping
from uuid import UUID, uuid4

import psycopg
import pytest
from test_agent_graph import APPROVAL_ID, TICKET
from test_pause_resume import FakeCore, start

from agent_service.agent import graph
from agent_service.agent.checkpoint import open_checkpointing
from agent_service.agent.graph import resume_ticket

pytestmark = pytest.mark.postgres


@pytest.fixture
def env() -> Mapping[str, str]:
    url = os.environ.get("AGENT_DB_URL", "").strip()
    if not url:
        if os.environ.get("REQUIRE_DB_TESTS") == "1":
            pytest.fail("REQUIRE_DB_TESTS=1 but AGENT_DB_URL is not set")
        pytest.skip("AGENT_DB_URL is not set")
    return {"AGENT_CHECKPOINTER": "postgres", "AGENT_DB_URL": url}


def test_setup_creates_the_tables_in_the_agent_database_as_the_agent_role(
    env: Mapping[str, str],
) -> None:
    with open_checkpointing(env):
        pass
    with open_checkpointing(env):  # setup runs at every start; the second time changes nothing
        pass

    with psycopg.connect(env["AGENT_DB_URL"]) as conn:
        database, user = conn.execute("SELECT current_database(), current_user").fetchone() or ()
        owners: dict[str, str] = dict(
            conn.execute(
                "SELECT tablename, tableowner FROM pg_tables WHERE schemaname = 'public'"
            ).fetchall()
        )

    assert (database, user) == ("agent", "agent")
    for table in ("checkpoints", "checkpoint_blobs", "checkpoint_writes", "checkpoint_migrations"):
        assert owners.get(table) == "agent"


def test_a_paused_ticket_survives_a_restart_and_acts_once(
    env: Mapping[str, str], acts: list[UUID]
) -> None:
    ticket = TICKET.model_copy(update={"ticket_id": f"T-PG-{uuid4()}"})  # a fresh thread per run
    core = FakeCore(ticket_id=ticket.ticket_id)
    with open_checkpointing(env) as cp:
        paused, _, _ = start(core, checkpointing=cp, ticket=ticket)
    core.status = "APPROVED"

    with open_checkpointing(env) as cp:  # a new connection, as after a restart
        resumed = resume_ticket(ticket.ticket_id, core.client(), checkpointing=cp)
        again = resume_ticket(ticket.ticket_id, core.client(), checkpointing=cp)

    assert paused.outcome == "awaiting_approval"
    assert resumed.outcome == again.outcome == "approved"
    assert acts == [APPROVAL_ID]


def test_the_resume_lock_holds_across_connections(env: Mapping[str, str]) -> None:
    ticket_id = f"T-PG-{uuid4()}"
    with open_checkpointing(env) as one, open_checkpointing(env) as two:
        with one.lock(ticket_id) as first, two.lock(ticket_id) as second:
            assert (first, second) == (True, False)
        with two.lock(ticket_id) as after:
            assert after


def test_the_resume_lock_holds_within_one_connection(env: Mapping[str, str]) -> None:
    # Postgres advisory locks are reentrant per session, and one process shares its session.
    ticket_id = f"T-PG-{uuid4()}"
    with open_checkpointing(env) as cp, cp.lock(ticket_id) as first, cp.lock(ticket_id) as second:
        assert (first, second) == (True, False)


def test_a_resume_that_failed_inside_act_releases_the_lock(
    env: Mapping[str, str], monkeypatch: pytest.MonkeyPatch
) -> None:
    # The advisory lock is per session and is released in a finally on the same connection, so a
    # resume that raises does not leave the ticket locked for the next one.
    attempts: list[UUID] = []

    def fails_once(writes: object, action: object, approval_id: UUID) -> graph.Acted:
        attempts.append(approval_id)
        if len(attempts) == 1:
            raise RuntimeError("act failed")
        return graph.Acted(entry="act:done", answer="acted")

    monkeypatch.setattr(graph, "_act", fails_once)
    ticket = TICKET.model_copy(update={"ticket_id": f"T-PG-{uuid4()}"})
    core = FakeCore(ticket_id=ticket.ticket_id)
    with open_checkpointing(env) as cp, open_checkpointing(env) as other:
        start(core, checkpointing=cp, ticket=ticket)
        core.status = "APPROVED"
        with pytest.raises(RuntimeError):
            resume_ticket(ticket.ticket_id, core.client(), checkpointing=cp)
        # Checked from another session too: the lock is reentrant within its own session, so
        # only another connection shows it was really released.
        with other.lock(ticket.ticket_id) as free:
            assert free

        result = resume_ticket(ticket.ticket_id, core.client(), checkpointing=cp)

    assert result.outcome == "approved"
    assert attempts == [APPROVAL_ID, APPROVAL_ID]


def test_a_resume_while_another_process_holds_the_ticket_says_so(
    env: Mapping[str, str], acts: list[UUID]
) -> None:
    ticket = TICKET.model_copy(update={"ticket_id": f"T-PG-{uuid4()}"})
    core = FakeCore(ticket_id=ticket.ticket_id)
    with open_checkpointing(env) as cp, open_checkpointing(env) as other:
        start(core, checkpointing=cp, ticket=ticket)
        core.status = "APPROVED"
        with other.lock(ticket.ticket_id) as held:  # another process is resuming this ticket
            assert held
            busy = resume_ticket(ticket.ticket_id, core.client(), checkpointing=cp)

    assert busy.outcome == "already_resuming"
    assert acts == []
