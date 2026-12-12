"""Choosing where paused tickets are kept. Startup fails closed on a missing or unknown choice."""

from collections.abc import Mapping

import pytest
from langgraph.checkpoint.memory import InMemorySaver

from agent_service.agent import checkpoint
from agent_service.agent.checkpoint import memory_checkpointing, open_checkpointing
from agent_service.agent.llm import DraftResponse, RecommendedAction


def open_with(environ: Mapping[str, str]) -> None:
    with open_checkpointing(environ):
        pass


@pytest.mark.parametrize("value", [None, "", "  ", "sqlite", "Postgres"])
def test_missing_or_unknown_checkpointer_fails_at_startup(value: str | None) -> None:
    environ = {} if value is None else {"AGENT_CHECKPOINTER": value}

    with pytest.raises(RuntimeError, match="AGENT_CHECKPOINTER"):
        open_with(environ)


@pytest.mark.parametrize("url", [None, "", "   "])
def test_postgres_without_a_database_url_fails_before_connecting(
    url: str | None, monkeypatch: pytest.MonkeyPatch
) -> None:
    def no_connection(*args: object, **kwargs: object) -> None:
        raise AssertionError("must not connect")

    monkeypatch.setattr(checkpoint, "_connect", no_connection)
    environ = {"AGENT_CHECKPOINTER": "postgres"}
    if url is not None:
        environ["AGENT_DB_URL"] = url

    with pytest.raises(RuntimeError, match="AGENT_DB_URL"):
        open_with(environ)


def test_unreachable_database_fails_without_printing_the_url() -> None:
    environ = {
        "AGENT_CHECKPOINTER": "postgres",
        "AGENT_DB_URL": "postgresql://agent:s3cret-test@127.0.0.1:1/agent?connect_timeout=2",
    }

    with pytest.raises(RuntimeError) as caught:
        open_with(environ)

    assert "s3cret-test" not in str(caught.value)
    assert "AGENT_DB_URL" in str(caught.value)


def test_memory_checkpointer_keeps_tickets_in_this_process_only() -> None:
    with open_checkpointing({"AGENT_CHECKPOINTER": "memory"}) as cp:
        assert isinstance(cp.saver, InMemorySaver)


def test_the_lock_is_per_ticket_and_released_afterwards() -> None:
    cp = memory_checkpointing()

    with cp.lock("T-1") as first:
        with cp.lock("T-1") as second, cp.lock("T-2") as other:
            assert (first, second, other) == (True, False, True)
    with cp.lock("T-1") as again:
        assert again


def test_the_lock_is_released_when_the_holder_fails() -> None:
    cp = memory_checkpointing()

    with pytest.raises(ValueError), cp.lock("T-1"):
        raise ValueError("resume failed")

    with cp.lock("T-1") as again:
        assert again


def test_checkpoints_load_only_the_agents_own_types() -> None:
    # A checkpoint is read back from a database. Only listed classes are rebuilt from it; anything
    # else comes back as plain data and is never instantiated.
    class Unlisted(RecommendedAction):
        pass

    serde = memory_checkpointing().saver.serde
    draft = DraftResponse(findings="f", customer_reply="r")

    back = serde.loads_typed(
        serde.dumps_typed({"draft": draft, "other": Unlisted(action="add_note")})
    )

    assert back["draft"] == draft
    assert not isinstance(back["other"], Unlisted)
