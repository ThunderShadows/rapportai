"""Load automation/stack.env without overriding variables already set in the environment."""

import os
from pathlib import Path


def _load_stack_env() -> None:
    path = Path(__file__).resolve().parents[2] / "stack.env"
    for raw in path.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        os.environ.setdefault(key, value)


_load_stack_env()
