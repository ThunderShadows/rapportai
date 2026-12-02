"""The claim guard: catch a draft that says an action happened when the agent did not do it."""

import pytest

from agent_service.agent.claims import find_unsupported_claims

T_DEMO_1_REPLY = (
    "Thanks for reaching out. I am submitting a request for approval to issue a $49.00 refund "
    "for the duplicate charge."
)


@pytest.mark.parametrize(
    "text",
    [
        T_DEMO_1_REPLY,
        "We have issued a refund of $49.00.",
        "I've refunded the duplicate charge.",
        "Your refund has been processed.",
        "Refund issued for order 402.",
        "I've passed this to our support team.",
        "Your request has been escalated.",
        "We'll cancel your subscription today.",
        "I have changed your plan to Team.",
        "Your request has been submitted.",
    ],
)
def test_claims_of_actions_are_caught(text: str) -> None:
    assert find_unsupported_claims(text, executed_actions=set()) != []


@pytest.mark.parametrize(
    "text",
    [
        "Your account shows two $49.00 charges three minutes apart on the same renewal.",
        "Your March order was refunded on March 3.",  # a fact from the data, not a claim
        "Your previous subscription was cancelled in October.",
        "Our team will review the duplicate charge and follow up.",
        "If approved, a refund of $49.00 would be issued to your card.",
    ],
)
def test_facts_and_conditional_wording_pass(text: str) -> None:
    assert find_unsupported_claims(text, executed_actions=set()) == []


def test_a_claim_is_allowed_when_that_action_really_ran() -> None:
    text = "We have issued a refund of $49.00."

    assert find_unsupported_claims(text, executed_actions={"issue_refund"}) == []
    assert find_unsupported_claims(text, executed_actions={"add_note"}) != []
