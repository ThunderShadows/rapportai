-- Reasons the agent hands off with around approvals: more than one action needing approval on a
-- ticket, or a person rejected the request, or it expired before anyone decided.
-- Keep in sync with HandoffReasons.java and the agent's HandoffReason.
ALTER TABLE handoff DROP CONSTRAINT handoff_reason_check;
ALTER TABLE handoff ADD CONSTRAINT handoff_reason_check CHECK (reason IN (
    'out_of_scope', 'unknown_tool', 'empty_answer', 'step_limit',
    'llm_unavailable', 'llm_error',
    'unsupported_claim', 'unsupported_citation', 'no_policy',
    'tool_invalid_input', 'tool_unauthorized', 'tool_forbidden', 'tool_not_found',
    'tool_backend_error', 'tool_conflict',
    'refund_out_of_window', 'refund_exceeds_charge', 'not_a_duplicate', 'plan_not_allowed',
    'multiple_approvals', 'approval_rejected', 'approval_expired'));
