"""Guard: catch drafts that claim an action happened (or is happening) when it did not.

Statements of fact from the data ("your March order was refunded") are allowed. What is
flagged is the agent claiming to act: "I am submitting…", "we have issued a refund",
"passed to our team", "has been escalated". A claim is allowed only if the matching action
really ran in this graph run.

TODO: a reply that states a past refund or cancellation as fact ("your March order was
refunded") is allowed today without checking it. Verify such statements against the order,
refund and subscription data the tools returned, instead of just allowing them.
"""

import re
from collections.abc import Collection

# "I", "we", "I've", "we'll", "I am", "we have", ... (straight or curly apostrophe)
_FIRST_PERSON = (
    r"\b(?:i|we)(?:['’](?:ve|m|re|ll)|\s+(?:have|am|are|will|shall))?"
    r"(?:\s+(?:just|already|now|also|then))?\s+"
)

# (action the claim implies, pattern). "any" means any executed action would justify it.
_RULES: tuple[tuple[str, str], ...] = (
    ("any", _FIRST_PERSON + r"submit(?:ted|ting)?\b"),
    (
        "issue_refund",
        _FIRST_PERSON + r"(?:refund(?:ed|ing)?|issu(?:e|ed|ing)|process(?:ed|ing)?)\b",
    ),
    (
        "escalate_to_human",
        _FIRST_PERSON
        + r"(?:escalat(?:e|ed|ing)|pass(?:ed|ing)?|forward(?:ed|ing)?|hand(?:ed|ing)?)\b",
    ),
    ("cancel_subscription", _FIRST_PERSON + r"cancel(?:l?ed|l?ing)?\b"),
    (
        "change_plan",
        _FIRST_PERSON
        + r"(?:chang(?:e|ed|ing)|switch(?:ed|ing)?|upgrad(?:e|ed|ing)|downgrad(?:e|ed|ing))\b",
    ),
    (
        "issue_refund",
        r"\brefund\s+(?:has\s+been|is\s+being|was)\s+(?:issued|processed|submitted|approved)\b",
    ),
    ("issue_refund", r"\brefund\s+issued\b"),
    (
        "escalate_to_human",
        r"\b(?:passed|forwarded|handed)\s+(?:\w+\s+){0,3}to\s+(?:our|the)\s+(?:support\s+)?team\b",
    ),
    ("escalate_to_human", r"\b(?:has\s+been|was)\s+escalated\b"),
    ("any", r"\b(?:has\s+been|was)\s+submitted\b"),
)

_COMPILED = tuple((action, re.compile(pattern, re.IGNORECASE)) for action, pattern in _RULES)


def find_unsupported_claims(text: str, executed_actions: Collection[str]) -> list[str]:
    """Return the claim phrases in `text` that no executed action backs up."""
    claims: list[str] = []
    for action, pattern in _COMPILED:
        if action in executed_actions or (action == "any" and executed_actions):
            continue
        claims.extend(match.group(0).strip() for match in pattern.finditer(text))
    return claims
