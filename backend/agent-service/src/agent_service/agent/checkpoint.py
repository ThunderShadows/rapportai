"""Where paused tickets are kept: the LangGraph checkpointer, plus a per-ticket lock for resume.

AGENT_CHECKPOINTER picks the store and has no default:
- postgres: tables in the agent database (AGENT_DB_URL, the agent role). setup() runs at every
  start; it creates or migrates LangGraph's own tables and is a no-op once they are current.
- memory: this process only, for tests and local runs. Paused tickets are lost on exit.
"""

from __future__ import annotations

import threading
from collections.abc import Callable, Iterator, Mapping
from contextlib import AbstractContextManager, ExitStack, contextmanager
from dataclasses import dataclass

import psycopg
from langgraph.checkpoint.base import BaseCheckpointSaver
from langgraph.checkpoint.memory import InMemorySaver
from langgraph.checkpoint.postgres import PostgresSaver
from langgraph.checkpoint.serde.jsonplus import JsonPlusSerializer
from psycopg.rows import DictRow, dict_row

# A checkpoint is read back from a database, so only these classes are rebuilt from it. LangGraph's
# own types (messages, UUIDs, datetimes) are always allowed; anything else stays plain data.
STATE_TYPES = [
    ("agent_service.agent.llm", "DraftResponse"),
    ("agent_service.agent.llm", "RecommendedAction"),
]


def _serde() -> JsonPlusSerializer:
    return JsonPlusSerializer(allowed_msgpack_modules=STATE_TYPES)


@dataclass(frozen=True)
class Checkpointing:
    saver: BaseCheckpointSaver[str]
    # lock(ticket_id) yields True if this caller now holds the ticket, False if someone else does.
    # It never waits: a second resume of the same ticket returns at once and does nothing.
    lock: Callable[[str], AbstractContextManager[bool]]


def _process_lock() -> Callable[[str], AbstractContextManager[bool]]:
    """Per-ticket lock between threads of this process."""
    guard = threading.Lock()
    held: set[str] = set()

    @contextmanager
    def lock(ticket_id: str) -> Iterator[bool]:
        with guard:
            acquired = ticket_id not in held
            held.add(ticket_id)
        try:
            yield acquired
        finally:
            if acquired:
                with guard:
                    held.discard(ticket_id)

    return lock


def memory_checkpointing() -> Checkpointing:
    return Checkpointing(saver=InMemorySaver(serde=_serde()), lock=_process_lock())


def _connect(url: str) -> psycopg.Connection[DictRow]:
    # The settings PostgresSaver.from_conn_string uses: autocommit, rows as dicts.
    return psycopg.connect(url, autocommit=True, prepare_threshold=0, row_factory=dict_row)


@contextmanager
def open_checkpointing(environ: Mapping[str, str]) -> Iterator[Checkpointing]:
    """Open the configured store once at startup. Fails closed on a missing or unknown choice."""
    kind = environ.get("AGENT_CHECKPOINTER", "").strip()
    if kind == "memory":
        yield memory_checkpointing()
        return
    if kind != "postgres":
        raise RuntimeError("AGENT_CHECKPOINTER must be set to postgres or memory")
    url = environ.get("AGENT_DB_URL", "").strip()
    if not url:
        raise RuntimeError("AGENT_DB_URL must be set when AGENT_CHECKPOINTER=postgres")

    with ExitStack() as stack:
        try:
            conn = stack.enter_context(_connect(url))
            locks = stack.enter_context(_connect(url))  # its own session: locks are per session
            saver = PostgresSaver(conn, serde=_serde())
            saver.setup()
        except psycopg.Error as exc:
            # The message names the error class only; the URL carries the password.
            raise RuntimeError(
                f"could not open the checkpoint database at AGENT_DB_URL ({type(exc).__name__})"
            ) from None
        yield Checkpointing(saver=saver, lock=_advisory_lock(locks))


def _advisory_lock(
    conn: psycopg.Connection[DictRow],
) -> Callable[[str], AbstractContextManager[bool]]:
    """Per-ticket lock between processes: a Postgres session advisory lock on the ticket id.

    Advisory locks are reentrant within one session, and this process's threads share the session,
    so the process lock is taken first.
    """
    in_process = _process_lock()
    guard = threading.Lock()  # one connection: one statement at a time

    @contextmanager
    def lock(ticket_id: str) -> Iterator[bool]:
        with in_process(ticket_id) as ours:
            if not ours:
                yield False
                return
            with guard:
                row = conn.execute(
                    "SELECT pg_try_advisory_lock(hashtextextended(%s, 0)) AS acquired",
                    (ticket_id,),
                ).fetchone()
            acquired = bool(row and row["acquired"])
            try:
                yield acquired
            finally:
                if acquired:
                    with guard:
                        conn.execute(
                            "SELECT pg_advisory_unlock(hashtextextended(%s, 0))", (ticket_id,)
                        )

    return lock
