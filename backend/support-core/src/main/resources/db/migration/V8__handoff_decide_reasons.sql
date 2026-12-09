-- Reasons the agent's decide step hands a refund or plan change off with.
-- Keep in sync with HandoffReasons.java and the agent's HandoffReason.
ALTER TABLE handoff DROP CONSTRAINT handoff_reason_check;
ALTER TABLE handoff ADD CONSTRAINT handoff_reason_check CHECK (reason IN (
    'out_of_scope', 'unknown_tool', 'empty_answer', 'step_limit',
    'llm_unavailable', 'llm_error',
    'unsupported_claim', 'unsupported_citation', 'no_policy',
    'tool_invalid_input', 'tool_unauthorized', 'tool_forbidden', 'tool_not_found',
    'tool_backend_error', 'tool_conflict',
    'refund_out_of_window', 'refund_exceeds_charge', 'not_a_duplicate', 'plan_not_allowed'));
