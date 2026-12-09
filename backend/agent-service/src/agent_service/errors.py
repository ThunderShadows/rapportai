"""Typed tool failures. The graph turns every kind into a fail-closed decision (escalate)."""

from typing import Literal

ToolErrorKind = Literal[
    "invalid_input", "unauthorized", "forbidden", "not_found", "conflict", "backend_error"
]


class ToolError(Exception):
    def __init__(self, kind: ToolErrorKind, message: str) -> None:
        super().__init__(message)
        self.kind: ToolErrorKind = kind
